---
type: Report
title: "Relay must service LeiosNotify(18)/LeiosFetch(19) so a v16 Musashi node syncing from it does not hang"
date: 2026-07-21
---

# Relay must service LeiosNotify(18)/LeiosFetch(19) — implementation-ready spec (task #26)

> **Read-first:** the v16 handshake bump commit `d5f617c50` ("advance N2N max version
> 14 → 16") explicitly names *"the relay-serve stall"* as the next symptom after the
> version bump — this spec fixes that stall. Port map: the public **magic-164 (Musashi)
> endpoint is the light relay's leios fan-out on `:3003`** (CLAUDE.md §Deployment topology).

## Executive summary

- **Verified symptom** (task #24, 2026-07-21): a current Musashi Haskell node (leios-prototype,
  magic 164) that negotiates **N2N v16** with bean's light relay then opens the Leios demo
  mini-protocols **LeiosNotify (mux 18)** and **LeiosFetch (mux 19)** *unconditionally* (not
  version-gated). bean's **light `--relay-mode` relay runs no responder on 18/19**, the peer's
  hot Leios protocols are never serviced, and the peer is demoted (`HotToCooling` /
  `BearerClosed`) instead of syncing.
- **Root of the gap** (cited below): `RelayServer.serve()` only wires the 18/19 responders
  **when a `leiosStore` is set** (`RelayServer.java:720`). Only `--leios-follow`
  (`LeiosFollowMain`) calls `.leiosRelay(store)`; the light relay (`RelayService`) and the
  sentry (`SentryInbound`) do not — so their inbound peers reach an **un-serviced** 18/19.
- **Recommended option: (c)** — serve 18/19 with a **protocol-legal, no-data blocking server**,
  realized by reusing the existing responders backed by an **empty `LeiosRelayStore`**. This is
  the (a) mechanism *minus real EB following* (the light relay does not follow the EB layer, so
  its store is legitimately empty and correctness rests on the (c) legality finding). It is the
  smallest change, reuses proven components, and keeps the relay **crypto-free**.
- **Option (c) is protocol-legal — PROVEN from upstream.** In `LeiosDemoOnlyTestNotify.hs`
  the server holds `ServerAgency` in `StBusy` and its `leiosNotifyServerPeer` **blocks in the
  handler** until it has a notification; `timeLimitsLeiosNotify` returns **`waitForever`** for
  both `StIdle` and `StBusy`. So a relay that has nothing to offer and simply **holds
  `RequestNext` open indefinitely is the designed steady state** — the client waits forever with
  no timeout and no bearer teardown. There is **no explicit "await/no-data" message**; "hold
  agency, reply when ready" *is* the await, and it is exactly what bean's blocking
  `DemoLeiosNotifyServer` already does.
- **One required extra fix (a latent bug this change would otherwise amplify):** with an empty
  store the notify server blocks in `Source.next()` (a `queue.take()` **off** the mux channel),
  which `mux.close()` does **not** unblock — so `RelayServer.serve()`'s `leiosNotify.join()`
  would hang on peer disconnect and **leak the connection slot**. The spec adds an
  **interrupt-on-teardown** to `RelayServer.serve()`; this also fixes the same latent leak on
  the existing `--leios-follow` relay.
- **No risk to bean's own Leios participation.** The empty-store change touches only the light
  relay / sentry construction sites; `--leios-follow`'s populated store and real EB serving are
  untouched. The teardown fix only runs on connection collapse, never during live serving.

## Investigation (verified, with anchors)

### 1. bean's serving gap

- `RelayServer` wires the Leios responders **only when a store is present**:
  `RelayServer.java:720` `LeiosRelayStore relayStore = this.leiosStore;` then
  `relayStore == null ? null : new DemoLeiosFetchServer(... DemoLeiosFetch.MINI_PROTOCOL_ID ...)`
  (`:721-725`) and `... new DemoLeiosNotifyServer(... DemoLeiosNotify.MINI_PROTOCOL_ID ...)`
  (`:726-731`), started as responders at `:732-739`. The store is set only via the fluent
  `leiosRelay(store)` (`RelayServer.java:224-227`, field `leiosStore` at `:150`).
- **Callers of `.leiosRelay(...)`:** `LeiosFollowMain.java:186-188` (`--leios-follow`, populated
  store) and `FullNodeMain.java:2463` (conditional on the leios follow). **Callers that build a
  `RelayServer` but do NOT set a store:** `RelayService.java:374-399` (the light relay — the
  public magic-164 fan-out), `SentryInbound.java:119`, `ForgeServeMain.java:187`.
- The light relay is intentionally **crypto-free / no EB follow** (`RelayMain.java:35`;
  `lode/research/networking/light-relay-design.md:31`). Its reader is a `WindowedChainReader`
  over ranking blocks only (`RelayService.java:227,341,374-399`). It therefore has **no EBs to
  serve** — the store, if present, is legitimately empty.

### 2. bean's mux admits 18/19 and does NOT itself stall (the hang is peer-side)

- `Mux.N2N_PROTOCOLS = Set.of(0, 2, 3, 4, 8, 10, 16, 17, 18, 19)` (`Mux.java:69`; 18/19 added in
  `70d65dca9`). So the demuxer **admits** an inbound 18/19 SDU rather than raising the MUX-A2
  "not valid on this bearer" framing violation (`Mux.java:453-461`).
- The demuxer creates the target channel **lazily** and buffers into it
  (`channelFor` → `channels.computeIfAbsent`, `Mux.java:409-420`; `deliver` **appends to a
  bounded reassembly buffer and signals**, it does **not** block — `MuxChannel.deliver`
  `:307-317`). A handful of un-drained `RequestNext` SDUs (each ~2 bytes; the pipelined client
  is depth-bounded) cannot overflow the per-protocol cap, so **bean does not tear the bearer
  down and keeps demuxing ChainSync/BlockFetch normally**.
- **Conclusion:** the demotion is on the **peer** side, not bean's mux. The exact
  ouroboros-network trigger (a mux/diffusion startup or promotion expectation that the
  negotiated *hot* Leios protocols are actually serviced) is **not fully determinable from
  bean's static sources** — see *Residual uncertainty* — but the fix (actually running the
  responders so bean participates in the 18/19 state machines) is the upstream-faithful behavior
  regardless.

