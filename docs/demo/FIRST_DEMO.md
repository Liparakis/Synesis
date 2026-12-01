# First Synesis Link Demonstration

## Zero-configuration onboarding (generated launcher)

On clean profiles the normal LAN flow is:

```powershell
./gradlew.bat :cli:installDist --dependency-verification=strict
& ".\cli\build\install\synesis\bin\synesis.bat" host
& ".\cli\build\install\synesis\bin\synesis.bat" join "synesis://join/<share-link>"
```

The host automatically creates or reuses its local identity, binds its listener
before gathering candidates, signs a ten-minute single-use invitation, and
prints the copyable link.
The joiner verifies the invitation,
creates or reuses its own identity, gathers candidates, authenticates both
identities through the existing Link handshake, exercises control/liveness and
the bounded demo request, then closes gracefully.

Stable terminal failure lines use `FAILURE=...`; common bounded outcomes are
`INVITE_INVALID`, `OWN_INVITATION` (the joining identity created the invitation),
`NO_USABLE_CANDIDATE`, `CONNECTION_FAILED`, `HOST_IDENTITY_MISMATCH`, and
`HOST_TIMEOUT`. A failure before identity
authentication releases the host's short reservation; authenticated admission
is consumed even if later control work fails.

The generated launcher is a development distribution, not a production
installer. Signing, permanent PATH changes, MSI, native image, publishing,
upgrade, rollback, and production support remain outside this diagnostic demo
and are governed by SYN-009D evidence.
The manual `DemoCli` procedure that used to follow was removed on 2026-12-01
with `DemoCli` itself (ADR-0009, amendment).

On Windows, pass the full invitation as one quoted argument. The generated
launcher flow is locally two-process tested. Physical launcher evidence must be
recorded separately in `docs/evidence/PHYSICAL-CLI-ONBOARDING.md`.

This is a source-run validation demo, not a production installer or a general
Synesis cooperation protocol. It proves one authenticated, control-ready,
live QUIC session carrying one bounded `synesis-demo-work/1`
`describe-session` request and correlated result.

## Safe claims after the run

If the flow above completes on two physical computers, it is valid to claim
direct authenticated communication, independent identities, signed descriptor
validation, expected-identity verification, bounded direct candidate selection,
one bounded demo request/result, application heartbeat/liveness, graceful
shutdown, and deterministic cleanup for the tested topology.

It is not valid to claim universal reachability, NAT traversal, router mapping,
STUN, TURN, hosted rendezvous, relays, production discovery, hole punching,
CGNAT support, path migration, reconnection, session resumption, global
IPv6/public IPv4 reachability, operation across all firewalls, or
production-ready agent cooperation. See the
[`NETWORK_VALIDATION_MATRIX.md`](../operations/NETWORK_VALIDATION_MATRIX.md).

## Troubleshooting boundary

If no candidates or pairs appear, record the address class and firewall result;
do not add a new provider. If authentication fails, compare the expected node
ID with the signed descriptor and do not bypass verification. If the process
closes early, classify the exact terminal reason and preserve the automated
candidate/authentication/control tests. Do not increase deadlines to hide a
network limitation.

## Cleanup

Delete only the test profiles after evidence is sanitized. Confirm no identity,
descriptor, key, password, personal path, or full endpoint appears in
repository files, logs, or recordings.
