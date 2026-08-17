# Adversarial code review — `e39230ff2..85340483d` — 2026-08-17

Status: review complete; remediation not authorized or started. No production code was modified.

Readiness boundary: `READY_ZW3RK_NODE_ONLY`. Legal readiness remains
`READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY`.

## Executive result

Two independent adversarial reviews were run over the same range, then every load-bearing claim was
re-verified against source by the coordinating session. The range splits cleanly in two.

The **Leios / BLS / CBOR half** (`45d8d7370`, `a231749a3`, `91e1a7076`, `413557e22`) is sound work.
The proof-of-possession is genuinely verified and total against hostile input, the seat-order port
reproduces upstream's stable descending-σ ordering using exact `BigInteger` cross-multiplication with
no division, and the `leios_key` CBOR sits at the correct position with correct optional-when-absent
arity. Its two real defects are latent behind a gate that is currently off.

The **operational half** (`640c857a9`, `ef9222e2a`, `62eb7576e`, `1319f3eb2`, `06c48b62a`,
`40b884455`) is not ready. It contains a confirmed connection-killer: a tx-submission responder now
tears down the entire multiplexed bearer — ChainSync and BlockFetch included — of a peer that has
been quiet for ten minutes while some other peer was fed, and it arms that deadline from the instant
the socket opens, before the peer has sent a single byte. On the producer's **outbound** links that
bearer is the block-egress path.

Result: **12 High, 11 Medium, 5 Low.** No Critical survived independent challenge as a
consensus-correctness or ledger-correctness defect; the High findings are availability and diffusion
defects, which on a σ ≈ 0.0000855 producer with roughly one elected slot per 5-day epoch is the same
thing as losing the block.

Two claims raised by the reviews were **refuted during cross-validation** and are recorded in
§Corrections rather than as findings.

## Deployment exposure

This is the most urgent fact in the report and neither review led with it.

- `node-1` (ZW3RK mainnet BP) runs `413557e22`. It is **not** exposed to any High finding here.
  The Leios half it does carry is gated off.
- **darwin-2's Leios producer runs bundle `9816c8b1a`**, which contains **all six** operational
  commits. Verified by ancestry:

```
git merge-base --is-ancestor <c> 9816c8b1a   →  true for all of
  640c857a9  ef9222e2a  62eb7576e  1319f3eb2  06c48b62a  40b884455
```

- That deploy is **untagged**. The newest `deploy/darwin2-leios/*` tag is `20260802T010416Z`
  → `b10d18f08`, against the repo's own deploy-tag discipline.

So BEAN-ADR-20260817-01 through -04, -07 through -09, -11 and -12 are live on darwin-2 now.

## Scope

```
e39230ff2..85340483d   51 files, 9594 insertions(+), 154 deletions(-)
                       38 Java files, 7169 insertions(+), 151 deletions(-)
```

`e39230ff2` is the baseline of the 2026-08-11 fresh-adversarial remediation (all seven tracks green,
merged, deployed). Everything after it is unreviewed until now.

Subsystems: Leios w32 seat committee and BLS operator keys (`consensus/leios`, `crypto-ffi-sodium`,
`node-app/leios`); on-chain `leios_key` in pool registration certs (`ledger-conway`); TxSubmission2
ingest deadlines (`network-protocols/txsubmission2`); genesis injection wiring
(`node-app/genesis`, `StorageWiring`, `node-diagnostics`); the #23 and #197 watchdogs
(`MultiPeerFollower`, `LivenessWatchdog`); the tx-ingest gauge (`perf/MetricsServer`); and the
darwin-2 Leios launcher (`ops/darwin-2`).

## Method and independent challenge

Two adversarial reviewers were run concurrently over an identical scope with deliberately different
stances — one applying systems-software standards (abstraction fitness, concurrency interleavings,
resource lifecycle, honest degradation), one assuming author ill intent (comments and commit
messages treated as marketing until verified; every new test checked against `git show
e39230ff2:<path>` to prove it would fail pre-fix).

Neither reviewer's output is reproduced here as-is. Every finding below was re-derived by the
coordinating session by reading the file — not the diff hunk — and, where the claim was behavioural,
by executing it. Findings that survived only one reviewer are marked. Findings that neither reviewer
produced are marked **[coordinator]**.

Verification is labelled per finding:

- **CONFIRMED** — traced in source by the coordinator in this session, or reproduced by execution.
- **CONFIRMED (agent-executed)** — an agent ran a probe; the coordinator verified the code shape that
  produces the result but did not re-run the probe.
- **PLAUSIBLE** — mechanism confirmed in source; rate, reachability, or upstream conformance not
  settled. What would settle it is stated.

## Findings summary

| ID | Severity | Area | Verification |
|---|---|---|---|
| 01 | High | tx-ingest verdict collapses the whole bearer | CONFIRMED |
| 02 | High | idle deadline armed before the peer ever speaks | CONFIRMED |
| 03 | High | hard backstop cascades across every bearer in ~one poll slice | CONFIRMED |
| 04 | High | empty `ReplyTxIds` defeats the anti-wedge design permanently | CONFIRMED |
| 05 | High | raw-base cache key cannot invalidate on a reader change | CONFIRMED |
| 06 | High | genesis parse failure swallowed into a null tracker on warm boot | CONFIRMED |
| 07 | High | #23 gate consumes the unfiltered peer-ahead signal | CONFIRMED |
| 08 | High | #23 detection regresses 75 s → 240 s for its founding incident | CONFIRMED |
| 09 | High | tx-ingest gauge disappears exactly when ingest dies | CONFIRMED |
| 10 | High | Leios w32 join failure reverts to the legacy committee | CONFIRMED |
| 11 | High | no single-instance guard in the Leios supervisor | CONFIRMED |
| 12 | High | every node exit is logged as `(0)` | CONFIRMED (reproduced) |
| 13 | Medium | encode boundary checks the PoP's length, never its validity | CONFIRMED |
| 14 | Medium | re-encoding a decoded registration is not byte-identical | CONFIRMED (agent-executed) |
| 15 | Medium | `pollNanos <= 0` restores the unbounded receive | CONFIRMED |
| 16 | Medium | capture transport inherits the disconnect policy and a colliding label | CONFIRMED |
| 17 | Medium | #197 density predicate cannot change the outcome on any bean network | CONFIRMED |
| 18 | Medium | `followEpochSchedule` keys off boot mode, not Byron prefix | CONFIRMED / reachability PLAUSIBLE |
| 19 | Medium | `margin` and duplicate owners unvalidated at the encode boundary | CONFIRMED |
| 20 | Medium | wall-clock arithmetic on the watchdog path | CONFIRMED |
| 21 | Medium | `pkill` + fixed `sleep 3`, then `rm -rf` under a live JVM | CONFIRMED |
| 22 | Medium | per-connection metric labels carry the ephemeral port | CONFIRMED |
| 23 | Medium | `LeiosOperatorBlsKey`'s stated contract inverted by its caller | CONFIRMED |
| 24 | Low | `make test-report` fails open | CONFIRMED |
| 25 | Low | `requireWellFormedLeiosKey` accepts trailing bytes | CONFIRMED |
| 26 | Low | Leios operator BLS key written with the bare umask | CONFIRMED |
| 27 | Low | `-Xmx` comment/flag mismatch; genesis refresh cannot run while the node is up | CONFIRMED |
| 28 | Low | the darwin-2 Leios deploy is untagged | CONFIRMED |