### 3. Upstream protocol semantics — the option (c) legality proof

Source: `IntersectMBO/ouroboros-consensus`, leios-prototype demo, commit
`48a0e11eff86a58fa7e1f06150549d85ded12bdb`
(`ouroboros-consensus/src/ouroboros-consensus/LeiosDemoOnlyTestNotify.hs`,
`.../LeiosDemoOnlyTestFetch.hs`).

**LeiosNotify (num 18).** States `StIdle | StBusy | StDone`. Agency:
`StateAgency StIdle = ClientAgency`, `StateAgency StBusy = ServerAgency`,
`StateAgency StDone = NobodyAgency`. Messages: `MsgLeiosNotificationRequestNext :: StIdle →
StBusy` (client); `MsgLeiosBlockAnnouncement | MsgLeiosBlockOffer | MsgLeiosBlockTxsOffer ::
StBusy → StIdle` (server); `MsgDone :: StIdle → StDone` (client). **`timeLimitsLeiosNotify`
returns `waitForever` for both `SingIdle` and `SingBusy`.** The server peer:

```haskell
leiosNotifyServerPeer handler = go where
  go = Await ReflClientAgency $ \case
    MsgDone -> Done ReflNobodyAgency ()
    MsgLeiosNotificationRequestNext -> Effect $ do
      msg <- handler            -- BLOCKS until a notification exists
      pure $ Yield ReflServerAgency msg go
```

