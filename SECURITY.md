# Security policy

Synesis runs AI agents on your code and connects computers to each other, so security problems matter. Thank you for
reporting them responsibly.

## Reporting a vulnerability

**Do not open a public issue.** Report it privately through GitHub:
[Security → Report a vulnerability](https://github.com/Liparakis/Synesis/security/advisories/new).

Please include:

- what an attacker can do, and what they need first (a local account, a linked computer, a crafted project, a network
  position);
- the steps to reproduce it, or a proof of concept;
- `synesis version` and your operating system.

You can expect an answer within 7 days. Once the problem is confirmed, we agree with you on a date to publish it, after
a fixed release is out. We credit you in the advisory unless you would rather not be named.

## Supported versions

Synesis is pre-release. Fixes go into the newest release only; please check that the problem is still there in the
newest release before you report it.

## What is in scope

- The `synesis` command, its local runtime and daemon, and the MCP server.
- Synesis Link: invitations, node identity, the encrypted connection, and what one linked computer can make another do.
- How Synesis enforces claims, reviews, grants, sandboxing and operator decisions for the agents it runs.
- The installer and the release files, including their signatures and attestations.

Problems in Claude Code, Codex or another agent itself belong to that agent's maintainers. A finding where an agent
breaks out of the limits Synesis sets for it is in scope.

## What Synesis assumes

The [threat model](docs/security/THREAT_MODEL.md) describes the trust boundaries and the risks that remain. One that
surprises people: the `.synesis` folder is hidden on Windows only for convenience. Hiding it is not a security
boundary.