---

## High findings

### BEAN-ADR-20260817-01 — a tx-ingest verdict collapses the whole bearer, including the producer's block-egress path

`network-protocols/.../txsubmission2/TxSubmission2Server.java:196`

```java
} catch (IngestWedged wedged) {
  ...
  channel.mux().close();
```

**New in this range.** Verified by `git show e39230ff2:...TxSubmission2Server.java | grep "mux()"`
→ no matches; at HEAD, one match at :196.

`Mux.close()` (`network-mux/.../Mux.java`) is not scoped to one mini-protocol:

```java
egress.shutdown();
try { bearer.close(); } catch (RuntimeException ignored) { }
channels.values().forEach(MuxChannel::closeChannel);
```

The caller's contract this overrides is still in the tree, unedited, at
`network-protocols/.../relay/RelayServer.java:764-766`:

> `// NON-FATAL (startNonFatalResponder): tx-submission2 is additive — a bad tx from a peer (or`
> `// a genuine tx-sub protocol violation) must drop only this mini-protocol, never the block`
> `// diffusion (ChainSync/BlockFetch) multiplexed on the same bearer.`

`startNonFatalResponder` (`RelayServer.java:629`) deliberately contains no `mux.close()`. The
property held at `e39230ff2` and is now broken from the callee side, leaving the caller's comment
asserting a guarantee it no longer has.

**The blast radius is not limited to inbound relay connections.** Traced end to end:

1. `MultiPeerFollower.java:286-293` — the producer dials a peer and starts the duplex:
   `N2nDuplex.start(mux, served, new N2nDuplex.TxSide(new MempoolTxProvider(...), new MempoolTxConsumer(mempool)), diffuseEraIndex, shedding)`
2. `N2nDuplex.start` unconditionally ends with
   `N2nResponders.start(mux, reader, transactions == null ? null : transactions.consumer())`
3. `N2nResponders.java:158-166` — `new TxSubmission2Server(mux.responderChannel(TX_SUBMISSION2), txConsumer, peer, violations)`, the 4-arg form, which resolves to `IdlePolicy.defaults()` and `TxIngestActivity.shared()`. No call site opts in.
4. The same `mux` carries the producer's own `ChainSyncClient` and `BlockFetchClient`
   (`MultiPeerFollower.java:294-295`).

`N2nResponders`' own class javadoc states why this matters:

> *"Running this bundle on an **outbound** connection (the one we dialed) lets the upstream relay
> pull our chain over the same TCP connection — so a producer behind NAT can diffuse forged blocks
> without any inbound listener."*

So a tx-ingest verdict on an outbound link destroys, in one call: the producer's follow of that peer,
and that peer's ability to pull our forged blocks.

The log line printed immediately above the close — *"collapsing the bearer so the peer redials"* — is
false for every outbound connection. We dialled.

**Minimal fix.** Do not close the `Mux` from inside the responder. Return from `run()` and let the
owner of the bearer decide: the follow loop for outbound links, `RelayServer` for inbound. If a
bearer collapse is genuinely wanted, pass an `onDead` Runnable (default no-op) so the decision
belongs to the call site that knows the connection's role.

### BEAN-ADR-20260817-02 — the idle deadline is armed before the peer has ever spoken

`network-protocols/.../txsubmission2/TxIngestActivity.java:162-165`, `TxSubmission2Server.java:253`,
`:241-250`

```java
/** The last moment we had evidence this session was alive: an offer, else the connection open. */
private long lastLivenessNanos() {
  long offer = lastOfferNanos;
  return offer == 0L ? openedNanos : offer;
}
```

A session that has never received a message ages from `openedNanos`. `pull()` enters the same
verdict loop before MsgInit:

```java
private void pull(TxIngestActivity.Session session) {
  TxSubmission2Message init = awaitPeer(session, "MsgInit");
```

and `awaitPeer` runs `deadIngest` on every `pollNanos` slice. The `Math.min` guard does not rescue
this case, because for a never-fed session both terms measure the same elapsed time:

```java
long idleNanos = Math.min(session.idleNanos(), System.nanoTime() - waitingSinceNanos);
if (deadIngest(session, idleNanos)) { throw new IngestWedged(...); }
```

`deadIngest` then convicts after `DEFAULT_PEER_RELATIVE_IDLE_NANOS` = 10 minutes whenever any other
live session was fed inside that window — on mainnet, essentially always.

**A peer that never opens the mini-protocol is reachable, not hypothetical.** Production
`TxSubmission2Client` call sites are exactly two: `N2nDuplex.java:95` (guarded by
`transactions != null && transactions.provider() != null`) and `N2nFollowSessions.java:160`.
`RelayServer` constructs **none**. A bean relay accepting our dial therefore never sends MsgInit,
and our outbound bearer to it is collapsed every ten minutes, indefinitely.

**[coordinator]** — this finding has a second, sharper edge neither review reported: the file
contradicts itself. The `lastOfferNanos` field javadoc at `TxIngestActivity.java:145-149` states the
exact invariant the code does not implement:

> *"The zero is load-bearing: an open-but-never-fed session must NOT look like "fed at connection
> time", or two sessions that merely opened a few milliseconds apart would appear to have different
> feed histories on a network where nothing is flowing — **and the older one would be collapsed for
> no reason**."*

`lastLivenessNanos()` makes a never-fed session look *precisely* like "fed at connection time". The
sentinel is honoured only in `anotherSessionFedWithin`, which reads `other.lastOfferNanos` directly
and skips zeros (`:210-211`) — the *other*-session side. On the *self* side, both `idleNanos()` and
`isMostIdle()` route through `lastLivenessNanos()`. For two never-fed sessions opened milliseconds
apart, `isMostIdle()` compares their `openedNanos`, the older one is smaller, and the older one is
collapsed — the documented failure mode, live in the code that documents it.

Compounding this, `open()`'s javadoc at `:78-80` asserts the opposite of the field javadoc
(*"The session starts "fed" at the current instant"*). Two javadocs in one file give contradictory
contracts; the code implements the weaker one.

**Minimal fix.** Add an `everFed` predicate and return false from `deadIngest` when
`lastOfferNanos == 0`. The wedge this feature exists for (relay-3, `tx.r r303/s301`) had 303
receives — a previously-fed session going silent is the only case that needs bounding.

### BEAN-ADR-20260817-03 — the hard backstop cascades across every bearer in roughly one poll slice

`TxSubmission2Server.java:99-106`, `:174`, `TxIngestActivity.java:224-242`

`IdlePolicy`'s javadoc promises staggering:

> *"It fires only for the idlest session ({@link TxIngestActivity.Session#isMostIdle()}), so peers
> are recovered one at a time and a producer never loses every bearer together."*
> *"…the worst case on a genuinely transaction-free network is one staggered redial per peer per
> two hours."*

`isMostIdle()` ranks only sessions still in `live`. The collapsed session leaves `live` **before** the
catch body runs, because `run()` holds it in try-with-resources (`:174`) and Java closes a resource
before executing any catch clause:

```java
try (TxIngestActivity.Session session = activity.open(peer)) {
  pull(session);
} catch (MuxException disconnected) {
...
} catch (IngestWedged wedged) {          // session already removed from `live` here
```

So once every session has passed the 2 h bound, A fires and deregisters; B's next poll (≤ 30 s)
finds `isMostIdle()` true and B has already exceeded the bound; then C. All N bearers drop within
roughly N × `pollNanos`, not N × 2 h. Two transaction-free hours are routine on preview, preprod and
Musashi.

`TxIngestActivityTest.theHardBackstopPicksOneSessionAtATime` (`:148-171`) demonstrates the mechanism
(`a.close(); assertTrue(b.isMostIdle())`) and asserts it as desired behaviour.

**Minimal fix.** Rate-limit backstop collapses process-wide, or require a session to have been fed at
least once (which also fixes -02).

### BEAN-ADR-20260817-04 — an empty `ReplyTxIds` defeats the anti-wedge design permanently

`TxSubmission2Server.java:46-50`, `:281-291`; `TxIngestActivity.java:172-181`

The class javadoc claims: *"**The ingest path cannot wedge forever.** Every inbound wait is
bounded."*

The reply size check is one-sided:

```java
if (ids.txIds().size() > MAX_UNACKED) { throw new ProtocolException(...); }
...
session.noteOffer(ids.txIds().size());
```

and `noteOffer` treats any answer as liveness, by explicit design:

```java
/**
 * Record that the peer answered our request with {@code txIdCount} txids. ANY answer counts as
 * ingest liveness — even an empty one — because the discriminator asks "is this session still
 * moving?", not "how much is it delivering".
 */
```

A peer answering every blocking `MsgRequestTxIds` with `ReplyTxIds([])` therefore refreshes
`lastOfferNanos` each round. `idleNanos()` stays near zero, `deadIngest` never convicts, the gauge
reads healthy, and bean ingests **zero** transactions from that peer forever — while spinning one
round-trip per iteration with no backoff. This is the exact 50.5 h outcome the change was written to
prevent, reachable through the mechanism meant to detect it.

**Minimal fix.** Reject an empty list in reply to a blocking request, and do not count it as
liveness.

*Upstream conformance note:* both reviews stated upstream treats this as
`ProtocolErrorEmptyBlocking`. That citation could not be opened locally and is recorded as an
assumption; the bean-side behaviour above is confirmed independently of it.

### BEAN-ADR-20260817-05 — the raw-base cache key cannot invalidate on a reader change

`node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/internal/SnapshotGeneration.java:86-92`

```java
boolean matches(Source source) {
  return networkId == source.networkId()
      && baseSlot == source.basePoint().slot()
      && java.util.Arrays.equals(baseHash, source.basePoint().hash())
      && sourceKind.equals(source.kind())
      && sourceDigest.equals(source.digest());
}
```

`Source` is `record Source(int networkId, LedgerPoint basePoint, String kind, String digest)`
(`:65`). The key contains the genesis digest, the network, and the base point — and **no bean
version and no reader-semantics token**.

A node that built a 0-entry raw base with the pre-`1319f3eb2` reader, from unchanged genesis bytes,
matches its own stale manifest and reuses the poisoned generation. The fixed reader is never invoked.

The change set knows this. `ops/darwin-2/leios-supervisor.sh:33-35` states *"THE FIX ALONE IS NOT
ENOUGH … db/leios/utxo* generations MUST be discarded on the deploy that carries this"* — but the
supervisor's only wipe (`:185-190`) is gated on the genesis **bytes** changing:

```sh
if [ -n "$oldsha" ] && [ "$newsha" != "$oldsha" ]; then
  ...
  rm -rf "$LEIOS/db/leios" 2>/dev/null
fi
```

never on a bundle change. The precondition for a correctness fix exists only as a shell comment.

Worse, the degradation is asymmetric: `GenesisStakeDistribution` re-parses on every boot and now
*does* read `extraConfig`, so σ and reserves become correct against an empty UTxO base — a state
strictly more inconsistent than before the fix.

**Minimal fix.** Put a reader-semantics token into `sourceKind` (e.g. `"shelley-genesis-v2"`), bumped
whenever the accepted genesis layouts change. A fixed bean then rejects the poisoned generation by
construction and the shell comment becomes unnecessary.

### BEAN-ADR-20260817-06 — the genesis parse failure is swallowed into a null tracker on a warm boot

`node-diagnostics/.../internal/SnapshotLedgerStateFactory.java:139-159`

```java
if (snapshotStateBytes == null && genesis.isPresent()) {
  try {
    GenesisBootstrap bootstrap = genesis.orElseThrow();
    EpochSchedule epochs = EpochSchedule.fromGenesis(bootstrap.epochLength());
    LedgerState ls = new LedgerState();
    bootstrap.seed().accept(ls);
    ...
  } catch (RuntimeException e) {
    System.err.println("from-genesis ledger-state tracker disabled: " + e);
    return null;
  }
}
```

`ShelleyGenesisInjection.parse` throws `IllegalArgumentException`. On a **cold** boot `StorageWiring`
parses first and kills the process — the intended loud failure. On a **warm** boot the cached raw
base (see -05) means `StorageWiring` never parses, so this catch is the only reader: the node boots
with no σ, is never elected, and emits one line to stderr.

That is precisely the silent state `1319f3eb2` claims to abolish, and `FullNodeMain.java:1203`
markets the mechanism as a safety property:

> `// Defensive: any seeding failure disables the tracker, never the node.`

**Minimal fix.** Rethrow when `genesis.isPresent()` — an operator who passed `--shelley-genesis`
asked for a seeded tracker and must be told loudly when they did not get one.

### BEAN-ADR-20260817-07 — the #23 gate consumes the unfiltered peer-ahead signal the same loop filters for #177

`node-app/.../MultiPeerFollower.java:2020-2025` vs `:2147-2153`; javadoc claim at `:3283-3285`

In one iteration of the same loop, 127 lines apart:

```java
// :2020
boolean peerAhead = peerAheadByHeight(beanTipBlockNoNow, bestPeerBlockNoNow);
// FOLLOW-4: require the peer-ahead signal to PERSIST across two consecutive ticks — a one-tick
// transient (a header arrived but is not yet adopted, ~0.1-1 s) must not fire the blunt
// forceReconnectAll and tear down every follow + diffusion session during the height race.
boolean fastPeerAhead = peerAheadPersisted(peerAhead, prevFastPeerAhead);
```

```java
// :2147 — the same two raw values, unfiltered
livenessTick(
    livenessWatchdog, stallTipVersion, mempoolDepth.getAsInt(),
    beanTipBlockNoNow, bestPeerBlockNoNow, now);
```

`livenessTick` passes them straight to `livenessCorroborated`, whose first branch is
`if (peerAheadByHeight(ourTipBlockNo, bestPeerBlockNo)) return true;`. Its javadoc asserts:

> *"It cannot fire on an ordinary gap: during one there is no block for any peer to be ahead with."*

That is contradicted by the code twelve lines above the call, which exists because during the
adoption lag a peer **is** ahead by height while nothing is wrong.