So the server **awaits `RequestNext`, then blocks in `handler`**, replying only when it has
something — and the client is under **no time limit** while waiting (`waitForever`). A relay
with nothing to offer that **never replies** is therefore the *designed* steady state, not an
error. This is byte-for-byte bean's `DemoLeiosNotifyServer.serve()` (`:56-82`): receive
`RequestNext` (`:60`) → `source.next()` **blocks** (`Source.next`, `:41`) → send. With an empty
store, `source.next()` blocks in `queue.take()` and bean sends nothing — a legal hold.

**LeiosFetch (num 19).** States `StIdle | StBusy StBlock | StBusy StBlockTxs | StDone`. Agency:
`StIdle = ClientAgency`, `StBusy _ = ServerAgency`. **`timeLimitsLeiosFetch SingIdle =
waitForever`** (`SingBlock`/`SingBlockTxs = longWait`). The client only issues
`MsgLeiosBlockRequest`/`MsgLeiosBlockTxsRequest` **after an offer** arrives on Notify. With an
empty store there are **no offers**, so the peer **never requests**, and bean's
`DemoLeiosFetchServer.serve()` (`:61-99`) simply blocks in `channel.receiveItem()` in `StIdle`
— quiescent, legal, no hang. (If an aggressive peer sent an unsolicited request, the #126 guard
at `DemoLeiosFetchServer.java:74-82` logs a WARN and stays alive; a `BlockTxsRequest` returns an
empty tx list — both legal replies.)

**Finding for option (c): LEGAL.** There is no "no-data reply" *message*; the mechanism is a
**blocking, no-reply server holding server agency**, which both protocols' `waitForever` time
limits explicitly sanction. An empty-store relay is byte-indistinguishable on the wire from a
real relay that currently has no new EBs.

### 4. The teardown/slot-leak that the empty store would amplify (must fix)

`RelayServer.serve()` joins responders in sequence and ends with `leiosNotify.join()`
(`:740-754`). The notify server, after receiving `RequestNext`, blocks in `Source.next()` =
`LeiosRelayStore.Subscription.next()` = `queue.take()` (`LeiosRelayStore.java:213-215`) — **off
the mux channel**. `mux.close()` closes channels (unblocking `receiveItem` via `closeChannel`,
`MuxChannel.java:319-328`) but does **not** touch that queue. So on peer disconnect the notify
thread stays parked in `queue.take()`, `leiosNotify.join()` **hangs forever**, `serve()` never
reaches its `finally`, and the **connection slot + per-IP slot leak** (`RelayServer.java:783-800`).
With an empty store *every* peer takes this path (block immediately, then disconnect), so
without the fix the relay would exhaust `MAX_CONNECTIONS` under normal churn. This latent leak
already exists on the `--leios-follow` relay (populated store, but the same block-then-disconnect
race after the queue drains); the fix repairs both.

## Options considered

- **(a) Give the light relay a store that serves *real* 18/19.** Rejected as stated: the light
  relay does not follow the EB layer, so a store is empty by construction. Making it serve *real*
  EBs means adding the whole `LeiosEbFollower` + dedicated fetch-connection machinery and its
  memory to a crypto-free 256 MB microVM — large scope, and unnecessary because the peer does not
  need bean's EBs to proceed. (Its *degenerate* form — an empty store — is exactly the
  recommended option (c) implementation.)
- **(b) Route magic-164 dial-in to the `--leios-follow` endpoint (ops/topology only).** Rejected:
  it leaves the code defect in place, and the **public magic-164 endpoint *is* the light relay**
  (fly `bean-relays`, `:3003`). Pointing external Musashi peers at a single `LeiosFollowMain`
  defeats the fan-out relay's purpose (one opaque anycast, N peers, DoS caps, memory governor) and
  violates the "producer talks to ONE opaque relay, never learns the fleet" topology
  (CLAUDE.md §Deployment topology). Fragile and non-general.
