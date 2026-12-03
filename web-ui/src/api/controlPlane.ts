/** How the page stands with the control plane: connecting, live, live but resynchronizing, or unreachable. */
export type ConnectionState = "CONNECTING" | "LIVE" | "DEGRADED" | "OFFLINE";

/** The project runtime serving the page, and the counts it projects. */
export interface RuntimeSnapshot {
  status: string;
  apiVersion: string;
  version: string;
  activeProjectCount: number;
  headSequence: number;
  activeAgentCount: number;
  connectedPeerCount: number;
  networkStatus: string;
  relayStatus: string;
}

/** The identity and location of a project. */
export interface ProjectSnapshot {
  id: string;
  name: string;
  path: string;
  createdAt: string;
}

/** A project in the installation registry, with when it was seen and whether its runtime is live. */
export interface KnownProjectSnapshot extends ProjectSnapshot {
  firstObservedAt: string;
  lastObservedAt: string;
  status: "LIVE" | "INACTIVE" | "UNAVAILABLE" | "IDENTITY_MISMATCH";
}

/** A provider and whether its managed files are installed in the project. */
export interface ProviderSnapshot {
  id: string;
  supportLevel: string;
  status: string;
}

/** A claim selector as the runtime sends it; older runtimes name the kind `type`. */
export interface SelectorSnapshot {
  kind?: string;
  type?: string;
  value?: string;

  [key: string]: unknown;
}

/** A participant of the project: its provider, goal, state, claims and current work. */
export interface AgentSnapshot {
  id: string;
  provider: string;
  goal: string;
  state: string;
  lastVerifiedActivity: string | null;
  claims: SelectorSnapshot[];
  currentWork: WorkIntentSnapshot | null;
  waitingOn: string[];
  /** When the participant became suspended, while nobody has continued its held lane; absent from an older runtime. */
  heldSince?: string | null;
  /** How many lanes are bound to the contracts of its held lane, so wait on it. */
  boundLanes?: number;
}

/** The work a participant announced. */
export interface WorkIntentSnapshot {
  intentId: string;
  taskId: string;
  goal: string;
  acceptance: string;
  status: string;
  role: string;
  workGroupId: string;
}

/** A WorkGroup and the participants working in it. */
export interface WorkGroupSnapshot {
  id: string;
  status: string;
  version: number;
  goal: string;
  acceptance: string;
  participants: string[];
}

/** A lane's claim on paths, with the claims it collides with. */
export interface ClaimSnapshot {
  intentId: string;
  participant: string;
  workGroupId: string;
  role: string;
  state: string;
  selectors: SelectorSnapshot[];
  conflicts: Array<{ participant: string; intentId: string; selector: SelectorSnapshot }>;
}

/** A capability request between two lanes and the contract it was asked under. */
export interface CapabilitySnapshot {
  handle: string;
  capability: string;
  requester: string;
  owner: string;
  state: string;
  reason: string;
  createdAtEpochMillis: number;
  updatedAtEpochMillis: number;
  contract: {
    inputs: string[];
    output: string;
    requiredBehavior: string;
    acceptanceTests: string[];
  };
}

/** A member of a conversation: its participant and claims, or `ended` once its lane closed. */
export interface ConversationMemberSnapshot {
  participant?: string;
  claims?: string[];
  lane?: string;
}

/** One message of a conversation. */
export interface ConversationMessageSnapshot {
  from: ConversationMemberSnapshot;
  sentAtEpochMillis: number;
  text: string;
}

/** The latest messages of one conversation; `earlierMessages` counts the ones left out. */
export interface ConversationSnapshot {
  conversation: string;
  members: ConversationMemberSnapshot[];
  earlierMessages: number;
  messages: ConversationMessageSnapshot[];
}

/** Something waiting for the operator; `raisedBy` is empty when Synesis raised it itself. */
export interface OperatorRequestSnapshot {
  id: string;
  condition: string;
  raisedBy: string;
  summary: string;
  evidence: string;
}

/** A task of the project and the capability it asks for. */
export interface TaskSnapshot {
  id: string;
  title: string;
  capability: string;
  owner: string;
  /** The WorkGroup its lanes work in, when exactly one is known. */
  workGroupId?: string | null;
}