**Rate.** Derived from the file's own constants rather than from either reviewer's estimate:
`HEALTH_TICK_MILLIS = 4_000` (`:489`); the #177 comment gives an adoption lag of 0.1–1 s; the #23
javadoc gives a measured mainnet gap mean of 20.209 s and `P(gap ≥ 75 s) = 0.02494`. Long gaps ≈
(86 400 / 20.209) × 0.02494 ≈ 107/day; the probability a 4 s tick lands inside the adoption lag at
the close of one is ≈ 0.025–0.25. That gives roughly **3–27 spurious fires/day** on a producer whose
mempool is non-empty — better than the 93–102/day plateau the commit set out to fix, but far from the
"~one per 34 days" the commit message claims.

**Severity is moderated by the action.** A #23 fire engages a *shed* (pausing tx announcements), and
`livenessTick:2456-2467` releases it as soon as the tip advances — which, at the close of a gap, is
immediately. The cost of a false positive is one spurious alarm plus roughly one tick of paused
announcements, not #177's `forceReconnectAll`. The defect is therefore alarm-fidelity, not
availability: the watchdog rebuilt to stop crying wolf still cries wolf several times a day.

**Minimal fix.** Reuse `peerAheadPersisted` for the corroboration gate, or require a height delta
≥ 2.

### BEAN-ADR-20260817-08 — #23 detection regresses from 75 s to 240 s for the incident it exists for

`MultiPeerFollower.java:3299-3308`; `BLIND_RECOVERY_EXPECTED_BLOCKS = 12.0` (`:3227`)

```java
static boolean livenessCorroborated(
    long ourTipBlockNo, long bestPeerBlockNo, long frozenMillis, double activeSlotsPerSecond) {
  if (peerAheadByHeight(ourTipBlockNo, bestPeerBlockNo)) {
    return true;
  }
  if (activeSlotsPerSecond <= 0.0 || frozenMillis <= 0) {
    return false;
  }
  return blindRecoveryWarranted(activeSlotsPerSecond * (frozenMillis / 1000.0));
}
```

One reviewer rated this PLAUSIBLE, having failed to locate the incident record (it grepped for
`"50 tx/s"`, which is not the phrasing used). The record exists and was read during
cross-validation: `lode/research/performance/follow-stall-under-diffusion-load.md`. It states that
only 2 ChainSync peers were connected, both parked in `MuxChannel.receive` having already sent
RequestNext, and:

> *"**Nothing bean-side is stuck — the peers are simply not sending.**"*
> *"The network produced ~8 blocks in the window that bean never received on those 2 bearers."*

Zero RollForwards means the candidate registry is frozen, so `peerAheadByHeight` is false for the
whole event. Only the statistical arm remains, and at f = 0.05 it needs 12 / 0.05 = **240 s** inside
an event the 75 s shed is what ended.

The modified `Regression_23_liveness_watchdog.java` supplies `OUR_TIP = 100L, PEER_TIP = 103L` and
describes them as *"the incident's block evidence"*. The repo's own RCA says the incident had no such
evidence.

**Minimal fix.** Give the #23 shed its own, far lower bar. Its action is a reversible pause of
best-effort work; sharing `BLIND_RECOVERY_EXPECTED_BLOCKS` with `forceReconnectAll` makes the cheap
action inherit the expensive action's latency. A third corroboration that survives a frozen registry
— mempool non-empty **and growing** while the tip is frozen — is the actual #23 signature and cannot
occur on an ordinary gap.

### BEAN-ADR-20260817-09 — the tx-ingest gauge disappears exactly when ingest dies

`node-app/.../perf/MetricsServer.java:119-122`

```java
private static void txIngest(StringBuilder b) {
  List<TxIngestActivity.Sample> samples = TxIngestActivity.shared().samples();
  if (samples.isEmpty()) {
    return;
  }
```

against the same method's javadoc:

> *"An idle age climbing without bound on one peer while the others stay near zero IS the wedge;
> alert on `max(bean_txsub2_ingest_idle_seconds)`."*

`Session.close()` deregisters on **every** exit path of `run()`, including the two silent ones (the
`OwnerCallbackFailure` swallow at `TxSubmission2Server.java:197-198` and the violation return at
`:199-205`). A responder that *dies* therefore vanishes from the metric; only one that is *parked*
stays visible. Total ingest death yields no series at all, so `max(...)` is **no data**, not a high
value — no alert fires, and the dashboard is clean.

This is the documented lying-gauge failure mode in new clothing: absence reads as health.

**Minimal fix.** Always emit the family, plus `bean_txsub2_ingest_sessions` (0 when empty) and a
terminated-sessions counter.

### BEAN-ADR-20260817-10 — a Leios w32 join failure reverts to the legacy committee

`node-app/.../FullNodeMain.java:4309-4319`; `node-app/.../leios/LeiosProducerService.java:548`

```java
private static List<LeiosBlsStake> leiosW32Distribution(
    LedgerStateTracker tracker, PoolDistribution pd) {
  try {
    LedgerState ledger = tracker.ledgerState();
    return LeiosBlsStakeLoader.join(pd, ledger::currentPoolParametersOf);
  } catch (RuntimeException e) {
    System.err.println(
        "🌿 Leios w32: could not join leios_key with the stake distribution: " + e);
    return List.of();
  }
}
```

```java
// LeiosProducerService.buildCommitteeState
if (w32Enforced && !w32Distribution.isEmpty()) {
```

An empty list under an enforced gate silently selects the **legacy** committee: ascending-weight seat
order and pool-id-derived keys, while the network is on descending-σ with registered keys. Every seat
index then resolves to the wrong key in both directions, and bean keeps *emitting* votes under
semantics the network no longer implements. The refresher re-runs this at every epoch boundary, so it
can also happen mid-run.

`LeiosBlsStakeLoaderTest.aMalformedCapturedKeyIsNotSilentlyDowngraded` pins that `join` throws loudly
*because* conflating the two "would leave bean with the right seat count and the wrong key table" —
and the sole caller converts that throw into exactly that outcome.

**Honest framing:** this is documented intent, not an oversight. `leiosW32Distribution`'s own javadoc
says *"Returns an empty list on failure so a join problem degrades to the legacy committee rather
than taking Leios production down."* The objection is to the choice, not to a hidden bug: for a
committee whose seat index is what a vote carries, the correct degradation is to **stop voting**, not
to vote under superseded rules.

**Currently latent** — the gate is off. It becomes live at handoff step 4
(`cardano.bean.leios.w32.enforce`). Treat as a blocker for that step.

**Minimal fix.** On the w32 path, a join failure must make the producer non-voting
(`Optional.empty()`), never fall back.

### BEAN-ADR-20260817-11 — no single-instance guard in the Leios supervisor

`ops/darwin-2/leios-supervisor.sh:67`

```sh
echo $$ > "$LEIOS/supervisor.pid"
```

Verified by grep over the whole file: `supervisor.pid` is **written and never read**, and the file
contains no `flock`, no `set -o noclobber`, no `pgrep` self-check, and no `trap`. It sets `set -u`
only; there is no `set -e`.

Started twice, supervisor B's `pkill -f "$MARK"` kills A's JVM; A restarts; A's `pkill` kills B's.
No producer survives longer than one restart period (~23 s), indefinitely — and by -12 the log
records only `node exited (0)`.

