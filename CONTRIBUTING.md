# Contributing to Synesis

Thank you for wanting to help. This page says how to report a problem, how to propose a change, and what a change
needs before it can be merged.

## Reporting a bug or asking for a feature

Open an [issue](https://github.com/Liparakis/Synesis/issues/new/choose) and pick the form that fits. A good bug report
has:

- what you ran and what you expected;
- what happened instead, with the exact output;
- `synesis version` and your operating system;
- for an agent problem, which agent (Claude Code or Codex) and its version.

`synesis doctor` and `synesis agents log` print most of what is useful. They replace secret-looking values, but read the
output before you paste it.

**Security problems go to [SECURITY.md](SECURITY.md), not to a public issue.**

## Before you write code

For anything larger than a small fix, open an issue first and say what you want to change and why. Synesis keeps its
design decisions in [architecture decision records](docs/adr/); a change that alters one of them needs a new ADR, and
it is cheaper to agree on that before the code exists.

## Setting up

You need:

- Java 25 (the build uses the Gradle Wrapper, so no Gradle installation is needed);
- Git;
- Go 1.26 for the installer in `bootstrap`;
- Node.js 22 or later with `npm` on `PATH`, for the browser view in `web-ui` (Gradle runs `npm` for you).

Build the launcher:

```powershell
.\gradlew.bat :cli:installDist --dependency-verification=strict
```

Run every check:

```powershell
.\gradlew.bat check --dependency-verification=strict
Push-Location bootstrap; go test -count=1 ./...; go vet ./...; Pop-Location
```

On Linux and macOS use `./gradlew` instead of `.\gradlew.bat`.

The test suite starts tens of thousands of `git` processes, so on Windows it takes about 20 minutes. With Podman or
Docker installed, `scripts\linux-gate\run.ps1` runs the same gate in a Linux container in a few minutes, and
`scripts\linux-gate\run.ps1 :workspace:test --tests '*SomeTest'` runs one class. It does not test Windows behaviour
(file locking, paths, the launcher, the installer), so run the full Windows gate once before you open a pull request
that touches those. [Build and test](docs/development/build-and-test.md) has the details.

## Never use Synesis on this repository

Do not run `synesis init` in your checkout of Synesis, and do not let a Synesis-managed agent work on it. The source
checkout must never contain a `.synesis` folder. To try a change, build it and use it in a separate, disposable Git
repository.

## What a change needs

1. **One coherent change per pull request.** Fix the cause, not the symptom, and keep unrelated cleanup, renames and
   reformatting out of it.
2. **A test.** A bug fix comes with a test that fails without the fix. A new behaviour comes with tests for its edge
   cases: malformed input, retries, restarts and two actors at once, where they apply.
3. **No broken contracts.** The public Java API of a module, the MCP tools, the CLI commands and output, the wire formats
   and the files under `.synesis` are published contracts. Change them only by adding: a new field, method, type or
   version beside the old one. A breaking change needs an ADR and the maintainer's approval first.
4. **Safety stays intact.** Never weaken a check of who may do what to make a test pass. When the state is ambiguous, the
   code refuses.
5. **Green checks.** `check` and the Go tests pass. Say in the pull request which ones you ran and on which system.
6. **Documentation.** When behaviour changes, update the guide or ADR that describes it.

[AGENTS.md](AGENTS.md) states these rules in full. It is written for AI coding agents, but it is the best description
of how this repository is worked on, so it is worth reading for people too.

## Code style

The formatting is in [`.editorconfig`](.editorconfig): 4 spaces, lines up to 220 characters, LF line endings. IntelliJ
IDEA picks it up by itself.

Java code follows these rules:

- **Everything has a Javadoc comment,** private fields and methods included. A class comment says what the class does
  and the rule it enforces. A constant's comment says why it has its value.
- **Comments explain why,** never what the next line plainly does.
- **Members are grouped** with `// region Name` and `// endregion`: constants first, then fields, public methods, then
  private helpers grouped by concern.
- **No magic values.** A number or string with a meaning becomes a named `UPPER_SNAKE_CASE` constant.
- **Small helpers that do one thing,** and orchestration that reads top to bottom: guard clauses and early returns first.
- **`var`** for locals whose type is clear from the right-hand side. Prefer switch expressions and lookup tables over
  long `if` chains.
- **Exact error messages** that name the offending value and what was expected.
- **Least visibility.** Default to package-private; make something public only when another module needs it.

`cli/src/main/java/org/synesis/cli/ui/StaticResourceHandler.java` is a small, complete example.

## Commits and pull requests

Commit messages start with the modules they touch and then say what changed, in plain words:

```text
workspace: refuse a path-shaped project ID before cleanup uses it
```

Open the pull request against `master` and fill in its template. Keep the history readable: squash fix-up commits
before the review, or say that the pull request should be squashed when it is merged.

## License of contributions

Synesis is licensed under the [GNU Affero General Public License, version 3 only](LICENSE). By submitting a
contribution, you agree that it is licensed under the same terms, and you confirm that you have the right to submit it.
Do not submit code you copied from somewhere whose license does not allow that.

## Code of conduct

Everyone taking part in this project follows the [code of conduct](CODE_OF_CONDUCT.md).