- **(c) Serve 18/19 with a protocol-legal no-data blocking server.** **Recommended.** Proven legal
  (§3). Minimal, reuses `LeiosRelayStore` + `DemoLeiosNotifyServer`/`DemoLeiosFetchServer` (rule:
  reuse proven components), preserves crypto-free isolation (`LeiosRelayStore` is pure Java —
  `java.util.concurrent` + demo types only), and makes bean a well-behaved Leios relay peer that
  holds `RequestNext` exactly as a real relay with no new EBs does.

## Recommended implementation

Realize option (c) by **reusing the existing responders backed by an empty `LeiosRelayStore`**,
plus the required teardown fix.

### Change 1 (primary) — light relay serves an empty Leios layer

**File:** `node-app/src/main/java/com/zw3rk/bean/node/relay/RelayService.java`
(construction at `:374-399`).

- Chain `.leiosRelay(new LeiosRelayStore())` onto the `RelayServer` built for the fan-out
  listener. `leiosRelay(...)` returns `this` (`RelayServer.java:224-227`), and
  `RelayLeiosTcpTest` already proves the chaining works, so this is a one-expression change:
  `this.relay = new RelayServer(..., config.expectProxyHeader()).leiosRelay(new LeiosRelayStore());`
- Add the import `com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore` (network-protocols
  → node-app is a downward dependency; the store is pure Java, so the relay stays crypto-free).
- **Scope:** `RelayService` is instantiated **once per network** (single-network path and each
  `--net` spec via `MultiNetworkRelay`). Applying the empty store **unconditionally to every net**
  is simplest and harmless: on a non-Leios net (preview/preprod) no peer opens 18/19, so the
  notify responder just blocks in `receiveItem()` on an idle channel and exits cleanly on mux
  close (it is parked *on the channel*, so no interrupt is even needed there). It is also
  future-proof. *(Alternative, if a reviewer wants minimal blast radius: gate on
  `config.networkMagic() == 164`. Not recommended — it special-cases a moving testnet magic for
  no benefit.)*

### Change 2 (required) — interrupt the notify responder on connection teardown

**File:** `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/relay/RelayServer.java`
(`serve()`, join block `:740-754`).

- The notify server can be parked in `Source.next()` **off** the mux channel, so mux close does
  not release it. When the connection collapses (the essential responders' joins have returned,
  i.e. the mux is already closed), **interrupt the notify thread before joining it**:
  ```
  if (leiosFetch  != null) { leiosFetch.join(); }        // parked on the channel — mux close releases it
  if (leiosNotify != null) { leiosNotify.interrupt();    // parked in queue.take() — must be interrupted
                             leiosNotify.join(); }
  ```
- `DemoLeiosNotifyServer.serve()` already catches `InterruptedException` (`:70-71`) and, in its
  `finally`, closes the `Subscription` (`:72-81`) — removing the peer's queue from the broadcast
  set (`LeiosRelayStore.java:218-220`). So the interrupt yields a **clean** exit: `queue.take()`
  throws `InterruptedException` → loop exits → subscription closed → thread ends → join returns →
  `serve()`'s `finally` releases the slots. No new state, no lock, local to teardown.
- `leiosFetch` is parked in `channel.receiveItem()`, which mux close already unblocks
  (`MuxChannel.closeChannel` signals `more` with `closed=true`), so it needs no interrupt (adding
  one is harmless but unnecessary). This same code path covers `RelayServer.close()` (which closes
  the mux → essential responders return → the interrupt runs), so shutdown no longer leaks either.

### Change 3 (secondary, recommended) — same one-liner on the other un-stored surfaces

For completeness and to keep every inbound surface alive for v16 Musashi peers, apply the same
`.leiosRelay(new LeiosRelayStore())` to:

- `SentryInbound.java:119` — the sentry must **capture ALL inbound traffic and stay alive**
  (owner directive: capture-and-flag, never reject); a v16 leios peer that opens 18/19 must not
  stall its capture session.
- `ForgeServeMain.java:187` — same gap if it ever faces a v16 leios peer.