**Minimal fix.** Claim the PID file under `set -o noclobber`, verify the recorded PID is not live,
and `trap … EXIT` to release it.

### BEAN-ADR-20260817-12 — every node exit is logged as `(0)`

`ops/darwin-2/leios-supervisor.sh:287`

```sh
echo "[supervisor $(ts)] node exited ($?); restarting in 20s" >> "$LOG"
```

Reproduced under the script's own `#!/usr/bin/env bash`:

```
[supervisor 03:20:24] node exited (0); restarting in 20s     # $(ts) runs first, clobbering $?
[supervisor 03:20:24] node exited (42); restarting in 20s    # with rc=$? captured first
```

The command substitution executes during expansion and resets `$?` before it is read. This destroys
the highest-value triage signal on a producer: 143 (SIGTERM, i.e. finding -11), 137 (OOM killer),
3 (`-XX:+ExitOnOutOfMemoryError`, which this launcher sets at `:259`) and 127 (missing JVM) all read
as a clean exit.

**Minimal fix.** `rc=$?` on its own line immediately after the JVM returns.

---

## Medium findings

### BEAN-ADR-20260817-13 — the encode boundary checks the possession proof's length, never its validity

`ledger-conway/.../PoolParameters.java:246-280`

`encodeLeiosKey` is thorough about *shape*: it rejects a wrong-length public key, and specifically
rejects the 96-byte CIP-0164 `mu1 ‖ mu2` form with a five-line explanation that registering it
"leaves the pool's committee seat KEYLESS — seated, silently unable to vote". It then accepts **any**
48 bytes as the proof without verifying it.

`LeiosKeyRegistrationTest:164` is named *"a well-sized but wrong-scheme proof registers silently and
seats KEYLESS"* and pins that outcome as expected. For an irreversible on-chain write, the cheap
check that matters is the one omitted.

**Correction to the review that raised this:** it claimed the fix is "one line away" because
`BlsVote.verifyPossessionProof` exists. It is not. `BlsVote` lives in the **`crypto-ffi-sodium`**
module; `ledger-conway/build.gradle` depends on `:crypto`, a different module, and its comments state
the layering is deliberate (*"ledger production remains independent of network protocols"*).
Verifying inside `PoolParameters` would require a new cross-layer module dependency.

**Minimal fix.** Verify the PoP at the *call site* that assembles the registration — which already
has both halves and both modules on its classpath — not inside the ledger encoder.

*Mitigating:* `LeiosOperatorBlsKey.leiosKeyRegistrationSlot()` derives key and proof from one scalar,
so the self-service path cannot emit a mismatched pair.

### BEAN-ADR-20260817-14 — re-encoding a decoded registration is not byte-identical

`ledger-conway/.../PoolRegistrationCert.java:66-67`, `:296-311`

The class javadoc claims:

> *"{@link #from(StakeDelegationCerts.PoolRegistration, int)} therefore re-encodes a decoded
> registration byte-identically."*

and `writeOwnerSet` repeats it. But `writeOwnerSet` unconditionally normalises:

```java
private void writeOwnerSet(CborWriter w) {
  List<byte[]> hashes = new ArrayList<>(owners.size());
  for (Credential c : owners) { hashes.add(c.hash()); }
  hashes.sort(UNSIGNED_BYTES);
  w.writeTag(258).writeArrayHeader(hashes.size());
  for (byte[] h : hashes) { w.writeBytes(h); }
}
```

while the decoder (`StakeDelegationCerts.java:613-616`) tolerates an untagged, unsorted, or
indefinite `pool_owners`. `relays`, `pool_metadata` and `leios_key` are captured verbatim precisely
to preserve round-trip; `pool_owners` is not.

An agent probe compiled against the built jars produced:

```
tag258=true  sorted=true   byteIdentical=true   (in=188B out=188B)
tag258=true  sorted=false  byteIdentical=false  (in=188B out=188B)
tag258=false sorted=true   byteIdentical=false  (in=185B out=188B)
tag258=false sorted=false  byteIdentical=false  (in=185B out=188B)
```

The coordinator verified the code shape that produces this but did not re-run the probe. Every pool
registered before Conway has an untagged owner set, so decode → `from()` → `encode()` grows the cert
by 3 bytes and can silently reorder owners — changing the transaction.

`reEncodingADecodedRegistrationIsByteIdentical` passes only because its `golden()` writes
`writeTag(258)` with pre-sorted owners: it exercises the single shape that round-trips.

**Minimal fix.** Capture `pool_owners` verbatim as the other variable-shape fields are, or narrow the
javadoc to canonical input and say so.

### BEAN-ADR-20260817-15 — `pollNanos <= 0` restores the unbounded receive

`TxSubmission2Server.java:114`, `network-mux/.../MuxChannel.java:268-271`

`IdlePolicy` is a public record with no validation and a documented convention: *"A non-positive
value disables that bound."* For the three deadlines that is true. For `pollNanos` it means something
categorically different:

```java
public <T> T receive(CborDecoder<T> decoder, long timeoutNanos) {
  if (timeoutNanos <= 0) {
    return receive(decoder);   // the original unbounded park
  }
```

The blocking wait never returns, `deadIngest` is never consulted, and **all three** bounds are
disabled at once. An operator setting `-Dcardano.bean.txsub2.ingest.poll.seconds=0` to reduce wakeups
reproduces the 50.5 h incident.

**Minimal fix.** Reject it in the compact constructor: `pollNanos` is the re-arm slice, not a
deadline.

### BEAN-ADR-20260817-16 — the capture transport inherits the disconnect policy and a colliding label

`network-protocols/.../api/OutboundN2nCaptureTransport.java:906`

The capture path uses the two-argument `TxSubmission2Server` constructor, which chains to
`(channel, consumer, "?", ProtocolViolationLog.shared())` and thence to `IdlePolicy.defaults()` and
`TxIngestActivity.shared()`. Two consequences:

1. A capture session on a peer that does not push transactions tears down its own capture bearer
   after 10 minutes — against the standing forensic directive to capture all traffic and flag rather
   than terminate.
2. Every capture session emits `bean_txsub2_ingest_idle_seconds{peer="?"}`. Two concurrent sessions
   produce a duplicate label set in one scrape, which Prometheus rejects outright — losing **all**
   bean metrics from that process, not just this family. `Mux.peerLabel` also defaults to `"?"`, so
   any pre-label window has the same effect.

**Minimal fix.** Add a named `IdlePolicy.observeOnly()` (live poll, all deadlines disabled) for this
call site, and drop or disambiguate samples whose label is `"?"`.

### BEAN-ADR-20260817-17 — the #197 density predicate cannot change the outcome on any bean network

`MultiPeerFollower.java:3377-3384`, `:3170`, `:3227`, `:446`

```java
if (blindRecoveryWarranted(expectedBlocksInFrozenWindow)) {
  return StallResponse.RECONNECT_ESCALATED;
}
return consecutiveQuietStalls > STALL_PRESERVE_QUIET_WINDOWS
    ? StallResponse.RECONNECT_ESCALATED
    : StallResponse.PRESERVE_DIFFUSION;
```

With `STALL_PRESERVE_QUIET_WINDOWS = 1`, `BLIND_RECOVERY_EXPECTED_BLOCKS = 12.0`,
`STALL_RECOVERY_MILLIS = 150_000`, and `expectedBlocksInFrozenWindow(n, f) = f × n × 150`:

