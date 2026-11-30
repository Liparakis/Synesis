import {describe, expect, it} from "vitest";
import {parseRoute, routePath} from "./routes";

describe("parseRoute", () => {
  it("reads a project view and round-trips its path", () => {
    const route = parseRoute("/projects/a%20b/network");
    expect(route).toEqual({kind: "project", projectId: "a b", view: "network"});
    expect(routePath(route)).toBe("/projects/a%20b/network");
  });

  it("falls back to the overview for an unknown view", () => {
    expect(parseRoute("/projects/p/nope")).toEqual({kind: "project", projectId: "p", view: "overview"});
  });

  it("opens the registry for a project id that is not valid percent-encoding instead of throwing", () => {
    expect(parseRoute("/projects/%E0%A4%A/overview")).toEqual({kind: "projects"});
  });
});