These are **independent** of Change 1; land them together or in a follow-up, but the primary
task-#26 fix is Changes 1 + 2 on the light relay.

### Message-by-message server behavior (empty store)

- **LeiosNotify (18):** peer `→ RequestNext`. Server receives it (`DemoLeiosNotifyServer:60`),
  calls `source.next()` which blocks in `queue.take()` (empty, never broadcast to) — **holds
  `StBusy` indefinitely, sends nothing**. Legal (`waitForever`). Repeat/`Done` handled as today
  (`:61-63`). On teardown the thread is interrupted → exits → closes its subscription.
- **LeiosFetch (19):** peer opens the channel and, because it received **no offer**, sends
  **nothing** → server blocks in `receiveItem()` in `StIdle` (`DemoLeiosFetchServer:63-64`).
  Unsolicited `BlockRequest` → miss guard logs + stays alive (`:74-82`); unsolicited
  `BlockTxsRequest` → empty `BlockTxs` reply (`:84-88`). `Done` → return (`:89-91`).
- **Handshake unchanged:** `HandshakeServer` accepts v16 (`HandshakeClient.MAX_VERSION = 16`);
  Peras is negotiated **off** (bean encodes `perasSupport=false`, per `d5f617c50`), so no Peras
  protocol runs — only 18/19 need servicing.

### Wire / grammar invariants to preserve

- Do **not** change any codec. The empty store **never emits** a notification, so there is
  **zero** risk of encoding a message the v16 peer cannot decode (this also side-steps the
  pre-respin vs respin *votes* shape difference tracked in
  `lode/research/leios/respin-wire-2026-07.md` — bean sends no votes from an empty store).
- Mux ids stay `DemoLeiosNotify.MINI_PROTOCOL_ID = 18` and `DemoLeiosFetch.MINI_PROTOCOL_ID = 19`
  (note the cosmetic mismatch with `MiniProtocolId.LEIOS_FETCH(18)`/`LEIOS_VOTES(19)` — the demo
  constants are authoritative for what `RelayServer` wires; do not "fix" the enum as part of this
  change).
- bean remains **responder-only** on 18/19 (M=1); it never initiates them.

## TDD plan

Mirror the existing `RelayLeiosTcpTest` (node-app, real TCP accept→mux→handshake→responders) and
`DemoLeiosRelayLoopbackTest` (network-protocols, in-process), but with an **empty** store.

**Red first, then green.** Write these before Changes 1–2.

1. **Positive — v16 peer completes handshake AND 18/19 stay alive, ChainSync proceeds**
   (`RelayServer` or `RelayService` level, real socket):
   - Build the relay with an empty `LeiosRelayStore` (Change 1). Dial it; negotiate the handshake
     (assert `Accepted`, v16 with a v16-style proposal).
   - On ChainSync (mux 2): drive an intersect/next exchange against the served window and assert a
     real reply — i.e. **ChainSync makes progress concurrently** with an open 18/19.
   - On LeiosNotify (18): send `RequestNext`; assert the client **receives no reply within a
     bounded wait** (e.g. `receiveItem(timeoutNanos)` times out) **and the mux/bearer stays open**
     — i.e. a live-but-blocked hold, not a `Done`/teardown. Then confirm ChainSync still replies
     afterward (the hot Leios hold did not starve block sync).
2. **Negative — no hang / no leak on disconnect**:
   - After (1), send `RequestNext` on 18 (parking the notify server in `Source.next()`), then close
     the client socket. Assert (with `@Timeout`) that `RelayServer.activeConnections()` **returns to
     0** (the slot is released — proves Change 2 interrupts the parked notify thread; **red** before
     Change 2: `serve()` hangs at `leiosNotify.join()` and the slot never frees).
   - Unsolicited-fetch robustness: send a `BlockRequest` on 19 with no prior offer; assert the
     server logs+skips and **stays alive** (serves a subsequent request), per the #126 guard.