| n | expected at f=0.05 | density arm | window arm | outcome |
|---|---|---|---|---|
| 1 | 7.5 | false | `1 > 1` false | PRESERVE |
| 2 | 15.0 | true | `2 > 1` true | ESCALATED |
| 3 | 22.5 | true | true | ESCALATED |

The two arms agree for every n. They first diverge at n=1 only when f ≥ 0.08, which no bean network
uses (all four run f = 0.05). The recalibration is therefore inert on every network it ships to.

Consequently the escalation log at `:1987-1992`, which selects its message with
`blindRecoveryWarranted(expectedBlocksInWindow)`, always takes the *"quiet implausible …"* branch and
credits a predicate that decided nothing — while the `", no fresh peers"` string is unreachable on
f = 0.05 and will never be seen by an operator.

### BEAN-ADR-20260817-18 — `followEpochSchedule` keys off boot mode, not Byron prefix

`node-app/.../FullNodeMain.java:3456-3462`

```java
static EpochSchedule followEpochSchedule(
    boolean fromGenesisSeedPresent, Optional<ShelleyGenesis> shelleyGenesis, String network) {
  return (fromGenesisSeedPresent && shelleyGenesis.isPresent())
      ? EpochSchedule.fromGenesis(shelleyGenesis.get().epochLength())
      : EpochSchedule.forNetwork(network);
}
```

`EpochSchedule.fromGenesis(n)` yields `(n, 0, 0, n)` — no Byron prefix. Mainnet's real schedule is
`(21_600, 4_492_800, 208, 432_000)`; preprod's is `(21_600, 86_400, 4, 432_000)`.

The method's own javadoc acknowledges the hazard's existence — *"preprod/preview/mainnet keep their
per-magic anchors (which carry a Byron prefix `fromGenesis` cannot express)"* — but the guard only
covers the case where `fromGenesisSeedPresent` is false. A snapshot-less producer on a Byron-era
network takes the other branch and hands every `PeerHeaderValidator` a schedule under which
`epochOf(4_492_800)` answers 10 instead of 208, η never rolls at a real boundary, and every followed
header fails VRF.

**Reachability is PLAUSIBLE, not confirmed.** No in-repo launcher runs preprod or mainnet
snapshot-less, and the pre-existing `FromGenesisEpochNonce` and `scheduleEpochs` already make the
identical assumption under the identical guard — so `8a19231de` makes the follow path agree with the
forge path rather than creating a new skew. Settled by whether any producer is ever started with
`--shelley-genesis` and no `--snapshot` on a Byron-era net.

**Minimal fix.** Gate on the network's own shape (`!EpochSchedule.forNetwork(network).hasByronPrefix()`)
rather than on the boot mode, or fail closed on an unrecognised network.

### BEAN-ADR-20260817-19 — `margin` and duplicate owners are unvalidated at the encode boundary

`ledger-conway/.../PoolRegistrationCert.java:111-160`, `:301-311`

The compact constructor validates `poolId` and `vrfKeyHash` lengths, `pledge`/`cost` non-negativity,
the network-id nibble, reward-account and owner hash widths, script owners, and the relays major
type. For `margin` it performs only `Objects.requireNonNull`.

`Ratio` normalises the denominator positive and reduces by gcd but permits a **negative numerator**,
and `writeTo` emits it with `writeInteger`, which encodes negatives as CBOR major type 1 — not a
`unit_interval`. `numerator ≤ denominator` is also unchecked.

Separately, `writeOwnerSet` writes `hashes.size()` entries after sorting without deduplicating, so a
duplicated owner produces a `258`-tagged "set" containing a repeat.

Neither is peer-reachable — both are self-inflicted and the ledger would reject the transaction — but
the class advertises itself as *the* encode boundary and these are the last two fields that can leave
it malformed.

### BEAN-ADR-20260817-20 — wall-clock arithmetic on the watchdog path

`MultiPeerFollower.java:1876, 1792-1836, 2083, 2208`; `LivenessWatchdog.java:126-141`

The whole watchdog path uses `System.currentTimeMillis()`; there is no `nanoTime` on it. That is
pre-existing for the timer itself. What is **new** is `livenessCorroborated:3307`, which converts a
wall-clock delta into a statistical claim about the network:

```java
return blindRecoveryWarranted(activeSlotsPerSecond * (frozenMillis / 1000.0));
```

