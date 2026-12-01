# Synesis

Synesis lets several AI coding agents (Claude Code, Codex) work on one Git project at the same time, on one computer
or across several, without stepping on each other.

- Each agent **claims** the files it works on, so two agents never edit the same thing at once.
- Every change is **reviewed and validated** before it reaches the main branch. Only main has to stay stable.
- Computers that lose their connection **keep working apart** and merge again when they meet, the way Git branches do.
- Synesis starts no work of its own. You tell the agents what to do; Synesis keeps them out of each other's way and
  shows you what needs you.

Synesis is not trying to compete with Zed's AI workflow or with the agent harnesses themselves, such as Claude Code and
Codex. It does the opposite: it lets the agents you already use collaborate, without forcing you into another harness.

> **Status: early preview. It has bugs, and it can break.**
>
> Synesis is one person's project. I could have kept polishing it on my own for months, but I would rather let people
> try it now and help find what is wrong. Expect rough edges: commands and file formats can still change between
> versions, some multi-computer cases still need a person to step in, the browser view (`synesis ui`) probably does not
> report everything correctly yet, and it has been tested much more on Windows and Linux than on macOS.
>
> Use it on a project whose work is pushed somewhere else first, so nothing you care about lives only in a Synesis
> folder. When something breaks, please [open an issue](https://github.com/Liparakis/Synesis/issues/new/choose): that
> is the most useful help there is right now.

## Install

Download the installer for your platform from the [releases](https://github.com/Liparakis/Synesis/releases) and run it:

| Platform | File                                                 |
|----------|------------------------------------------------------|
| Windows  | `synesis-windows-x64.exe`, `synesis-windows-arm64.exe` (setup wizard) |
| Linux    | `synesis-linux-x64`, `synesis-linux-arm64`           |
| macOS    | `synesis-macos-arm64`, `synesis-macos-x64`           |

The installer brings its own Java runtime, so nothing else is needed. It changes only what it says: the application
folder, your user `PATH`, the `synesis://` link handler and, if you tick it, one Windows Firewall rule. Uninstalling
removes all of them. Details: [bundle installation](docs/installation/bootstrap-install.md).

Every release file carries a GitHub build-provenance attestation, which you can check with:

```powershell
gh attestation verify synesis-windows-x64.exe --repo Liparakis/Synesis
```

The installers are **not code-signed yet**, so Windows SmartScreen and macOS Gatekeeper will warn before they run.
Signing for Windows is being set up through SignPath Foundation; see the [code signing policy](CODE_SIGNING_POLICY.md).
Until then, the attestation above is how you check that a file was built here.

## Start

You need at least one agent installed and signed in: [Claude Code](https://docs.anthropic.com/en/docs/claude-code) or
[Codex](https://github.com/openai/codex). Then, in a Git repository:

```powershell
synesis init      # finds the agents on this computer and connects them
synesis doctor    # checks that everything is in place
```

Start the agent in the project folder (`claude` or `codex`) and tell it what to do. To see what is going on:

```powershell
synesis status            # the project, each agent and its work, what needs you, other computers
synesis ui                # the same in the browser
synesis operator list     # the decisions that are waiting for you
```

To work on the same project from a second computer, run `synesis link invite` on the first and `synesis link join` on
the second.

[Getting started](docs/getting-started/README.md) walks through all of this, and the
[CLI reference](docs/cli/command-reference.md) lists every command.

## How it works, in short

Each project keeps an append-only coordination log in its `.synesis` folder. Agents talk to Synesis through an
[MCP](https://modelcontextprotocol.io) server that `synesis init` connects for them. Before an agent changes a file, it
claims the work; when it is done, another agent or a person reviews it, and only then is it merged into main. Linked
computers exchange that log and the code over an end-to-end encrypted QUIC connection (Synesis Link), so every
computer reaches the same state, and a computer that was away catches up when it reconnects.

The design decisions behind this are written down as [architecture decision records](docs/adr/).

## Privacy

Synesis sends no telemetry and no usage data. It connects to the network only for what you set up: the computers you
link, and one STUN request that finds this computer's public address for Link. The full list is in the Privacy section
of the [code signing policy](CODE_SIGNING_POLICY.md).

## Build from source

You need Java 25, Git, and Node.js 22 or later with `npm` on `PATH`. The Gradle Wrapper downloads the rest.

```powershell
.\gradlew.bat :cli:installDist --dependency-verification=strict    # Windows
./gradlew :cli:installDist --dependency-verification=strict        # Linux, macOS
```

The launcher is then in `cli/build/install/synesis/bin/`. To run every check, and for the installer (Go), see
[build and test](docs/development/build-and-test.md).

## Repository layout

| Folder           | What it holds                                                                 |
|------------------|-------------------------------------------------------------------------------|
| `link`           | Synesis Link: node identity, invitations and the encrypted QUIC connection    |
| `coordination`   | The coordination log: claims, reviews, work groups and merging across computers |
| `project-record` | The project's durable files under `.synesis`                                  |
| `workspace`      | Agent sessions, worktrees, validation and the local runtime                   |
| `mcp-contract`   | The MCP tool definitions                                                      |
| `mcp`            | The MCP server the agents connect to                                          |
| `cli`            | The `synesis` command and the release bundle                                  |
| `web-ui`         | The browser view behind `synesis ui` (TypeScript, React)                      |
| `bootstrap`      | The installer (Go)                                                            |
| `docs`           | Guides, architecture decisions, protocols and evidence                        |

## Documentation

- [Getting started](docs/getting-started/README.md)
- [Installation](docs/installation/bootstrap-install.md)
- [CLI reference](docs/cli/command-reference.md)
- [Providers: Claude Code, Codex and MCP](docs/providers/README.md)
- [Architecture](docs/architecture/README.md) and [architecture decisions](docs/adr/)
- [Threat model](docs/security/THREAT_MODEL.md)

## Contributing

Bug reports, ideas and pull requests are welcome. Read [CONTRIBUTING.md](CONTRIBUTING.md) first; everyone taking part
follows the [code of conduct](CODE_OF_CONDUCT.md). Please report security problems privately, as
[SECURITY.md](SECURITY.md) describes, not in a public issue.

## License

Copyright (C) 2026 Liparakis and the Synesis contributors.

Synesis is free software: you can redistribute it and modify it under the terms of the
[GNU Affero General Public License, version 3 only](LICENSE) (`AGPL-3.0-only`). It comes with no warranty. If you run a
modified version for others over a network, the license asks you to offer them its source code.

Third-party components shipped with Synesis keep their own licenses; see
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
