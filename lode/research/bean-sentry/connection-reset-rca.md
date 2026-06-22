---
type: Research
title: "RCA — sentry outbound connection resets (PeerSharing + accept-then-reset cool-off)"
---

# RCA — sentry outbound connection resets

- **Status:** **RESOLVED** (2026-06-22). Both patterns root-caused (mux instrumentation + live fleet
  evidence) and **fixed**; verified live across the 12-machine `bean-sentry-preview` fly fleet — see
  *Verification* below.
- **Subject:** the sentry's outbound mux connections were dropping with a steady stream of
  `mux[out …] terminated … SocketException: Connection reset` (and `Socket closed`). Two distinct
  shapes in the logs:
  - **Pattern A** — established peers (8 channels) RST us at **~30 s** uptime.
  - **Pattern B** — a handful of peers drop us at **<1 s** (1 channel), and we re-dial them ~10×/machine.
- **Scope:** `sentry-protocol/.../CapturePeerConnection.java`, `network-protocols/.../peerselection/{PeerSelectionLoop,PeerConnection}.java`,
  `network-mux/.../{Mux,MuxChannel}.java`. Commits `707a9f4c` (instrumentation), `9c6f0b17` (Pattern A
  fix), `7d35440e`→`5d421a0e`→`013e798d` (Pattern B fix). Driven by the GLOBAL_DEDUP outbound capture
  on [the PeerSelectionLoop](../../plan/sentry-outbound-on-peerselection.md).

## Instrumentation (so the drop log names *who* + *what*)

The bare `SocketException: Connection reset` told us nothing actionable, so we first made the mux
self-describe at teardown (`707a9f4c`):

- **Local-vs-peer attribution** — `Mux.closedLocally` is set by `close()` and the write-watchdog, so the
  termination line prints `LOCAL` (our reap/deactivate/forget churn) vs `PEER` (a peer RST/EOF).
- **Per-channel activity** — `MuxChannel` counts sent/received SDUs + last-activity; the line appends
  one token per channel: `<proto>.<dir> r<recv>/s<sent>@<age>ms` (e.g. `cs.i r6/s5@15601ms`). This
  names which mini-protocols were live (and which never spoke) at the instant of the reset.
- **Handshake refuse** — `CaptureConnectionManager` logs a throttled `handshake REFUSED by <peer>: <reason>`
  so a refuse is distinguishable from an accept-then-reset.

## Pattern A — we RST ourselves by PeerSharing peers that didn't agree to it

The per-channel summary made it unambiguous. Every Pattern-A reset looked like:

```
terminated PEER after 31666 ms … [hs.i r1/s1@31496ms bf.r r0/s0 cs.i r6/s5@26352ms cs.r r0/s0
                                   bf.i r0/s0 ka.i r2/s2@11150ms ka.r r0/s0 ps.i r0/s1@169ms]
```

Reading it: handshake done (`hs.i r1/s1`); we pulled headers then went quiet (`cs.i r6/s5`); **our
keepalive is healthy** (`ka.i r2/s2`, recent — so the connection is alive and the peer is responsive);
the peer **never initiated anything** toward us (`cs.r/bf.r/ka.r` all `r0/s0`); and the **last thing we
did** was `ps.i r0/s1@169ms` — a **PeerSharing request we sent, got 0 back, and ~169 ms later the peer
RST the whole connection**. This held in 6/6 samples.

**Root cause:** `CapturePeerConnection.sharePeers()` ran the PeerSharing (protocol-10) client on *any*
established connection. The negotiated PeerSharing flag (`accepted.data().peerSharing()`) was consulted
**only** to gate our serve-minimal PeerSharing *server*, **never** before sending a client request. Many
relays have PeerSharing disabled; an unexpected protocol-10 SDU is a protocol violation to them, so they
RST. The ~30 s timing was just the loop's peer-share cadence, not a peer timeout.

**Fix (`9c6f0b17`):**
- `sharePeers()` returns empty without sending a request unless the peer negotiated PeerSharing.
- `PeerConnection.isPeerSharingCapable()` (default `true`; `CapturePeerConnection` overrides) lets
  `PeerSelectionLoop.firstEstablishedConnection()` pick a *capable* asker, so discovery isn't starved.
- Regression: `PeerSelectionLoopTest.neverAsksAPeerThatDidNotNegotiatePeerSharing` (red-first).

## Pattern B — accept-then-reset peers cycled because the cool-off was cleared too early

After the Pattern-A fix, the remaining resets were all `<1 s`, one channel (`hs.i r1/s1@0ms`), no
handshake-refuse, concentrated on a few peers (`168.91.237.254:3001`, `94.230.189.146:5521`) re-dialed
~10×/machine. These peers **accept** the handshake then RST within ~150 ms (before activate opens the
other channels).

**Root cause:** `completeConnect` cleared the address's cool-off on a *successful connect*. An
accept-then-reset peer's connect succeeds **every** cycle, so its strikes were cleared each time and the
exponential backoff never escalated — it cycled forever at the base 30 s. (A first fix that moved the
clear to `completeActivate` was **ineffective**: the loop dispatches activate before the dead connection
is reaped, so `completeActivate` runs and clears anyway — `7d35440e`, superseded.)

**Fix (`5d421a0e`):** decide by **uptime**, not by lifecycle event. Track each connection's establish
time (`establishedNanos`); on a reap, a connection up `>= PRODUCTIVE_UPTIME_NANOS` (10 s) was productive
and restarts its backoff at base, while an accept-then-immediately-reset (`<10 s`) **keeps its strikes**
and escalates exponentially (30 s → … → 30 min cap) until it stops being hammered. The cool-off is no
longer cleared on connect or activate at all. (The escalation is time-based and the re-establish path is
cool-off-gated, so it is verified live rather than by an instant-tick unit test; the existing reap/cool-off
tests cover the mechanism.)

## Verification (equivalent fleet-wide ~75 s windows)

| | before fix | after ~8 min escalation |
|---|---|---|
| Pattern A (`ps.i r0/s1` 30 s resets) | the bulk | **0** |
| `168.91.237.254` (accept-then-reset) | 38 | **13** (−66 %, still escalating) |
| `94.230.189.146` (accept-then-reset) | 18 | **0** (fully backed off) |
| total PEER resets | 56 | **16** (−71 %) |
| capture health | — | `bodies up=45 drop=0(co=0 bp=0 up=0)` |

Pattern A is eliminated. Pattern B tapers exactly as the exponential backoff intends — one peer already
silenced, the persistent one down two-thirds and still escalating toward the 30 min cap.

## Related (same investigation) — body-upload reliability

The drop instrumentation also drove two upload-reliability fixes so a peer reset never costs a captured
body (commit `c46c27de`): R2 body PUTs **retry up to 2×** with exponential backoff (`PUT_RETRIES`), and
uploads run **bounded-parallel** (`UPLOAD_PARALLELISM=6`, virtual-thread fan-out joined per batch). Live
heartbeats now read `drop=0(co=0 bp=0 up=0)`. See `BodyCaptureCoordinator` + `BodyCaptureCoordinatorTest`.
