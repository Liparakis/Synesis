/** The colour family a status is shown in. */
export type StatusTone = "good" | "warn" | "bad" | "neutral";

/** Statuses shown as healthy. */
const GOOD_STATUSES = ["LIVE", "RUNNING", "READY", "INSTALLED", "ACTIVE", "CONNECTED", "CONFIGURED", "HEALTHY", "OK", "PROJECT_MEMBER", "ESTABLISHED", "SUPPORTED", "SUCCESS"];

/** Statuses shown as needing a look, but not failed. */
const WARN_STATUSES = ["WARNING", "WARN", "DEGRADED", "WAITING", "WAITING_DEP", "CLAIM_HELD", "BLOCKED", "PENDING", "UNCONFIGURED"];

/** Statuses shown as failed or unreachable. */
const BAD_STATUSES = ["ERROR", "CRITICAL", "FAILED", "UNAVAILABLE", "UNREACHABLE", "IDENTITY_MISMATCH", "OFFLINE", "CONFLICT"];

/** Longest node id shown in full; a longer one is cut to its first {@link SHORT_NODE_PREFIX} characters. */
const SHORT_NODE_LENGTH = 16;

/** How many characters of a long node id are kept. */
const SHORT_NODE_PREFIX = 12;

/** Joins the class names that are set, skipping the ones a condition turned off. */
export function cx(...parts: Array<string | false | null | undefined>) {
  return parts.filter(Boolean).join(" ");
}

/** Shows a status code as words: `WAITING_DEP` becomes `WAITING DEP`, and an empty one `UNKNOWN`. */
export function formatStatus(value: string) {
  return (value || "UNKNOWN").replaceAll("_", " ");
}

/** Shows a time in the reader's locale, a dash when there is none, and the raw value when it is not a date. */
export function formatDate(value: string | number | null | undefined) {
  if (value === null || value === undefined || value === "") return "—";
  const date = new Date(value);
  if (Number.isNaN(date.valueOf())) return String(value);
  return date.toLocaleString([], {dateStyle: "medium", timeStyle: "short"});
}

/** Says how long ago a time was in its largest unit, such as `40 min`, so a lane nobody continued reads differently from a slow one. */
export function formatSpan(since: string, now: number = Date.now()) {
  const seconds = Math.max(0, Math.floor((now - new Date(since).valueOf()) / 1000));
  if (seconds < 60) return `${seconds} s`;
  if (seconds < 3600) return `${Math.floor(seconds / 60)} min`;
  return seconds < 48 * 3600 ? `${Math.floor(seconds / 3600)} h` : `${Math.floor(seconds / 86400)} d`;
}

/** Picks the colour family of a status; an unknown status is neutral. */
export function statusTone(value: string): StatusTone {
  const normalized = (value || "").toUpperCase();
  if (GOOD_STATUSES.includes(normalized)) return "good";
  if (WARN_STATUSES.includes(normalized)) return "warn";
  if (BAD_STATUSES.includes(normalized)) return "bad";
  return "neutral";
}

/** Shortens a node id for a table cell; the full id stays in the cell's title. */
export function shortNode(nodeId: string): string {
  return nodeId.length > SHORT_NODE_LENGTH ? nodeId.slice(0, SHORT_NODE_PREFIX) + "…" : nodeId;
}

/**
 * Says why an action failed: the sentence the table has for the control plane's error code, or else the error's own
 * message. Only the table's own keys count, so a code such as `constructor` cannot pick up an inherited property.
 */
export function failureMessage(error: unknown, messages: Readonly<Record<string, string>>, fallback: string): string {
  const code = error && typeof error === "object" && "code" in error && typeof error.code === "string" ? error.code : "";
  if (Object.hasOwn(messages, code)) return messages[code];
  return error instanceof Error ? error.message : fallback;
}