A forward NTP step of ≥ 240 s with a non-empty mempool makes the predicate true and logs a 240 s
consensus stall that never happened; a backward step disarms both #23 and the 150 s stall watchdog
for its duration. This repo has already lost blocks to wall-clock gating (#201).

By contrast the txsub2 path is clean and is the model to copy: `TxIngestActivity.java:57` takes
`System::nanoTime`, and `TxSubmission2Server` and `MuxChannel` contain no `currentTimeMillis`,
`Instant.now` or `LocalDateTime` at all.

**Minimal fix.** `System.nanoTime()/1_000_000` for window arithmetic; keep wall clock for log stamps.

### BEAN-ADR-20260817-21 — `pkill` + fixed `sleep 3`, then `rm -rf` under a possibly-live JVM

`ops/darwin-2/leios-supervisor.sh:188-189`

```sh
pkill -f "$MARK" 2>/dev/null; sleep 3
rm -rf "$LEIOS/db/leios" 2>/dev/null
```

No death verification, no SIGKILL escalation, no retry. bean's shutdown hook
(`FullNodeMain.java:1011-1052`) performs `persistUpTo`, a checkpoint advance and three store closes,
routinely longer than 3 s on a multi-GB LSM. The `rm -rf` can therefore delete `db/leios` underneath
a live `persistUpTo`, leaving dead-chain checkpoints against a new genesis.

**Minimal fix.** Bounded wait for exit, escalate to SIGKILL, verify the process is gone, and only
then delete.

### BEAN-ADR-20260817-22 — per-connection metric labels carry the ephemeral port

`network-protocols/.../relay/RelayServer.java:648`, `node-app/.../perf/MetricsServer.java:127-141`

Inbound peers are labelled `"inbound:" + socket.getRemoteSocketAddress()`, which includes the
ephemeral source port. Three new metric families are labelled by it, so every accepted TCP connection
mints three short-lived time series — unbounded cardinality growth on a public relay, and the first
per-connection label in that file.

**Minimal fix.** Label by IP, or export an aggregate (`…_max_idle_seconds` plus a session count) and
keep per-peer detail in `TxIngestActivity.describe()`.

### BEAN-ADR-20260817-23 — `LeiosOperatorBlsKey`'s stated contract is inverted by its caller

`node-app/.../leios/LeiosOperatorBlsKey.java:141-144` vs `FullNodeMain.java:4252-4267`

The loader promises:

> *"Absence is the only tolerated failure… silently downgrading a misconfigured producer to
> non-voting would look exactly like the missing-key case an operator is trying to fix."*

The only caller wraps `loadFromPoolDir` in `catch (Exception e) { System.err.println(...) }` **after**
`localPoolIds.add(poolId)` has already run — producing exactly that silent non-voting downgrade for a
malformed key file.

**Minimal fix.** Catch `PoolKeys.loadFrom` and the BLS load separately; make the latter fatal.

---

## Low findings

### BEAN-ADR-20260817-24 — `make test-report` fails open

The target's help text promises *"fails unless the JUnit XML proves tests ran"*, but the only hard
gate is `files -eq 0`; there is no `tests > 0` assertion. The parse depends on the four attributes
`tests skipped failures errors` appearing in that exact order, adjacent and single-spaced. If
Gradle's XML writer reorders or reformats them, `stats` is empty, `[ "" -gt 0 ]` errors to status 2,
the `if` takes the false branch, and the target exits 0 having printed empty counts. A target whose
purpose is to make a green meaningful degrades to a green when it cannot parse.

Companion: `find . -path '*/build/test-results/*'` sweeps `.claude/worktrees/*/build/`, so stale
agent-worktree results are both deleted and counted. (Confirmed present: greps in this session
returned four stale worktrees under `.claude/worktrees/`.)

**Minimal fix.** After `set -- $$stats`, fail when `$# -ne 4`; scope the `find` away from `.claude/`.

### BEAN-ADR-20260817-25 — `requireWellFormedLeiosKey` accepts trailing bytes

`ledger-conway/.../PoolParameters.java:283-302`

The validator reads the array header and both byte strings but never checks `r.hasRemaining()`. So
`withRawLeiosKey(Optional.of(slot ‖ junk))` validates, and `writeTo` writes all of it — the cert
header says 11 elements while the array carries 12. The inconsistency is visible within this same
change set: `LeiosOperatorBlsKey.loadFile:187` *does* check `hasRemaining()`.

Not reachable from the two production producers of a slot, so this is API hardening rather than a
live defect.

### BEAN-ADR-20260817-26 — Leios operator BLS key written with the bare umask

`node-app/.../leios/LeiosOperatorBlsKey.java:238-256` uses `Files.write(..., CREATE_NEW, WRITE)`,
typically yielding 0644. The repo already has the correct pattern in
`MithrilSignerKeyStore.java:174-179` (0600 best-effort) for a key its own comment calls
*"low-value"*. This key forges Leios votes. No production caller yet — tests only.

### BEAN-ADR-20260817-27 — `-Xmx` comment/flag mismatch; genesis refresh cannot run while the node is up

`ops/darwin-2/leios-supervisor.sh:232` comments *"-Xmx5g + free-ratio/periodic-GC mirror the preprod
node"*; `:257` passes `-Xmx3g`. Comment/flag drift is the defect class this file's own
`resolve_main_class` header blames for the 2026-08-03 preprod outage.

The genesis refresh sits at the top of the `while true` loop and the JVM runs in the **foreground**
(`:257`–`:283`, with the exit echo at `:287`). A node that stays up for two weeks never re-checks the
genesis — while the file states Musashi resets every couple of weeks, and the 2026-08-07 multi-day
outage was exactly "folding a dead network's genesis". The reset detector cannot fire during the
window it exists to cover.

### BEAN-ADR-20260817-28 — the darwin-2 Leios deploy is untagged

`ops/darwin-2/leios-supervisor.sh:25` pins bundle `9816c8b1a`; the newest `deploy/darwin2-leios/*`
tag is `20260802T010416Z` → `b10d18f08`. The bundle currently running every finding in this report
has no deploy tag.

---

## Test integrity

Assessed against the standing rule that every bug gets a failing (−) and passing (+) test with or
before the fix. Two claims were verified directly by the coordinator:

**`Regression_197_mainnet_quiet_stall_not_a_constant.falsePositiveBudgetIsThreeOrdersOfMagnitudeSmaller`
references no bean symbol at all.** Its entire body is arithmetic over local doubles:

```java
double meanGapSeconds = 20.209;
double gapsPerDay = 86_400.0 / meanGapSeconds;
double before = gapsPerDay * Math.exp(-150.0 / meanGapSeconds);
double after  = gapsPerDay * Math.exp(-300.0 / meanGapSeconds);
assertTrue(before > 2.0, ...);
assertTrue(after < 0.01, ...);
assertTrue(before / after > 1_000.0, ...);
```

It is green on an empty repository and can never detect a regression.

**Every `livenessTick` call in `Regression_23_liveness_watchdog.java` passes `OUR_TIP = 100L,
PEER_TIP = 103L`** (lines 95, 102, 131, 138, 165, 191). `peerAheadByHeight(100, 103)` is true, so
`livenessCorroborated` returns at its first branch on every call and the corroboration gate — the
entire subject of `40b884455` — is never exercised. These tests behave identically against the
pre-fix watchdog. The gate is pinned only by two methods in the sibling new file,
`suppressedWindowKeepsTheFreezeClockAndTheRearm` and
`ordinaryGapDoesNotShedButASustainedFreezeStillDoes`.

Reported by the reviewers and consistent with the code read, but not individually re-executed by the
coordinator:

- `MultiPeerFollower.java:1970` — the #197 *caller* change (feeding `expectedBlocksInFrozenWindow`
  the consecutive-window count instead of the fixed window) is unpinned. All #197 tests call the pure
  functions directly; nothing asserts they are wired together. Reverting the caller leaves the suite
  green. This is the largest single gap in the range.
- `Regression_197_dense_net_quiet_stall_first_fire_reconnect` lost its discriminating value when
  `DENSE_EXPECTED_BLOCKS` changed from `0.05 * 150` (7.5, the number the bar change flips) to a
  literal `15.0`, which clears both the old 7.0 and the new 12.0 bar.
- `MetricsServerTest.perConnectionTxIngestIdleAgeIsExported` never asserts a value; a gauge
  hard-wired to 0 passes it.
- `TxIngestActivityTest.theHardBackstopPicksOneSessionAtATime` asserts the -03 cascade as desired.
- `StorageWiringTest.shelleyGenesisSeedsTheBaseAndAFreshOverlay` writes `{"initialFunds":{}}` and
  asserts a 0-entry base — codifying the degraded outcome the fix exists to distinguish from a real
  empty genesis, and unchanged pre-fix.
- `Regression_txsub2_ingest_idle_deadline.aQuietNetworkNeverCollapsesAnIngestSession` covers only the
  all-quiet arm, never the mixed arm where -01 and -02 live; `…idleDeadlineCollapsesAWedgedSession`
  asserts the bearer collapse as correct.
- `PoolRegistrationCertEncodeTest`'s golden is built with the same `CborWriter` the encoder uses, so
  it pins field order and arity but cannot catch a non-canonical encoding.
- `BlsPossessionProofTest.proofIsASignatureOverTheKeysOwnCompressedBytes` is near-tautological
  (`possessionProof` is literally `signDemoVote(secretKey, publicKey(secretKey))`). It pins the
  message but cannot detect a wrong `DEMO_VOTE_DST`.

The targeted suites an agent executed were green — 85 tests, 0 failures, counted from the JUnit XML
rather than the `BUILD SUCCESSFUL` line. That green is consistent with both the fixed and the
pre-fix code for the tests named above, and must not be cited as deploy evidence.

## Corrections made during cross-validation

Recorded so the same claims are not re-raised or re-refuted later.

1. **"`BlsVote.verifyPossessionProof` is one line away from `encodeLeiosKey`" — false.** `BlsVote` is
   in the `crypto-ffi-sodium` module; `ledger-conway` depends on `:crypto`. They are distinct modules
   (`settings.gradle` lists both). The finding stands; the fix location changes — see -13.
