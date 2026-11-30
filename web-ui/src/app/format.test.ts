import {describe, expect, it} from "vitest";
import {ControlPlaneError} from "../api/controlPlane";
import {failureMessage} from "./format";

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
