---
type: Report
title: "Relay backlog closure — RELAY-1…16 triaged, fixed, or deferred-with-rationale"
date: 2026-07-16
---

The full relay defect backlog from the 2026-07-13 deep review (RELAY-1…16) was swept to closure.
Five parallel read-only agents re-triaged every item against **current** master (`6bd51083a`, post-#101),
because the report predates the #101 unified-relay work and the RV0/RELAY-N follow-up commits — most
items turned out already-fixed. The residue was implemented (TDD) or consciously deferred with a
rationale. Landed on `relay-backlog` (off `6bd51083a`); all module test suites + the policy gates green.

## Disposition

| Item | State | Evidence / commit |
|---|---|---|
| RELAY-1 egress empty-window re-anchor | **already-fixed** (#138/#101) | `installReanchorTip`/`reanchorTo`; `Regression_relay1_egress_installs_tip_after_reanchor` (verified green) |
| RELAY-2 unguarded recovery follow | **already-fixed** (`479d946ee`) | `guardedBoundedReanchor`; `Regression_relay2_guarded_bounded_reanchor` (green) |
| RELAY-3 non-linking fetch-drop | **already-fixed** (#101) | `MAX_CONSECUTIVE_NON_LANDING`; `Regression_relay3_nonlanding_appends_reconnect` (green) |
| RELAY-4 stale cert crash-loop | **already-fixed** (`72db0e6fe`) | `RelayEgressAuth` fail-open + `RelayClientWiring`; `Regression_relay4_stale_cert_no_crash` (green) |
| RELAY-5 cross-group dial | **already-fixed + moot** (#101) | `SwarmPeers.internalDnsName` group-scoped; single `relays` group; `Regression_relay5_*` (green) |
| RELAY-6 SW-1L leios deadline | **already-fixed** | `RelayFollowDeadlines` (leios 900 s); `Regression_relay6_leios_follow_deadline_scales` (green) |
| RELAY-7 admission lockout | **already-fixed** (#101 newest-wins) | `RelayUpstreamListener` preemption; `Regression_relay7_authenticated_redial_preempts_frozen_holder` (green) |
| RELAY-13 dead-peer leak | **already-fixed** (`6f3224e41`) | `RelayBootstrapDialer` eviction; `Regression_relay13_dead_dialled_peer_evicted` (green) |
| RELAY-15 multi-network isolation | **verified clean** (no defect) | per-service window/bodies/tx/registry; report note |
| **RELAY-12** window body I/O under the monitor | **FIXED** | `bb94527ab` — `BodyStore.locate`/`PendingRead` reads the disk pread OUTSIDE the monitor; eviction-mid-read → empty miss; `Regression_relay12_window_body_read_outside_monitor` (RED-proofed) |
| **RELAY-11** raw NUL bytes in `*.java` | **FIXED + gated** | TipWavefront was fixed (`3d6db51bc`); the new `nul-bytes-check` guard surfaced **4 more** pre-existing NUL files — all escaped to `\0` (byte-identical; NUL-behaviour tests green) and the gate is now a `verify-rules` prerequisite. `73786ff31` + `af6665f2c` |
| **RELAY-9** leios `:3003` proxy_proto | **already-fixed + lint added** | `cb28bbcf5` set proxy_proto on 3003; new `relay-proxy-proto-check` lint pins handler ⇄ `*_PROXY_PROTO` lock-step so a future edit can't desync. `3ca191913` |
| **RELAY-14** departed-peer pool residue | **FIXED** | `forget` dead-code was already wired; added `SwarmConnectionPool.forget` + `SwarmBodyFetcher.forgetHost` + `RelaySwarm.onPeerDepart`, activated in `RelayService`. `21a198b9d` + `2cfe65e81` |
| **RELAY-10** reuse/dedup | **cheap win done; rest deferred** | IPv6 /64 cap key deduped into `RelayServer` (`a3964ee39`); §4 marked obsolete + defers documented (`3e64c8bb4`) |
| **RELAY-8** auth channel binding | **deferred-with-rationale** | note sharpened in `RelayAuth` javadoc — no minimal fix (a 4-tuple tweak is a spoofable placebo); real fix is a breaking wire change needing a coordinated producer+relay deploy. `fa89589e3` |
| **RELAY-16** shared-window ORIGIN invariant | **deferred-with-rationale** | already policy-gated at the sole caller (`N2nFollowEngine`, `sharedWindow`); a self-enforcing WCR capability needs threading an authority through the static engine + live egress wiring — disproportionate for pure hardening with no live bug |

## Deferred, with rationale (conscious, not dangling)

- **RELAY-3 residual (carry-watchdog landed-count).** The primary RELAY-3 fix
  (`N2nFollowEngine.MAX_CONSECUTIVE_NON_LANDING`) is in and sufficient — a non-landing follow session
  RETURNS. The triage residual asked the #155 carry watchdog in `RelayUpstreamListener` to also track
  the session's own LANDED count instead of sampling the SHARED window tip. **Deferred:** a
  landed-count signal is either redundant or a live-carry-path regression. The attempted-appends
  zombie is already ended by the follow bail; a starved session with no other writer already trips the
  tip-frozen watchdog. The only residual gap — a starved session while ANOTHER writer advances the
  shared `window` (the SW-2 block-push on its own thread, or a swarm sibling — both write the same
  window) — cannot be closed by a pull-follow landed-count without **falsely reaping** a session that
  carries entirely via push (it legitimately lands 0 on the pull follow); reaping only the genuinely
  idle case needs per-session write attribution the shared `WindowedChainReader` does not expose (a
  non-trivial change to the live accept path). In that gap the relay is **still carrying** (the other
  writer advances the served window) and RELAY-7 newest-wins lets the next producer re-dial preempt
  the stale permit-holder. Rationale documented at the watchdog in `RelayUpstreamListener`.
- **RELAY-8 (channel binding).** The signed challenge is `DOMAIN‖magic‖nonce` — anti-replay but not
  anti-relay. There is **no minimal fix**: folding the TCP 4-tuple in is spoofable (attacker controls
  those bytes, anycast rewrites them) — a placebo. The only real closures (TLS/Noise exporter binding,
  a session MAC, or a WireGuard overlay) are a **breaking wire change** requiring a coordinated
  producer+relay lockstep deploy behind a cert/version bump. Low live risk (needs an on-path position;
  peers still validate every header/block). Documented in `RelayAuth`; out of a backlog sweep's scope.
- **RELAY-16 (ORIGIN-wipe capability).** Pure P2 hardening, **no live bug**: RELAY-1 removed the
  hot-path wipe, and the ORIGIN wipe is already gated at its sole caller by `FollowPolicy.sharedWindow()`
  ("sole rollback authority"), with explicit comments at every swarm site (`return 0; // never wipe a
  co-written window`). Making `WindowedChainReader.rollbackTo(ORIGIN)` self-enforcing (a `RollbackAuthority`
  capability) requires threading a token through `FollowPolicy` + the static `N2nFollowEngine.run` + the
  live relay-egress wiring — disproportionate risk for hardening a convention with no violating caller.
  A self-enforcing WCR ORIGIN-wipe token is noted for a future dedicated change.
- **RELAY-10 large refactors.** Cheap win (IPv6 /64 cap key) done. Deferred: #1 `NodeFollower`→
  `N2nFollowEngine` (consensus-critical, owner-gated Phase 4, needs a `ChainDbFollowSink` adapter +
  replay/soak gate); #2 `SentryFollower` retirement (sentry-scoped, gated on proving `PeerSelectionOutbound`);
  #3 `VersionGate` extraction (the 4 await-change sites span storage + ledger-conway + node-app whose
  only common module is `cbor` — needs a new commons home); the FromGenesisSync keepalive swap (the
  hand-rolled prober probes immediately at t=0, an RCA fix pinned by a test that `KeepAliveRunner`'s
  sleep-first would regress). All recorded in `lode/plan/relay-follow-dedup.md`.

## Verification

- Full suites green: `:node-app:test`, `:network-protocols:test`, `:storage:test`, `:storage:propertyTest`,
  `:bean-index:test` — BUILD SUCCESSFUL.
- Policy gates green: `shellcheck-check` (exit 0 on the 4 new scripts), `nul-bytes-check` (0 NUL in 2440
  tracked `*.java`), `relay-proxy-proto-check` (3 fan-out + 3 dial-in consistent), `license-check`,
  `dep-direction-check` (all edges downward after the RELAY-10 `RelayServer` promotion).
- Two new CI gates added to `verify-rules`: `nul-bytes-check` (RELAY-11), `relay-proxy-proto-check` (RELAY-9).