/** A snapshot whose reviewers disagreed: open while its state is review_disputed, otherwise the state says how it ended. */
export interface DisputeSnapshot {
  snapshotId: string;
  taskId?: string;
  workGroupId?: string | null;
  author?: string;
  verdicts: Record<string, string>;
  state: string;
}

/** Work kept in the trash: taken over, finished after its goal was met, or given up in a dispute (ADR-0098 step 7). */
export interface TrashSnapshot {
  laneId: string;
  epoch: number;
  taskId: string;
  workGroupId: string;
  commit: string;
  reason: string;
  trashedBy: string;
  restoredInto: string[];
  emptied: boolean;
}

/** Who owns a capability, through which task, and the scopes it protects. */
export interface OwnershipSnapshot {
  capability: string;
  taskId: string;
  workGroupId?: string | null;
  owner: string;
  protectedScopes: string[];
  intentVersion: number;
}

/** A physical peer session of the runtime. */
export interface NetworkPeerSnapshot {
  nodeId: string;
  sessionId: string;
  liveness: string;
  usable: boolean;
  establishedAt: string;
  authenticated: boolean;
  health: string;
}

/** The route the runtime chose to another node. */
export interface NetworkRouteSnapshot {
  kind: string;
  destinationNodeId: string;
  path: string[];
  nextHop: string;
  relayNodeId: string;
}

/** A node of the signed membership. */
export interface OverlayMemberSnapshot {
  nodeId: string;
  status: string;
}

/** A connection between two nodes of the overlay. */
export interface OverlayEdgeSnapshot {
  from: string;
  to: string;
  status: string;
}

/** The signed membership of the overlay, and its direct and desired connections. */
export interface OverlaySnapshot {
  status: string;
  authorityNodeId: string;
  revision: number;
  memberCount: number;
  expiresAt: string;
  members: OverlayMemberSnapshot[];
  directEdges: OverlayEdgeSnapshot[];
  desiredEdges: OverlayEdgeSnapshot[];
}

/** The relay this runtime uses, when it has one. */
export interface RelaySnapshot {
  status: string;
  localAddress: string;
  activeConnections: number;
  configured: boolean;
  connected: boolean;
  relayIdentity: string;
  authorized: boolean;
  activeRouteUsage: number;
}

/** The network as the runtime sees it: peers, routes, overlay and relay. */
export interface NetworkSnapshot {
  status: string;
  peers: NetworkPeerSnapshot[];
  routes: NetworkRouteSnapshot[];
  overlay: OverlaySnapshot;
  relay: RelaySnapshot;
}

/** One finding of the doctor. */
export interface DiagnosticFinding {
  code: string;
  /** The part of the setup it is about: project, environment, network or work_groups. */
  group?: string;
  /** How sure the doctor is: confirmed, suspected or advice. */
  mark?: string;
  /** One command or step a person can take. */
  fix?: string;
  severity: string;
  confidence: string;
  summary: string;
  explanation: string;
  affectedResourceType: string;
  repairSupported: boolean;
  recommendation: string;
}

/** The doctor's latest report on the project. */
export interface DiagnosticsSnapshot {
  schemaVersion: string;
  reportId: string;
  projectId: string;
  timestampEpochMillis: number;
  overallStatus: string;
  criticalCount: number;
  errorCount: number;
  warningCount: number;
  infoCount: number;
  cleanupRecommended: boolean;
  reconciliationRecommended: boolean;
  repairAvailable: boolean;
  findings: DiagnosticFinding[];
}

/** One computer of a shared project. state is SELF, CONNECTED, DISCONNECTED (away) or RUNTIME_STOPPED. */
export interface MemberSnapshot {
  nodeId: string;
  self: boolean;
  owner: boolean;
  state: string;
  since: string | null;
  lastReceived: string | null;
}

/** A set of agents the project's runtime started for the page, with what it last printed. */
export interface AgentRunSnapshot {
  id: string;
  state: string;
  agents: string[];
  recent: string[];
}

/** One agent to start: an installed provider, and optionally the model and effort to run it with. */
export interface AgentChoice {
  provider: string;
  model?: string;
  effort?: string;
}

/** Who belongs to the project; `members` is empty for a project on one computer. */
export interface MembershipSnapshot {
  shared: boolean;
  owner: string | null;
  self: string | null;
  selfIsOwner: boolean;
  members: MemberSnapshot[];
}

