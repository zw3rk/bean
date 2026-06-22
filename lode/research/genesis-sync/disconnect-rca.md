---
type: Research
title: "RCA — from-genesis disconnect churn (handshake + keep-alive exonerated)"
---

# RCA — from-genesis disconnect churn

- **Status:** **RESOLVED** (2026-06-23). The "suspicious" drop log is benign — proven, not inferred, via
  the mux teardown instrumentation. Two fixes shipped (keep-alive immediate probe; an `,AWAIT` marker),
  **neither was the cause**.
- **Subject:** during the [ledger-relay-harvest](../../../node-app) work the from-genesis sync logged a
  high volume of `mux[out …] ingress loop terminated … bearer read failed after 0/8 bytes:
  SocketException: Socket closed` (and `Connection reset`). The shape looked alarming — "0/8 bytes" reads
  like a handshake failure — and the same line appears on the bean-sentry fleet, prompting the owner's
  question: **is something wrong with our handshake, or are we failing to keep connections alive?**
- **Scope:** `node-app/.../sync/FromGenesisSync.java` (keep-alive), `network-mux/.../{Mux,MuxChannel}.java`
  (instrumentation + `,AWAIT`), `network-protocols/.../handshake/HandshakeClient.java`. Commits
  `b1c2bc17` (keep-alive immediate), `3c2cb657` (`,AWAIT`). The drop instrumentation itself is master's
  `707a9f4c`, built in parallel for the sibling [sentry connection-reset
  RCA](../bean-sentry/connection-reset-rca.md).

## What "bearer read failed after 0/8 bytes" actually is

The mux ingress loop blocks reading the next 8-byte SDU header; when the peer closes the TCP connection it
has read 0 of those 8 bytes → the message. It is the **per-drop log of a remote (or local) close**, emitted
for *every* teardown — productive or not — **not** a handshake error. The bare line told us nothing
actionable, which is exactly why it "seems suspicious."

## Analysis — ruling our side out first

1. **Lifecycle trace.** Grepping one relay's whole lifecycle showed connections with **2–8 channels open**
   and **0 handshake-refusals**; some carried **gigabytes** before closing (`89178 SDUs / 1.0 GB`). So the
   handshake *completes* and peers *serve us*. Not a handshake bug.
2. **Diffusion mode.** `FromGenesisSync.connect()` uses `HandshakeClient.negotiate(channel, magic)`, which
   defaults to **`initiatorOnly=true`** ("we do not serve"). Correct for a pure fetcher — peers do not
   expect reciprocity, so they are not dropping us for failing to serve.
3. **Keep-alive.** `keepAlive()` spawns a per-connection probe loop at 20 s — but it **slept 20 s before
   the first probe**. Within the read/keep-alive timeout window (the mux read timeout is the node-sized
   135 s) this is not fatal, but it left a fresh connection's opening window un-probed. (The sentry's
   `periodicKeepAlive` already probed immediately.)
4. **Protocol refusal?** `NoBlocks = 0`, short-range `= 0` — peers never *protocol*-refuse a fetch; they
   just TCP-close. So the closes are connection-lifecycle events, not block-availability refusals.

This narrowed it to "connections close" with no sign of a handshake/keep-alive defect — but to **prove** it
we needed the mux to name *who* closed and *what* was live at the instant.

## Instrumentation — make the drop self-describe

Master already had exactly this (`707a9f4c`, built in parallel for the sentry RCA): **local-vs-peer
attribution** (`LOCAL` = our reap/close vs `PEER` = a peer RST/EOF) + a **per-channel activity token**
`<proto>.<dir> r<recv>/s<sent>@<age>ms`. We added one signal on top — a trailing **`,AWAIT`** on a channel
that sent more than it received (an unanswered request still outstanding at the drop) — so "the peer cut us
off mid-request" is explicit rather than read off the `r/s` counts (`3c2cb657`). (We had independently built
a near-identical instrumentation; on integration we kept master's — it also has the local-vs-peer attribution
ours lacked — and ported only the `,AWAIT` marker.)

## Findings — proven from the live enriched log

| question | evidence | verdict |
|---|---|---|
| handshake broken? | `hs.i r1/s1` on every connection | **no** — completes |
| keep-alive failing? | `ka.i r8/s8@1233ms` — echoes *received* ~1 s before the close | **no** — it works |
| cut off mid-fetch? | **0** `cs`/`bf` `AWAIT` across 80+ teardowns; `cs.i r40000/s5` (healthy) | **no** |
| then what? | startup is `ps.i …,AWAIT` PeerSharing, mostly `terminated LOCAL`; steady-state fetch connections serve GBs then `terminated PEER` with nothing outstanding | **discovery churn + peer governor rotation** |

A representative **fetch-connection** drop — a healthy 2.5-min connection the peer simply rotated:

```
terminated … (40754 SDUs, 46 MB, 3 channels: hs.i r1/s1@152070ms  cs.i r…/s5@1198ms  ka.i r…/s…@1233ms)
```

Chain-sync active 1.2 s before close, keep-alive echo 1.2 s before, nothing `AWAIT`. And a representative
**discovery** drop — we close it *ourselves* after the one-shot PeerSharing exchange:

```
terminated LOCAL after 417 ms  [hs.i r1/s1@221ms  ps.i r1/s2@1ms,AWAIT]
```

## Fixes

- **Keep-alive probes immediately** (`b1c2bc17`) — extracted `keepAliveLoop(probe, stop, interval)` that
  probes at t=0 then loops, matching the sentry. Closes the opening-window gap; hygiene, not the cause.
  TDD: immediate-probe, interval loop with incrementing cookies, clean termination on stop / probe throw.
- **`,AWAIT` marker** (`3c2cb657`) on `MuxChannel.describe()` (append when `sent > received`). +/- test.

## Conclusion

Nothing is wrong with our handshake or keep-alive. The from-genesis "bearer read failed" volume is (a)
one-shot **PeerSharing discovery** connections we close after the exchange and (b) peers **rotating healthy
fetch connections** via their own governor — the same class of benign churn the sentry investigation found.
There, one variant *was* a real bug (sending PeerSharing to peers that did not negotiate it → the peer RST;
fixed in `9c6f0b17` — see the [sentry RCA](../bean-sentry/connection-reset-rca.md)); the from-genesis path
negotiates PeerSharing and closes locally, so it does not hit that. The instrumentation turned every
inference into evidence — the lesson being that an alarming-looking transport log needs the mux to name
*who closed* and *what was outstanding* before any conclusion. These drops are also unrelated to
from-genesis *sync speed*, which is governed by the peer draw (a slow set of relays), not by connection
churn — see the [genesis-sync README](README.md).
