package org.synesis.workspace.lifecycle.codex.protocol;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.synesis.workspace.infrastructure.digest.Sha256;
import org.synesis.workspace.infrastructure.json.ProviderJson;

/**
 * Asynchronous bounded JSONL evidence persistence for one connection generation.
 *
 * <p>Protocol readers call {@link #offer(String, Map, boolean)} only after
 * authoritative state has already been applied and waiters completed. The bounded in-memory queue
 * never blocks the reader. Terminal and correlation evidence displaces low-value deltas when
 * possible; authoritative lifecycle state remains in {@code CodexLifecycleStateStore} even when the
 * journal is incomplete. One journal is capped at 8 MiB and closes with a bounded manifest
 * describing omissions.
 *
 * @since 1.0
 */
public final class CodexEvidenceJournal implements AutoCloseable {

    // region Constants

    /**
     * Maximum queued evidence events.
     */
    static final int MAX_QUEUE_ENTRIES = 512;

    /**
     * Maximum persisted bytes for one connection-generation journal.
     */
    static final int MAX_JOURNAL_BYTES = 8 * 1024 * 1024;

    /**
     * Maximum retained bytes for one serialized evidence entry.
     */
    static final int MAX_ENTRY_BYTES = 64 * 1024;

    /**
     * Maximum closing summary bytes.
     */
    static final int MAX_CLOSING_SUMMARY_BYTES = 32 * 1024;

    /**
     * Reserved in-memory slots for terminal and correlation evidence.
     */
    static final int MAX_CRITICAL_QUEUE_ENTRIES = 64;

    /**
     * Deepest nesting copied from an event field; anything deeper is kept as bounded text.
     */
    private static final int MAX_VALUE_DEPTH = 4;

    /**
     * Most entries copied from one map or list in an event field.
     */
    private static final int MAX_COLLECTION_ITEMS = 32;

    /**
     * Longest text kept for a value that is not a string, number, boolean, map or list.
     */
    private static final int MAX_TEXT_CHARS = 512;

    /**
     * How long close waits for the writer to drain, at each of its two steps.
     */
    private static final long CLOSE_WAIT_SECONDS = 2;

    /**
     * How long the writer waits for a new entry before checking for close again.
     */
    private static final long DRAIN_WAIT_MILLIS = 100L;

    // region Fields

    /**
     * The generation's JSONL file.
     */
    private final Path journal;

    /**
     * Queued ordinary evidence, oldest first; also holds terminal evidence once the critical queue is full.
     */
    private final Deque<Entry> queue = new ArrayDeque<>();

    /**
     * Queued terminal and correlation evidence, written before ordinary evidence.
     */
    private final Deque<Entry> criticalQueue = new ArrayDeque<>();

    /**
     * Guards both queues and wakes the writer.
     */
    private final Object queueLock = new Object();

    /**
     * Guards the omission counters and the byte accounting.
     */
    private final Object accountingLock = new Object();

    /**
     * Single thread that drains the queues to disk.
     */
    private final ExecutorService writer;

    /**
     * Released once the writer has returned.
     */
    private final CountDownLatch closed = new CountDownLatch(1);

    /**
     * Omitted event count by category.
     */
    private final Map<String, Long> dropped = new LinkedHashMap<>();

    /**
     * Whether close was requested, after which nothing more is queued.
     */
    private volatile boolean closedRequested;

    /**
     * Whether no evidence has been omitted.
     */
    private volatile boolean complete = true;

    /**
     * Total omitted event count.
     */
    private long eventsDropped;

    /**
     * Bytes reserved or written in the journal file.
     */
    private volatile long persistedBytes;

    /**
     * Whether an omission or overflow happened, as the manifest reports it.
     */
    private volatile boolean overflowMarker;

    // region Constructors