/** Everything the page shows, as one authoritative projection of the runtime's state. */
export interface Snapshot {
  apiVersion: string;
  runtime: RuntimeSnapshot;
  project: ProjectSnapshot | null;
  knownProjects: KnownProjectSnapshot[];
  providers: ProviderSnapshot[];
  agents: AgentSnapshot[];
  workgroups: WorkGroupSnapshot[];
  claims: ClaimSnapshot[];
  capabilities: CapabilitySnapshot[];
  conversations: ConversationSnapshot[];
  operatorRequests: OperatorRequestSnapshot[];
  tasks: TaskSnapshot[];
  disputes: DisputeSnapshot[];
  trash: TrashSnapshot[];
  ownerships: OwnershipSnapshot[];
  membership: MembershipSnapshot;
  agentRuns: AgentRunSnapshot[];
  network: NetworkSnapshot;
  onboarding?: OnboardingSnapshot;
  diagnostics: DiagnosticsSnapshot;
}

/** A created invitation, to be sent to the other computer. */
export interface InviteResponse {
  apiVersion: string;
  operationId: string;
  inviteUri: string;
  peerIdentity: string;
  expiresAt: string;
  state: string;
  /** "PROJECT" for a project invitation; absent for a plain connection invitation. */
  kind?: string;
  /** The inviter's code remote URL (no credentials); null when the project has none. */
  codeRemoteUrl?: string | null;
  /** The Git remote that URL belongs to; null when there is no URL. */
  codeRemoteName?: string | null;
  /** Why there is no URL: NO_GIT_REMOTE, SEVERAL_GIT_REMOTES, CODE_REMOTE_MISSING or URL_NOT_SHAREABLE. */
  codeRemoteReason?: string | null;
}

/** What a project invitation says, read before anything is done with it. */
export interface ProjectLinkDescription {
  apiVersion: string;
  hostNodeId: string;
  projectId: string;
  /** The folder name of the project when this computer knows it. */
  projectName?: string | null;
  codeRemoteUrl?: string | null;
  expiresAt: string;
}

/** What opening a project invitation answers: connecting, or a request for the folder that holds the project. */
export interface ProjectLinkResponse {
  apiVersion: string;
  state: "CONNECTING" | "PROJECT_NOT_FOUND";
  projectId?: string;
  hostNodeId?: string;
  codeRemoteUrl?: string | null;
  operationId?: string;
  answerUri?: string;
  peerIdentity?: string;
  expiresAt?: string;
  folder?: string;
  codeRemote?: string | null;
  /** Whether this computer can fetch from codeRemote without a prompt: REACHABLE, or the refusal code. */
  codeRemoteCheck?: string;
  /** Git's reason and what to run when the check failed. */
  codeRemoteDetail?: string;
}

/** A computer that opened the project's invitation and waits for the owner's answer. */
export interface JoinRequestSnapshot {
  nodeId: string;
  requestedAt: string;
  expiresAt: string;
}

/** A joined connection invitation, with the answer link for the inviter. */
export interface JoinResponse {
  apiVersion: string;
  operationId: string;
  answerUri: string;
  peerIdentity: string;
  expiresAt: string;
  state: string;
}

/** The state of a control-plane operation. */
export interface OperationResponse {
  apiVersion: string;
  operationId: string;
  state: string;
}

/** A local project an invitation could be routed to. */
export interface ProjectSelectionProject {
  projectId: string;
  displayName: string;
}

/** An invitation waiting for the person to choose which local project takes it. */
export interface ProjectSelection {
  apiVersion?: string;
  state: "PROJECT_SELECTION_REQUIRED";
  selectionId: string;
  expiresAt: string;
  projects: ProjectSelectionProject[];
}

/** A join this computer started and that is not settled yet. */
export interface PendingJoinSnapshot {
  operationId: string;
  state: string;
  expiresAt: string;
}

/** The joins in progress, from this computer and to it. */
export interface OnboardingSnapshot {
  pendingJoins: PendingJoinSnapshot[];
  /** Computers that opened this project's invitation and wait for the owner's decision. */
  joinRequests: JoinRequestSnapshot[];
}

/** What looking again at the operator requests found. */
export interface OperatorRecheckResult {
  state: string;
  reason: string | null;
  failed: boolean;
  openRequests: number;
}

/** One event of the control plane's event stream. */
export interface ServerEvent {
  type: string;
  id: string;
  data: Record<string, unknown>;
}