3. **Regression** (`network-protocols/.../leios/regression/Regression_<issue>_relay_serves_empty_leios_layer.java`,
   and/or `node-app/.../relay/`): the disconnect-mid-await slot-leak — a peer that sends
   `RequestNext` on an **empty**-store relay then disconnects must free its slot. Link the issue;
   the failing-test commit precedes the fix commit.

**Live residue (non-synthesizable):** a real v16 Musashi node dialing the deployed leios relay
(`:3003`) must complete handshake, keep 18/19 alive, and make ChainSync/BlockFetch progress with
no `HotToCooling`/`BearerClosed`. This is the one gate the synthetic tests cannot fully stand in
for (see below).

## Risk to bean's own Leios participation

- **None to real EB serving.** Change 1 adds an *empty* store only at the light-relay / sentry
  construction sites; `--leios-follow` (`LeiosFollowMain.java:186-188`) and `FullNodeMain`'s
  conditional `leiosRelay(demoLeiosStore)` keep their **populated** stores and real EB serving
  unchanged.
- **Change 2 is a strict improvement** for `--leios-follow`: it removes the same latent
  disconnect-mid-await slot leak there. It runs only on connection collapse, never during live
  serving, so it cannot interrupt an in-flight offer/fetch.

## Residual uncertainty (be honest; verify live)

Static analysis proves: bean's mux admits+buffers 18/19 without stalling (§2), and the protocol
sanctions a blocking no-reply server (§3). It does **not** pin the exact ouroboros-network
peer-side trigger that demotes the connection today, and on the wire a *blocking* responder is
indistinguishable from *no* responder on the notify channel. The strong prior — `waitForever` is
a **deliberate** design choice signalling "a relay may have nothing to offer indefinitely" — says
an idle-but-serviced 18/19 must not demote the peer, so running the responders is the correct
and sufficient fix. **If** the live Musashi gate shows an empty-offer relay still stalls (i.e.
the peer needs to actually *receive* offers to be promoted), the scoped fallback is to
**populate** the leios relay's store by following the upstream EB layer (a bounded form of option
(a), a store-population change — not a protocol change), leaving Changes 1–2 in place. Do not
adopt the fallback pre-emptively; treat the live run as the deciding test.

## References

- Source anchors (this repo, master): `RelayServer.java:150,224-227,714-754`;
  `RelayService.java:227,341,374-399`; `LeiosFollowMain.java:186-188`; `FullNodeMain.java:852,2463`;
  `SentryInbound.java:119`; `ForgeServeMain.java:187`; `DemoLeiosNotifyServer.java:56-82`;
  `DemoLeiosFetchServer.java:61-99`; `LeiosRelayStore.java:186-220`;
  `DemoLeiosNotify.java:29-50,146-176`; `DemoLeiosFetch.java:53`;
  `Mux.java:69,409-420,453-461`; `MuxChannel.java:307-328,337-358`;
  `HandshakeClient.java:37`. Tests to mirror: `RelayLeiosTcpTest.java`,
  `DemoLeiosRelayLoopbackTest.java`.
- Upstream: `IntersectMBO/ouroboros-consensus` @ `48a0e11eff86a58fa7e1f06150549d85ded12bdb` —
  `LeiosDemoOnlyTestNotify.hs` (num 18; `StBusy = ServerAgency`; `timeLimitsLeiosNotify =
  waitForever`; blocking `leiosNotifyServerPeer`), `LeiosDemoOnlyTestFetch.hs` (num 19;
  `timeLimitsLeiosFetch SingIdle = waitForever`).
- Commits: `d5f617c50` (v16 bump — names "the relay-serve stall"); `70d65dca9` (18/19 into
  `N2N_PROTOCOLS`).
- Prior art: `lode/research/leios/testnet-wire.md`, `lode/research/leios/respin-wire-2026-07.md`,
  `lode/research/networking/light-relay-design.md`, `lode/plan/leios-full-node-roadmap.md`.