    /**
     * Opens an asynchronous generation journal.
     *
     * @param journal JSONL path
     */
    public CodexEvidenceJournal(Path journal) {
        this.journal = Objects.requireNonNull(journal, "journal").toAbsolutePath().normalize();
        try {
            if (Files.isRegularFile(this.journal)) {
                long existing = Files.size(this.journal);
                persistedBytes = Math.min(existing, MAX_JOURNAL_BYTES);
                if (existing >= MAX_JOURNAL_BYTES) {
                    complete = false;
                    overflowMarker = true;
                }
            }
        } catch (IOException failure) {
            complete = false;
            overflowMarker = true;
        }
        this.writer = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "synesis-codex-evidence-writer");
            thread.setDaemon(true);
            return thread;
        });
        writer.submit(this::drain);
    }

    // region Public methods

    /**
     * Attempts to enqueue one event without blocking the protocol reader.
     *
     * @param category stable evidence category
     * @param fields   bounded semantic event fields
     * @param terminal whether the event is authoritative terminal/correlation evidence
     * @return {@code true} when queued or directly reserved
     */
    public boolean offer(String category, Map<String, ?> fields, boolean terminal) {
        Objects.requireNonNull(category, "category");
        Objects.requireNonNull(fields, "fields");
        var value = new LinkedHashMap<String, Object>();
        value.put("category", category);
        fields.forEach((key, item) -> value.put(String.valueOf(key), boundedValue(item, 0)));
        String encoded;
        try {
            encoded = ProviderJson.write(value);
        } catch (RuntimeException failure) {
            countDrop(category);
            return false;
        }
        var bytes = encoded.getBytes(StandardCharsets.UTF_8);
        if (persistedBytes >= MAX_JOURNAL_BYTES) {
            countDrop(category);
            return false;
        }
        if (bytes.length > MAX_ENTRY_BYTES) {
            var summary = new LinkedHashMap<String, Object>();
            summary.put("category", category);
            summary.put("truncated", true);
            summary.put("contentDigest", Sha256.hex(encoded));
            summary.put("originalBytes", bytes.length);
            encoded = ProviderJson.write(summary);
        }
        var entry = new Entry(category, encoded + System.lineSeparator(), terminal);
        synchronized (queueLock) {
            if (closedRequested) {
                countDrop(category);
                return false;
            }
            if (terminal && criticalQueue.size() < MAX_CRITICAL_QUEUE_ENTRIES) {
                if (queue.size() + criticalQueue.size() >= MAX_QUEUE_ENTRIES) {
                    Entry low = queue.stream().filter(item -> !item.terminal()).findFirst().orElse(null);
                    if (low == null) {
                        countDrop(category);
                        return false;
                    }
                    queue.remove(low);
                    countDrop(low.category());
                }
                criticalQueue.addLast(entry);
                queueLock.notifyAll();
                return true;
            }
            if (queue.size() + criticalQueue.size() >= MAX_QUEUE_ENTRIES) {
                Entry low = queue.stream().filter(item -> !item.terminal()).findFirst().orElse(null);
                if (low != null) {
                    queue.remove(low);
                    countDrop(low.category());
                } else {
                    countDrop(category);
                    return false;
                }
            }
            queue.addLast(entry);
            queueLock.notifyAll();
            return true;
        }
    }

    /**
     * Returns whether no journal omission has occurred.
     *
     * @return completeness state
     */
    public boolean evidenceComplete() {
        return complete;
    }

    /**
     * Returns the total omitted event count.
     *
     * @return omitted count
     */
    public long eventsDropped() {
        synchronized (accountingLock) {
            return eventsDropped;
        }
    }

    /**
     * Returns bytes durably written to this generation journal.
     *
     * @return persisted journal bytes
     */
    public long persistedBytes() {
        return persistedBytes;
    }

    /**
     * Returns whether an overflow marker has been recorded.
     *
     * @return overflow marker state
     */
    public boolean overflowMarker() {
        return overflowMarker;
    }

    /**
     * Returns the path for the generation journal.
     *
     * @return journal path
     */
    @SuppressWarnings("SameReturnValue") // The path is stable for this journal's lifetime.
    public Path journal() {
        return journal;
    }

    /**
     * Marks this generation incomplete when closing metadata cannot be persisted or an external owner
     * observes a journal failure.
     */
    public void markIncomplete() {
        synchronized (accountingLock) {
            complete = false;
            overflowMarker = true;
        }
    }

    /**
     * Closes the writer and attempts a bounded omission manifest.
     *
     * @throws IOException when the closing manifest cannot be written
     */
    @Override
    public void close() throws IOException {
        closedRequested = true;
        synchronized (queueLock) {
            queueLock.notifyAll();
        }
        writer.shutdown();
        try {
            if (!writer.awaitTermination(CLOSE_WAIT_SECONDS, TimeUnit.SECONDS)) {
                writer.shutdownNow();
            }
            if (!closed.await(CLOSE_WAIT_SECONDS, TimeUnit.SECONDS)) {
                markIncomplete();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        writeManifest();
    }

    // region Value bounding

    /**
     * Copies an event value within the entry bounds: long strings become a digest, and maps, lists and nesting are cut.
     *
     * @param value event value
     * @param depth nesting depth so far
     * @return bounded copy
     */
    private static Object boundedValue(Object value, int depth) {
        if (value == null || value instanceof Number || value instanceof Boolean) {
            return value;
        }
        if (value instanceof String text) {
            var bytes = text.getBytes(StandardCharsets.UTF_8);
            if (bytes.length <= MAX_ENTRY_BYTES) {
                return text;
            }
            return Map.of("truncated", true, "contentDigest", Sha256.hex(text), "originalBytes", bytes.length);
        }
        if (depth >= MAX_VALUE_DEPTH) {
            return boundedText(value);
        }
        if (value instanceof Map<?, ?> map) {
            var bounded = new LinkedHashMap<String, Object>();
            map.entrySet().stream().limit(MAX_COLLECTION_ITEMS).forEach(entry -> bounded.put(String.valueOf(entry.getKey()), boundedValue(entry.getValue(), depth + 1)));
            return bounded;
        }
        if (value instanceof List<?> list) {
            return list.stream().limit(MAX_COLLECTION_ITEMS).map(item -> boundedValue(item, depth + 1)).toList();
        }
        return boundedText(value);
    }

    /**
     * Renders a value as text cut to {@link #MAX_TEXT_CHARS}.
     *
     * @param value value
     * @return bounded text
     */
    private static String boundedText(Object value) {
        var text = String.valueOf(value);
        return text.length() > MAX_TEXT_CHARS ? text.substring(0, MAX_TEXT_CHARS) : text;
    }

    // region Writer

    /**
     * Writes queued entries, critical ones first, until close is requested and both queues are empty.
     */
    private void drain() {
        try {
            while (true) {
                Entry entry;
                synchronized (queueLock) {
                    while (queue.isEmpty() && criticalQueue.isEmpty() && !closedRequested) {
                        queueLock.wait(DRAIN_WAIT_MILLIS);
                    }
                    if (queue.isEmpty() && criticalQueue.isEmpty() && closedRequested) {
                        return;
                    }
                    entry = criticalQueue.isEmpty() ? queue.pollFirst() : criticalQueue.pollFirst();
                }
                persist(Objects.requireNonNull(entry, "journal entry"));
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            closed.countDown();
        }
    }

    /**
     * Appends one entry, or counts it as dropped when it would pass the journal bound or the write fails.
     *
     * @param entry entry
     */
    private void persist(Entry entry) {
        byte[] bytes = entry.encoded().getBytes(StandardCharsets.UTF_8);
        synchronized (accountingLock) {
            if (persistedBytes + bytes.length > MAX_JOURNAL_BYTES) {
                complete = false;
                overflowMarker = true;
                countDrop(entry.category());
                return;
            }
            // Bytes are reserved before the write so the accounting lock is never held while the filesystem may block,
            // and protocol readers keep draining stdout independently of persistence
            persistedBytes += bytes.length;
        }
        try {
            Files.createDirectories(journal.getParent());
            Files.writeString(journal, entry.encoded(), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE);
        } catch (IOException failure) {
            markIncomplete();
            countDrop(entry.category());
        }
    }

    /**
     * Counts one omitted event and marks the journal incomplete.
     *
     * @param category the event's category
     */
    private void countDrop(String category) {
        synchronized (accountingLock) {
            complete = false;
            overflowMarker = true;
            eventsDropped++;
            dropped.merge(category, 1L, Long::sum);
        }
    }

    /**
     * Writes the closing manifest beside the journal, shortened when it would pass its bound.
     *
     * @throws IOException if the manifest cannot be written
     */
    private void writeManifest() throws IOException {
        Map<String, Object> manifest = new LinkedHashMap<>();
        synchronized (accountingLock) {
            manifest.put("evidenceComplete", complete);
            manifest.put("evidenceOverflow", overflowMarker);
            manifest.put("overflowMarker", overflowMarker ? "evidence_overflow" : null);
            manifest.put("eventsDropped", eventsDropped);
            manifest.put("droppedCategories", new LinkedHashMap<>(dropped));
            manifest.put("persistedBytes", persistedBytes);
        }
        manifest.put("journal", journal.getFileName().toString());
        String encoded = ProviderJson.write(manifest);
        if (encoded.getBytes(StandardCharsets.UTF_8).length > MAX_CLOSING_SUMMARY_BYTES) {
            encoded = "{\"evidenceComplete\":" + complete + ",\"eventsDropped\":" + eventsDropped + ",\"manifestTruncated\":true}";
        }
        Path manifestPath = journal.resolveSibling(journal.getFileName() + ".manifest.json");
        Files.createDirectories(manifestPath.getParent());
        Files.writeString(manifestPath, encoded + System.lineSeparator(), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
    }

    // region Nested types

    /**
     * Represents one bounded evidence entry in the lifecycle journal.
     *
     * @param category evidence category
     * @param encoded  JSON line with its terminator
     * @param terminal whether it is terminal or correlation evidence
     */
    private record Entry(String category, String encoded, boolean terminal) {

    }
}