/** The folder the person chose in the system folder picker, or that they cancelled. */
export interface ProjectFolderChoice {
  state: "SELECTED" | "CANCELLED";
  path: string;
  name: string;
}

/** A refusal of the control plane: its HTTP status and stable error code. */
export class ControlPlaneError extends Error {
  /** The HTTP status of the refused request. */
  readonly status: number;

  /** The control plane's stable error code, or `REQUEST_FAILED` when the body named none. */
  readonly code: string;

  /** Creates the refusal of one request. */
  constructor(status: number, code: string, message: string) {
    super(message);
    this.name = "ControlPlaneError";
    this.status = status;
    this.code = code;
  }
}

/** The path every control-plane route starts with. */
const API_PREFIX = "/api/v1";

/**
 * Takes the one-time bootstrap token out of the address, so a copied or bookmarked address never carries it. The
 * selection and invitation the tab was opened for stay until the page has used them.
 */
export function consumeBootstrapToken(): string | null {
  const raw = window.location.hash.replace(/^#/, "");
  const params = new URLSearchParams(raw);
  const token = params.get("bootstrap");
  if (token) {
    // The bootstrap token goes; what the link that opened this tab carried stays until the page has used it.
    const kept = new URLSearchParams();
    for (const key of ["selectionId", "projectLink"]) {
      const value = params.get(key);
      if (value) kept.set(key, value);
    }
    const suffix = kept.size > 0 ? `#${kept.toString()}` : "";
    window.history.replaceState(null, "", `${window.location.pathname}${window.location.search}${suffix}`);
  }
  return token;
}

/** The invitation selection the tab was opened for, if any. */
export function selectionIdFromLocation(): string | null {
  const raw = window.location.hash.replace(/^#/, "");
  return new URLSearchParams(raw).get("selectionId");
}

/** The project invitation a clicked synesis:// link handed to this tab, if any. */
export function projectLinkFromLocation(): string | null {
  const raw = window.location.hash.replace(/^#/, "");
  return new URLSearchParams(raw).get("projectLink");
}

/** Drops the selection and invitation from the address once the page has used them. */
export function clearSelectionId(): void {
  window.history.replaceState(null, "", `${window.location.pathname}${window.location.search}`);
}

/** A snapshot as a runtime may send it: one built before membership was added has none. */
type SnapshotInput = Omit<Snapshot, "membership" | "agentRuns"> & {membership?: Partial<MembershipSnapshot>; agentRuns?: AgentRunSnapshot[]};

/** Fills every list and section a runtime left out, so the views never meet a missing field. */
export function normalizeSnapshot(input: SnapshotInput): Snapshot {
  const network = input.network ?? ({} as NetworkSnapshot);
  const overlay = network.overlay ?? ({} as OverlaySnapshot);
  const relay = network.relay ?? ({} as RelaySnapshot);
  return {
    ...input,
    knownProjects: input.knownProjects ?? [],
    providers: input.providers ?? [],
    agents: input.agents ?? [],
    workgroups: input.workgroups ?? [],
    claims: input.claims ?? [],
    capabilities: input.capabilities ?? [],
    conversations: input.conversations ?? [],
    operatorRequests: input.operatorRequests ?? [],
    agentRuns: input.agentRuns ?? [],
    tasks: input.tasks ?? [],
    disputes: input.disputes ?? [],
    trash: input.trash ?? [],
    ownerships: input.ownerships ?? [],
    membership: {
      shared: input.membership?.shared ?? false,
      owner: input.membership?.owner ?? null,
      self: input.membership?.self ?? null,
      selfIsOwner: input.membership?.selfIsOwner ?? false,
      members: input.membership?.members ?? [],
    },
    onboarding: {
      pendingJoins: input.onboarding?.pendingJoins ?? [],
      joinRequests: input.onboarding?.joinRequests ?? [],
    },
    network: {
      status: network.status ?? "UNCONFIGURED",
      peers: network.peers ?? [],
      routes: network.routes ?? [],
      overlay: {
        status: overlay.status ?? "UNCONFIGURED",
        authorityNodeId: overlay.authorityNodeId ?? "",
        revision: overlay.revision ?? 0,
        memberCount: overlay.memberCount ?? 0,
        expiresAt: overlay.expiresAt ?? "",
        members: overlay.members ?? [],
        directEdges: overlay.directEdges ?? [],
        desiredEdges: overlay.desiredEdges ?? [],
      },
      relay: {
        status: relay.status ?? "DISABLED",
        localAddress: relay.localAddress ?? "",
        activeConnections: relay.activeConnections ?? 0,
        configured: relay.configured ?? false,
        connected: relay.connected ?? false,
        relayIdentity: relay.relayIdentity ?? "",
        authorized: relay.authorized ?? false,
        activeRouteUsage: relay.activeRouteUsage ?? 0,
      },
    },
    diagnostics: {
      ...(input.diagnostics ?? ({} as DiagnosticsSnapshot)),
      findings: input.diagnostics?.findings ?? [],
    },
  };
}

/** Reads one server-sent event block; a block without data is not an event. */
export function parseSseBlock(block: string): ServerEvent | null {
  let type = "message";
  let id = "";
  const data: string[] = [];
  for (const line of block.split(/\r?\n/)) {
    if (line.startsWith("event:")) type = line.slice(6).trim();
    if (line.startsWith("id:")) id = line.slice(3).trim();
    if (line.startsWith("data:")) data.push(line.slice(5).trimStart());
  }
  if (data.length === 0) return null;
  return {type, id, data: JSON.parse(data.join("\n")) as Record<string, unknown>};
}

/** Reads the error a refused request carries, or names its status when the body is not JSON. */
async function readError(response: Response): Promise<ControlPlaneError> {
  let code = "REQUEST_FAILED";
  let message = `Control plane request failed (${response.status})`;
  try {
    const body = (await response.json()) as { error?: { code?: string; message?: string } };
    code = body.error?.code ?? code;
    message = body.error?.message ?? message;
  } catch {
    // Preserve the stable status-based error when the server did not return JSON.
  }
  return new ControlPlaneError(response.status, code, message);
}

// The session survives a reload of its own tab and nothing else: session storage is per tab and
// is gone when the tab closes. The bootstrap token in the address is already spent by then.
const SESSION_KEY = "synesis.control.session";

/** The session this tab stored before a reload, if it is still well formed. */
function storedSession(): {sessionToken: string; csrfToken: string} | null {
  try {
    const stored = JSON.parse(window.sessionStorage.getItem(SESSION_KEY) ?? "null") as {sessionToken?: unknown; csrfToken?: unknown} | null;
    return stored && typeof stored.sessionToken === "string" && typeof stored.csrfToken === "string"
      ? {sessionToken: stored.sessionToken, csrfToken: stored.csrfToken} : null;
  } catch {
    return null;
  }
}

/** Stores the tab's session for a reload, or forgets it. */
function storeSession(session: {sessionToken: string; csrfToken: string} | null): void {
  try {
    if (session) window.sessionStorage.setItem(SESSION_KEY, JSON.stringify(session));
    else window.sessionStorage.removeItem(SESSION_KEY);
  } catch {
    // Without session storage a reload asks for the synesis ui command again, as before.
  }
}

/**
 * The control-plane API of one tab. Every request carries the session token in a header rather than a cookie, so
 * another site cannot make the browser send it, and every command also carries the CSRF token.
 */
export class ControlPlaneClient {
  /** The tab's session token, sent with every request. */
  private sessionToken = "";

  /** The tab's CSRF token, sent with every command. */
  private csrfToken = "";

  /** Exchanges the one-time bootstrap token for a session, stores it for a reload, and reads the first snapshot. */
  async startSession(bootstrapToken: string): Promise<Snapshot> {
    const response = await fetch(`${API_PREFIX}/session`, {
      method: "POST",
      headers: {"Content-Type": "application/json"},
      body: JSON.stringify({bootstrapToken}),
    });
    if (!response.ok) throw await readError(response);
    const credentials = (await response.json()) as { sessionToken: string; csrfToken: string };
    this.sessionToken = credentials.sessionToken;
    this.csrfToken = credentials.csrfToken;
    storeSession({sessionToken: this.sessionToken, csrfToken: this.csrfToken});
    return this.snapshot();
  }

  /**
   * Picks up the session this tab already had, after a reload. Returns null when there is none or
   * the runtime no longer accepts it.
   */
  async resumeSession(): Promise<Snapshot | null> {
    const stored = storedSession();
    if (!stored) return null;
    this.sessionToken = stored.sessionToken;
    this.csrfToken = stored.csrfToken;
    try {
      return await this.snapshot();
    } catch (error) {
      if (error instanceof ControlPlaneError && error.status === 401) storeSession(null);
      this.sessionToken = "";
      this.csrfToken = "";
      return null;
    }
  }

  /** Reads the current snapshot. */
  async snapshot(): Promise<Snapshot> {
    const response = await this.request(`${API_PREFIX}/snapshot`);
    return normalizeSnapshot((await response.json()) as SnapshotInput);
  }

  /** Creates an invitation for another computer, for the project when `project` is set. */
  async invite(expectedPeer?: string, openRouterPort = false, project = false): Promise<InviteResponse> {
    return this.command<InviteResponse>("invite", {...(expectedPeer ? {expectedPeer} : {}), ...(openRouterPort ? {openRouterPort} : {}), ...(project ? {project} : {})});
  }

  /** Opens a project invitation: finds the project's folder, follows the inviter, and connects. */
  async openProjectLink(link: string, folder?: string): Promise<ProjectLinkResponse> {
    return this.command<ProjectLinkResponse>("open-project-link", {link, ...(folder ? {folder} : {})});
  }

  /** Reads a project invitation without joining. */
  async describeProjectLink(link: string): Promise<ProjectLinkDescription> {
    return this.command<ProjectLinkDescription>("describe-project-link", {link});
  }

  /** Lets a computer that asked to join into the project (owner only). */
  async acceptJoin(nodeId: string): Promise<Record<string, unknown>> {
    return this.command<Record<string, unknown>>("accept-join", {nodeId});
  }

  /** Turns down a computer that asked to join, and disconnects it. */
  async declineJoin(nodeId: string): Promise<Record<string, unknown>> {
    return this.command<Record<string, unknown>>("decline-join", {nodeId});
  }

  /** Joins from a plain connection invitation. */
  async join(inviteUri: string): Promise<JoinResponse> {
    return this.command<JoinResponse>("join", {inviteUri});
  }

  /** Hands the inviter the answer link of a computer on another network. */
  async answer(operationId: string, answerUri: string): Promise<OperationResponse> {
    return this.command<OperationResponse>("answer", {operationId, answerUri});
  }

  /** Reads the invitation selection the tab was opened for. */
  async projectSelection(selectionId: string): Promise<ProjectSelection> {
    const response = await this.request(`${API_PREFIX}/selection/${encodeURIComponent(selectionId)}`);
    return (await response.json()) as ProjectSelection;
  }

  /** Routes an invitation to the chosen local project. */
  async selectProject(selectionId: string, projectId: string): Promise<Record<string, unknown>> {
    return this.command<Record<string, unknown>>("select-project", {selectionId, projectId});
  }

  /** Adds a folder to the project registry, initializing it when it is not a project yet. */
  async registerProject(path: string): Promise<Record<string, unknown>> {
    return this.command<Record<string, unknown>>("register-project", {path});
  }

  /** Opens the system folder picker on the runtime's computer. */
  async chooseProject(): Promise<ProjectFolderChoice> {
    return this.command<ProjectFolderChoice>("choose-project", {});
  }

  /** Removes any number of projects from the registry in one durable step. */
  async removeProjects(projectIds: string[]): Promise<Record<string, unknown>> {
    return this.command<Record<string, unknown>>("remove-project", {projectIds});
  }

  /** Brings trashed work back in a work group of its own. */
  async restoreTrash(laneId: string, epoch: number): Promise<Record<string, unknown>> {
    return this.command<Record<string, unknown>>("restore-trash", {laneId, epoch});
  }

  /** Deletes trashed work for good, on every computer; the person has confirmed it. */
  async emptyTrash(laneId: string, epoch: number): Promise<Record<string, unknown>> {
    return this.command<Record<string, unknown>>("empty-trash", {laneId, epoch, confirmed: true});
  }

  /** Asks Synesis to look again at what its operator requests wait for, and to integrate what was waiting. */
  async recheckOperatorRequests(): Promise<OperatorRecheckResult> {
    return this.command<OperatorRecheckResult>("recheck-operator-requests", {});
  }

  /** Closes a request an agent put to the operator; Synesis closes the ones it raised itself. */
  async closeOperatorRequest(requestId: string): Promise<Record<string, unknown>> {
    return this.command<Record<string, unknown>>("close-operator-request", {requestId});
  }

  /** Starts agents on providers installed in the project: with a task, or with none (task null) so they wait for one. */
  async startAgents(agents: AgentChoice[], task: string | null): Promise<{runId: string; state: string}> {
    return this.command<{runId: string; state: string}>("start-agents", task === null ? {agents, waitForTask: true} : {agents, prompt: task});
  }

  /** Stops a set of agents this page started. */
  async stopAgents(runId: string): Promise<Record<string, unknown>> {
    return this.command<Record<string, unknown>>("stop-agents", {runId});
  }

  /** Gives the agents that wait for a task their task, or replaces the task of those working. It is only text for them: it grants nothing. */
  async sendAgentTask(text: string): Promise<Record<string, unknown>> {
    return this.command<Record<string, unknown>>("send-agent-task", {text});
  }

  /** Removes a computer from the project (owner only); the person has confirmed it. */
  async removeMember(nodeId: string): Promise<Record<string, unknown>> {
    return this.command<Record<string, unknown>>("remove-member", {nodeId, confirmed: true});
  }

  /**
   * Follows the event stream until stopped, reconnecting after a dropped stream or a failure. A refused session ends it,
   * since reconnecting with the same token cannot succeed.
   *
   * @returns a function that stops following the stream
   */
  startEvents(handlers: {
    onSnapshot(snapshot: Snapshot): void;
    onEvent(event: ServerEvent): void;
    onError(error: Error): void;
  }): () => void {
    let stopped = false;
    let controller: AbortController | undefined;

    const run = async (): Promise<void> => {
      while (!stopped) {
        controller = new AbortController();
        try {
          const response = await fetch(`${API_PREFIX}/events`, {
            headers: {Accept: "text/event-stream", "X-Synesis-Control-Session": this.sessionToken},
            signal: controller.signal,
          });
          if (!response.ok || !response.body) throw await readError(response);
          await consumeSse(response.body, (event) => {
            if (event.type === "snapshot") {
              const snapshot = event.data.snapshot as Snapshot;
              handlers.onSnapshot(normalizeSnapshot(snapshot));
            } else {
              handlers.onEvent(event);
            }
          });
          if (!stopped) await delay(400);
        } catch (error) {
          if (stopped) return;
          if (error instanceof ControlPlaneError && (error.status === 401 || error.status === 403)) {
            handlers.onError(error);
            return;
          }
          handlers.onError(error instanceof Error ? error : new Error("SSE connection failed"));
          await delay(1_000);
        }
      }
    };
    void run();
    return () => {
      stopped = true;
      controller?.abort();
    };
  }

  /** Posts one command with both tokens and reads its answer. */
  private async command<T>(name: string, body: Record<string, unknown>): Promise<T> {
    const response = await this.request(`${API_PREFIX}/commands/${name}`, {
      method: "POST",
      headers: {"Content-Type": "application/json", "X-Synesis-Control-CSRF": this.csrfToken},
      body: JSON.stringify(body),
    });
    return (await response.json()) as T;
  }

  /** Sends one request with the session token, turning a refusal into a {@link ControlPlaneError}. */
  private async request(url: string, init: RequestInit = {}): Promise<Response> {
    const headers = new Headers(init.headers);
    headers.set("X-Synesis-Control-Session", this.sessionToken);
    const response = await fetch(url, {...init, headers});
    if (!response.ok) throw await readError(response);
    return response;
  }
}

/** Reads a server-sent event stream to its end, handing each complete event over as it arrives. */
async function consumeSse(stream: ReadableStream<Uint8Array>, onEvent: (event: ServerEvent) => void): Promise<void> {
  const reader = stream.getReader();
  const decoder = new TextDecoder();
  let buffer = "";
  while (true) {
    const {done, value} = await reader.read();
    buffer += decoder.decode(value, {stream: !done});
    let separator = buffer.indexOf("\n\n");
    while (separator >= 0) {
      const block = buffer.slice(0, separator);
      buffer = buffer.slice(separator + 2);
      const event = parseSseBlock(block);
      if (event) onEvent(event);
      separator = buffer.indexOf("\n\n");
    }
    if (done) return;
  }
}

/** Waits the given number of milliseconds. */
function delay(milliseconds: number): Promise<void> {
  return new Promise((resolve) => window.setTimeout(resolve, milliseconds));
}
