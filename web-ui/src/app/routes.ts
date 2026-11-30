/** The views of one project, each a tab in the project rail and the last segment of its path. */
export type ProjectView = "overview" | "agents" | "coordination" | "trash" | "network" | "diagnostics";

/** The project tabs in the order the rail shows them. */
export const projectTabs: Array<{id: ProjectView; label: string}> = [
  {id: "overview", label: "Overview"},
  {id: "agents", label: "Agents"},
  {id: "coordination", label: "Coordination"},
  {id: "trash", label: "Trash"},
  {id: "network", label: "Network"},
  {id: "diagnostics", label: "Diagnostics"},
];

/** A page of the UI: the project registry, or one view of one project. */
export type Route =
  | {kind: "projects"}
  | {kind: "project"; projectId: string; view: ProjectView};

/**
 * Reads the page from a path. An unknown path is the registry, an unknown view the overview, and a project id that is
 * not valid percent-encoding the registry, so a mistyped address cannot stop the page from starting.
 */
export function parseRoute(path = typeof window === "undefined" ? "/projects" : window.location.pathname): Route {
  const parts = path.split("/").filter(Boolean);
  if (parts[0] !== "projects" || !parts[1]) return {kind: "projects"};
  let projectId: string;
  try {
    projectId = decodeURIComponent(parts[1]);
  } catch {
    return {kind: "projects"};
  }
  const requestedView = parts[2] as ProjectView | undefined;
  const view = projectTabs.some((tab) => tab.id === requestedView) ? requestedView! : "overview";
  return {kind: "project", projectId, view};
}

/** Writes the path of a page, the inverse of {@link parseRoute}. */
export function routePath(route: Route) {
  return route.kind === "projects" ? "/projects" : "/projects/" + encodeURIComponent(route.projectId) + "/" + route.view;
}
