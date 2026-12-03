package org.synesis.workspace.provider;

import java.util.Map;

/**
 * Tokens one model request, or one whole run or turn, used, as a headless provider's output reports them, for {@code synesis agents usage}.
 *
 * <p>A provider reports either each request, which shows how full the context was at that moment, or a total for a run or turn,
 * which is what was spent; a reader sums the totals and takes the largest context of the requests, so nothing is counted twice.</p>
 *
 * @param requestId  the provider's identifier of the request, so a request repeated on several lines counts once; empty for a total
 * @param input      input tokens read without the cache
 * @param cacheRead  input tokens read from the provider's prompt cache
 * @param cacheWrite input tokens written to the provider's prompt cache
 * @param output     tokens the model wrote
 * @param total      {@code true} for the total of a run or turn, {@code false} for one request
 */
public record AgentTokenUsage(String requestId, long input, long cacheRead, long cacheWrite, long output, boolean total) {

    /**
     * Validates the usage.
     */
    public AgentTokenUsage {
        requestId = requestId == null ? "" : requestId;
        if (input < 0 || cacheRead < 0 || cacheWrite < 0 || output < 0) {
            throw new IllegalArgumentException("token counts are never negative: " + input + ", " + cacheRead + ", " + cacheWrite + ", " + output);
        }
    }

    /**
     * Returns how many tokens the model read for this request: the size of its context at that moment.
     *
     * @return input tokens, cached or not
     */
    public long context() {
        return input + cacheRead + cacheWrite;
    }

    /**
     * Reads a whole-number field of a provider's usage object.
     *
     * @param usage the usage object
     * @param field the field
     * @return its value, or zero when it is missing or not a number
     */
    public static long count(Map<?, ?> usage, String field) {
        return usage.get(field) instanceof Number number ? Math.max(0L, number.longValue()) : 0L;
    }
}
