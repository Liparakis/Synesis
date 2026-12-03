import {describe, expect, it} from "vitest";
import {ControlPlaneError} from "../api/controlPlane";
import {failureMessage, formatSpan} from "./format";

describe("formatSpan", () => {
  const now = Date.parse("2026-12-03T12:00:00Z");

  it("says a span in its largest unit", () => {
    expect(formatSpan("2026-12-03T11:59:30Z", now)).toBe("30 s");
    expect(formatSpan("2026-12-03T11:20:00Z", now)).toBe("40 min");
    expect(formatSpan("2026-12-03T07:00:00Z", now)).toBe("5 h");
    expect(formatSpan("2026-11-29T12:00:00Z", now)).toBe("4 d");
  });

  it("reads a time in the future as no time, since clocks of linked computers differ", () => {
    expect(formatSpan("2026-12-03T12:05:00Z", now)).toBe("0 s");
  });
});

describe("failureMessage", () => {
  const messages = {KNOWN: "A known refusal."};

  it("uses the table's sentence for a known code", () => {
    expect(failureMessage(new ControlPlaneError(409, "KNOWN", "raw"), messages, "fallback")).toBe("A known refusal.");
  });

  it("uses the error's own message for an unknown code, and the fallback for a non-error", () => {
    expect(failureMessage(new ControlPlaneError(409, "OTHER", "raw"), messages, "fallback")).toBe("raw");
    expect(failureMessage("nope", messages, "fallback")).toBe("fallback");
  });

  it("does not read inherited properties as table entries", () => {
    expect(failureMessage(new ControlPlaneError(409, "constructor", "raw"), messages, "fallback")).toBe("raw");
  });
});