2. **"The #23 incident has no write-up in the repo" — false.** One reviewer concluded this after
   grepping for `"50 tx/s"`. The RCA is at
   `lode/research/performance/follow-stall-under-diffusion-load.md` and its content *strengthens* the
   finding to CONFIRMED — see -08.
3. **`SnapshotGeneration` module path.** One reviewer placed it in `storage/`; it is in
   `node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/internal/`.
4. **#23 false-positive severity moderated.** One reviewer rated the unfiltered peer-ahead signal a
   High availability defect at 2.6–24 fires/day; the other cleared the false-positive side entirely
   having analysed only the statistical arm. Neither is right: the mechanism is real (-07) and the
   rate derived from the file's own constants is ~3–27/day, but `livenessTick`'s release path makes
   each fire self-healing within one tick, so the cost is alarm fidelity rather than availability.
5. **-10 is documented intent, not a concealed defect.** `leiosW32Distribution`'s javadoc states the
   fallback explicitly. The objection is to the design choice; the report says so.

## Cleared

Suspicions investigated and refuted, so they are not re-raised:

- **The BLS proof-of-possession is genuinely verified and total against hostile input.** An agent
  probe against the built jars returned clean `false` (no throw) for: the 96-zero-byte
  `KEYLESS_SEAT_KEY` as a public key; all-0xFF key and proof; the G2 identity key; a valid key with a
  G1 identity proof; bit-flipped, short and over-long inputs; nulls; and empty arrays. Length checks
  precede curve checks, and `validG1`/`validG2` reject wrong length, the infinity flag, off-curve and
  off-subgroup points before any pairing. Nothing is hand-rolled — it composes blst's `hash_to_g1`,
  scalar multiplication, Miller loop and `finalVerify`.
- **Committee construction cannot divide by zero or mis-order seats.** `LeiosBlsStake` rejects a
  non-positive σ denominator; `LeiosSeatCommittee` compares σ by exact `BigInteger`
  cross-multiplication with no division; `List.sort` stability plus `Comparator.reversed()` returning
  0 on equality preserves the pool-id pre-sort as the tie order, matching upstream's stable
  `sortOn (Down . snd)`.
- **A malformed on-chain `leios_key` cannot reach committee construction.** `readOptionalLeiosKey` →
  `requireWellFormedLeiosKey` enforces `[bstr96, bstr48]` at cert-decode time.
- **`leios_key` field position and optional-when-absent behaviour are right.** `writeTo` emits arity
  11 with the key and 10 without, placing the slot between `vrf_keyhash` and `pledge`; no `nil`
  placeholder is ever written.
- **The txsub2 path uses a monotonic clock throughout** and has no session/registry leak: `run()`
  opens the session in try-with-resources, so `live.remove(this)` executes on the normal,
  `MuxException`, `IngestWedged`, `OwnerCallbackFailure`, `RuntimeException` and `Error` paths, and
  `close()` is idempotent.
- **A timed-out `receive` does not corrupt the stream.** `MuxChannel.receive(decoder, timeoutNanos)`
  leaves `readPos` untouched on the deadline path, so `awaitPeer`'s re-arm premise holds; and the
  loop cannot hot-spin, since each iteration burns at least `pollNanos`.
- **`bestPeerBlockNo` is not attacker-inflatable.** `CandidateFragment` runs `ChainExtension.isExtension`
  and full Praos VRF/KES verification before advancing a candidate tip. The -07 exposure is honest
  peers, not an adversary.
- **The mainnet producer is not exposed to the genesis change.** Three independent guards
  (`SnapshotUtxoStores`' no-tables branch, `FullNodeMain`'s `snapshotStateBytes == null`, and the
  `producerMode && snapshotStateBytes == null && genesis.isPresent()` seed condition) mean a
  snapshot-booted mainnet node reaches none of the new reader paths.
- **`8a19231de` does not introduce a Byron skew**, it removes a forge/follow disagreement; the
  from-genesis family was already Byron-blind. See -18.
- **The supervisor's `pkill -f "$MARK"` cannot hit the sibling producers.** `MARK` is the
  `:164`-suffixed `--target` unique to the Leios node; `--peers` lacks the suffix; there is no
  `pkill -f FullNodeMain` anywhere. `rm -rf` cannot run on an empty variable — `set -u` is on and
  both path variables are literal assignments, quoted at every use. No secrets are passed on argv.
- **The "three defects" fix in `689fd1044` is substantive, not cosmetic**: the genesis URL moved to
  the authoring repo, the wipe gate moved from a `systemStart` string to a sha256 of the bytes
  (catching a same-`systemStart` respin the old gate structurally could not), and removing the
  python3 dependency restored a refresh that had never once run.

## Assumptions that could not be verified locally

Neither reviewer had network access, and the repo's `cardano-ledger` checkout is the known-stale 2023
branch. The following rest on citations that were not opened and are recorded as assumptions, not
facts:

- cardano-base's `minSigPoPDST` and `createPossessionProofDSIGN` — if bean's PoP DST does not match
  upstream's, every bean test still passes and every registered pool is silently seated keyless.
  The only settling evidence available is external: the 2026-08-13 handoff reports 19 of 20 Musashi
  pools seated and keyed as observed by a stock node.
- `ouroboros-consensus`'s `selectCommitteeByStake` / `mkLeiosCommittee` seat ordering.
- The CDDL position of `leios_key` in `pool_registration` — sourced from
  `lode/research/leios/w30-delta.md`, not from upstream read at a pinned rev.
- The 88-byte `LeiosVote` golden in `LeiosVoteGoldenW32Test`.
- ouroboros-network's treatment of an empty blocking `ReplyTxIds` as `ProtocolErrorEmptyBlocking`
  (bears on -04).

`PoolRegistrationCert` additionally has **zero production callers** in this repo. The live keyed
Musashi registrations were produced by tooling outside this boundary, so -13, -14, -19 and -25 are
findings about an encode boundary that nothing in-tree currently drives.

## Suggested remediation order

1. **-01 / -02** — stop the responder closing the `Mux`, and do not judge a never-fed session. These
   are live on darwin-2 and are the difference between a tx-sub fault and a diffusion outage.
2. **-05** — add a reader-semantics token to `SnapshotGeneration.Source.kind` so the genesis fix
   self-invalidates instead of depending on a shell comment; then **-06**, rethrow when a genesis was
   supplied.
3. **-12 / -11** — `rc=$?` first, then a lockfile claim. Without -12 nothing else on that box is
   diagnosable.
4. **-04, -03, -15** — close the remaining ways the "cannot wedge forever" claim fails.
5. **-09** — make the gauge present-at-zero before relying on it for the -01 shadow measurement.
6. **-10** — required before flipping `cardano.bean.leios.w32.enforce` (handoff step 4).
7. Test integrity — the #197 caller wiring and the #23 corroboration gate need tests that fail
   against `e39230ff2`.

Before enabling any tx-ingest deadline in production, run the new
`bean_txsub2_ingest_offers_total` gauge in shadow for at least a day and count sessions with
`offers == 0`. That single measurement settles -01 and -02 empirically.
