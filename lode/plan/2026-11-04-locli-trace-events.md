# Locli trace events bean still owes

Status: plan, 2026-11-04, revised after a `gpt-6-astra` review
(`codex exec -m gpt-6-astra`, xhigh, read-only). Worktree
`spike/wb-substitution`. No production code in this document.
The implementation checklist is `2026-11-04-locli-trace-events-todo.md`.

Goal: emit the log lines locli's BlockProp rebuild consumes, at the moment
the corresponding thing happens, in the JSON shape cardano-node 10.x writes
at DNormal. A missing line stays missing. locli is not fed a stand-in, and
it is not fed a length or a delta invented so a CDF fills in.

Out of scope: a full `wb analyse` run, `Benchmark.BenchTxSubSummary` (the
generator's line), and the 19 unrelated gate failures.

## What changed after review

Astra's blocking findings are accepted. The earlier draft was wrong on six
points:

- A multi-block `SendFetchRequest` does not contribute a peer-CDF sample.
  `isValidBlockObservation` requires no critical errors and
  `boChainDelta == 1`. Request `length` raises that delta with `max`, and a
  later adoption cannot lower it. The acceptance check is no longer "sample
  count equals fetch-range heads".
- `ForgedBlock` in `ProducerWiring.onForged` is too late. `ForgeLoop` appends,
  publishes the announce buffer, and offers the push sink before `onForged`.
  A parked peer can be served before the forge line exists, and locli then
  records the announce as an unexpected first event.
- A `MsgBlock` accepted by `collectBatch` is not a completed fetch. Identity
  is checked after the batch returns. The first fetch timestamp sticks, so a
  line emitted on unverified bytes cannot be corrected by a retry.
- `ExecReport.chunkBlocks()` is not "what we committed". An already-on-chain
  `SWITCHED` reports zeros while `committedHeaders` returns the whole branch.
  A rejected adopt can leave a committed prefix. A deep reanchor swaps the
  report out from under the chunk calculation.
- `NodeFollower` still has no locli adoption event. Adding
  `DownloadedHeader` there does not create a valid peer sample.
- `onServedForward` does not cross the production wrappers.
  `LoggingChainReader` handles it itself and does not call the delegate.
  `LocalChainSyncServer` shares `ChainSyncResponder`, so a base-reader emit
  would count N2C clients as network peers. BlockFetch servers are
  constructed in `N2nResponders` and `RelayServer`, not only under node-app.

Also accepted, and folded in below: production multi-pool suppression is
real but `onForged` is deferred, so the forge line has to be emitted inside
`forgeSlot`; cache-hit leadership sets `led` without `BlockForge.isLeader`;
fork switches are `SwitchedToAFork`, which locli does not treat as adoption;
`chainLengthDelta` is not in the DNormal tracer (locli defaults a missing
key to 1); completion `size` is the header estimate, not the received
length; header-update `tip` is an object; `Processed` must alternate with
`Collected` per thread, not merely share a thread id; follower mempool
prunes are removal events too.

A second `gpt-6-astra` pass over the checklist
(`2026-11-04-locli-trace-events-todo.md`) added four seams this narrative
had left easy to miss:

- A client `SendFetchRequest` or `CompletedBlockFetch` for a hash this node
  already forged replaces the forger record (`BPEUnexpectedForForger`) and
  the chain rebuild then reports `No forger for hash`. `NodeFollower`
  fetches before it notices the block is already stored. Suppress the locli
  line. Do not suppress `DownloadedHeader` for that hash: locli ignores a
  notice when a record already exists.
- A retained prefix after rejection is committed inside the executor and
  the multi-peer caller only emits on `SWITCHED`. The trusted deep switch
  returns the outcome and drops the deep report; the later emit must not
  read the shallow report.
- Rollback `revalidate` drops txs, and `reAdmitDrainedAbove` puts them back
  through `store`, which does not notify the admit observer. The re-admit
  is an `AddedTx`. A capacity eviction that already ends in that observer's
  `AddedTx` does not need a second count line.
- The I2 latch returns before `addBlockTimed`. `ForgeLoop`'s plain-RB
  decline is `FORGE_VETO` but it is not the forgeable gate.

## What locli does with a hole

Sources: `bench/locli` `BlockProp.hs`, `API/Types.hs`
(`isValidBlockObservation`), `MachPerf.hs`, `Unlog/LogObject.hs`.

Hard crash (`handleMiss`) on the forger, per forged block:

| Hole | Crash text |
|---|---|
| No `Forge.Loop.StartLeadershipCheck` before the forge | `Δt Started` |
| No `Forge.Loop.NodeIsLeader` before the forge | `Δt Leading` |
| No `Forge.Loop.ForgedBlock` | `No forger for hash` |
| No adoption carrying `blockSize` on the forger host | `Size` |

Silent lie. `bfAnnounced`, `bfAnnouncedCum`, `bfSending`, and `bfAdopted`
use `<|> (if True then SJust 0.01 else SNothing)`. A missing announce, send,
or forger-adoption becomes 10 ms and enters the CDF.

Peer CDFs (`observerCDF`) keep an observation only when
`isValidBlockObservation` passes: no critical phase errors, and
`boChainDelta == 1`. Notice, request, and fetch must all be present or the
observation is not built. A missing adopt is a critical error, so it also
fails the filter. Announce and send are soft errors and do not, by
themselves, drop the sample.

`SendFetchRequest` is attributed to its `head` hash only, and its `length`
does `boeChainDelta = length max existing`. A length above 1 records the
request and then excludes that head from every peer phase CDF. Upstream
does the same. Do not split one wire range into fake length-1 requests to
populate the report.

Propagation is a separate map (`adoptionMap` over every hash's adopt time).
It does not use the request/fetch filter. A tip-only adoption and a
per-block adoption cover different hashes there. Fetch head and committed
tip are not the same thing: the executor can shorten a chunk after the
fetch.

`ChainSync.ServerHeader.Update` is an announce only for an add-block whose
`risingEdge` is not false and whose `blockingRead` is not false. A rollback
is dropped. `addBlock` must be a string; locli takes the first 64 characters.
`tip` is ignored by this parser. DNormal `tip` is still an object
`{slot, block, blockNo}`, not a `hash@slot` string.

`Forge.Loop.AdoptedBlock` and `ChainDB.AddBlockEvent.AddedToCurrentChain`
are both `LOBlockAddedToCurrentChain`. The first sets the adoption time and
the delta. A later event fills forger `blockSize` only while size is still
missing. Once time and size are both set, a later event is ignored.
`SwitchedToAFork` is not that event. locli does not map it, so a fork
switch does not become an adoption. Labeling a bean reorg
`AddedToCurrentChain` would make locli adopt a transition cardano-node's
log does not.

DNormal `AddedToCurrentChain` does not carry `chainLengthDelta`. locli
defaults a missing key to 1. Writing the key is an adapter schema, not
DNormal. This plan omits it. The request `length` is the fragment length
locli already uses, and it is what excludes multi-block heads. Writing
`chainLengthDelta: 1` on a longer switch would be a fake field. Writing the
real chunk length would exclude samples whose request length was 1 and
whose DNormal adoption contributes the default 1.

MachPerf pairs `Collected` with `Processed` by envelope `thread`. One
timestamp is stored per thread. A second `Collected` overwrites it.
`Processed` consumes it. An unmatched `Processed` adds 1.0 s. The emitter
javadoc that says locli ignores `thread` is wrong for MachPerf.

MachViews are per input file. Duplicate `host` values collide in the host
statistics. The workbench loader also overwrites the envelope host with the
manifest host. Both the env override and the manifest name have to be the
same unique node id.

## Already emitted, and what is wrong with it

| Line | Site | Change |
|---|---|---|
| `Forge.Loop.ForgedBlock` | `ProducerWiring.onForged` | Move it. See §1. Delete this call so locli does not see a second forge (`BPEDuplicateForge`). |
| `ChainSync.Client.DownloadedHeader` | `MultiPeerFollower` on accepted extend | Keep. Peer `connectionId` stays the remote endpoint. Do not invent a local address. `NodeFollower` does not emit it yet. |
| `Forge.Loop.AdoptedBlock` | `observeAdoptedHeaderFormat` | Remove. It stamps the chunk tip with `bodySize()` and it does not know whether the transition was an extension, a fork, or a no-op. |
| `TxSubmission.TxInbound.Collected` | `MempoolTxConsumer.receive` | Keep at entry. `Processed` has to follow on this same thread, once, after the verdict. |
| `Mempool.AddedTx` / `RejectedTx` | admit observer | Keep. Locli ignores the `tx` object shape. Bean's string id is not DNormal's tx object; say so, do not "fix" it by inventing the object. |
| `Resources` | daemon | Keep. Not a BlockProp input. |

`network-protocols` and `consensus` do not depend on
`node-observability-api`. They take a no-op listener. `node-app` installs
the listener that builds the `TraceEvent`. Every emit goes through
`LocliTraceHookup.emit(Supplier)` unless the line needs a captured instant,
in which case the emitter grows `emitAt(event, Instant)` and the supplier
still runs inside the install guard. A throw in the supplier is swallowed.
The emitter stamps `at` after taking its monitor, so tests assert causal
order in the file, not that four wall-clock samples differed.

## Events to add

### 1. Forge clock and the forge line — inside `forgeSlot`

`ForgeService.tick` only sees `Optional<Forged>` after `forgeSlot` returns.
Emitting `NodeIsLeader` there collapses `Δt Forged`. The production
multi-pool driver (`produceAllForLocalSlot`, `produceScheduledForLocalSlot`)
collects forges and calls `onForged` later, and it suppresses later pools
after the first successful forge. The public `produceAll` helper does not.
The locli lines therefore come from the common path inside `forgeSlot`,
which both ordinary forging and `appendPrepared` use, before
`announceBuffer.publish` and before `blockPushSink.offer`.

Listener, consensus-local, default no-op, installed once from
`ProducerWiring`. Cache-hit leadership sets `led = true` without calling
`BlockForge.isLeader`. The decided-callback sits on that common result, not
only on the live lottery call.

Order for one pool, one slot, on the forge thread:

1. `leadershipCheckStarted(slot)` at entry, before the VRF or the cache hit.
2. `leadershipDecided(slot, leader)` when `led` is known, before KES, the
   forgeable gate, and the body supplier. `false` is emitted. locli does not
   move `mvLeading` for it. It is a real verdict, not a CDF input.
3. When a block object exists (hash, slot, block number, previous hash,
   header bytes), `blockForged(...)` immediately, before `chainDb.addBlock`.
   This is the locli `ForgedBlock`. It happens even if the append then
   refuses the block.
4. If `addBlockTimed` returns false (`TIP_MOVED`, or the I2 latch):
   `blockRefused(slot)` and return. That is `DidntAdoptBlock`. No announce
   is published on this path. Do not emit `DidntAdoptBlock` for a slot that
   never built a block.
5. If `addBlockTimed` returns true: `blockAdopted(...)` with the header
   estimate, then the existing announce-buffer publish and push offer.

A leader slot that skips before a block exists (KES, mempool gate) emits
start + `NodeIsLeader` and, if the skip has a reason string already,
`NodeCannotForge` with that string. It does not emit `DidntAdoptBlock`.
Bean reasons stay bean reasons. Do not map them onto Haskell `CannotForge`
constructors. `NodeCannotForge` is not a BlockProp input.

Slots `ForgeService` leaped are not evaluated. Emit nothing for them.

JSON, matching `Consensus.hs` `forMachine` for these constructors. The
current bean factory always writes `utxoSize` and `chainDensity` on the
leadership check. Haskell's `TraceStartLeadershipCheck` does not. MachPerf
treats positive values as overrides of `LedgerMetrics`. The seam emits the
slot-only object:

```
ns Forge.Loop.StartLeadershipCheck
data { "kind": "TraceStartLeadershipCheck", "slot": <long> }

ns Forge.Loop.NodeIsLeader | Forge.Loop.NodeNotLeader
data { "kind": "TraceNodeIsLeader" | "TraceNodeNotLeader", "slot": <long> }

ns Forge.Loop.ForgedBlock
data { "kind": "TraceForgedBlock", "slot", "block", "blockNo", "blockPrev" }

ns Forge.Loop.AdoptedBlock
data { "kind": "TraceAdoptedBlock", "slot", "blockHash", "blockSize" }

ns Forge.Loop.DidntAdoptBlock
data { "kind": "TraceDidntAdoptBlock", "slot": <long> }
```

`blockSize` is `estimateBlockSize(header)` in bytes, ported and pinned with
one Haskell vector. `bodySize()` is the wrong field. `txIds` stays omitted
(DDetailed only). `blockPrev` for a genesis child is `GenesisHash`, which
the forge line already uses.

Do not emit `LedgerState`, `LedgerView`, `ForgeTickedLedgerState`,
`BlockContext`, or `ForgingMempoolSnapshot`. Those stages do not run.
locli's fallbacks then define:

- `Δt Leading` = lottery-yes minus check-start. On a cache hit the check
  start and the decision are the two listener calls around the hit, so the
  delta is the cache lookup, not a VRF.
- `Δt Forged` = `ForgedBlock` minus lottery-yes, which includes KES, tip
  read, body build, and signing. Haskell's figure is mempool-snapshot to
  forged.

Those CDFs are not comparable to cardano-node. Say so in
`wb-substitution-comparability.md`. Do not emit empty stage events.

Do not also emit `AddedToCurrentChain` for the self-forged hash on the
forger host. `AdoptedBlock` carries the size, and delta 1 is the truth for
one appended block. A later follow-back of the same hash must not emit a
second adoption once size is set; locli would ignore it, but only if size
was present. The forger event is the one that carries size, and it happens
at the append, before follow-back.

### 2. Follower and single-peer adoption — the transition that committed

One factory call per actual chain-store extension. Not per
`observeAdoptedHeaderFormat` invocation, and not from `chunkBlocks()` alone.

The site reads the transition the executor committed:

- No-op (already on chain, nothing appended): emit nothing.
- Forward extension: one `AddedToCurrentChain` for the new tip.

```
ns ChainDB.AddBlockEvent.AddedToCurrentChain
data {
  "kind": "AddedToCurrentChain",
  "newtip": "<64-hex>@<slot>"
}
```

No `chainLengthDelta`. No `newSuffixSelectView`. A synthetic
`PraosTiebreakerView` would be a lie, and locli does not read it.

- Fork switch: `SwitchedToAFork`, kind
  `TraceAddBlockEvent.SwitchedToAFork`, `newtip` the same string. locli
  will not treat it as adoption. That is the upstream mapping. Do not
  relabel it `AddedToCurrentChain` to fill the peer CDF.

`newtip` is 64 hex characters, then `@`, then the slot. An object or a
short hash will not parse to the block.

This covers `MultiPeerFollower` and `NodeFollower`. Single-peer normal
extend and the successful fork path both persist a block today and only
emit JFR. The locli line is the extension or the reorg, with the same
no-op suppression. A retained prefix after a later block's rejection emits
for the prefix tip that was actually appended, not for the rejected tip and
not for the attempted chunk count.

Propagation therefore sees each committed tip. It does not see intermediate
hashes of a multi-block chunk. That is a coverage limit, stated here. Do
not invent per-block adoptions to fill it unless the store actually
committed those blocks as successive tips. If the executor commits them one
by one, emit one extension event per committed tip, in order. If it commits
a chunk as one switch, one event for the new tip is the truthful count.

### 3. Block fetch

`BlockFetchClient.fetchRange` sends one `MsgRequestRange` and then reads a
batch. Listener, default no-op:

- `requested(from, to)` immediately after `channel.send` of the range.
- The client returns each block's arrival `Instant` and byte length beside
  the bytes. It does not emit a completion.
- `rejected()` on `MsgNoBlocks`.
- `batchStarted()` / `batchCompleted()` on `StartBatch` / `BatchDone`.
  Diagnostic only. Not BlockProp phases.

The caller (`NodeFollower.flushBatch`, `MultiPeerFollower.branchBuilderFor`)
verifies each body against its header, as it already does. A completion
line is emitted only after that check passes, for that index:

```
ns BlockFetch.Client.CompletedBlockFetch
data {
  "kind": "CompletedBlockFetch",
  "block": "<header hash hex>",
  "delay": <seconds from slot start to arrival>,
  "size": <estimateBlockSize(header)>,
  "peer": { "connectionId": "<remote endpoint>" }
}
```

Envelope `at` is the post-check emit, which is locli's fetch timestamp.
Upstream reports completion after the point and body checks, and puts the
receive-to-slot delay in `delay`. `size` is the header estimate
(`blockFetchSize` / `estimateBlockSize`), not the received length. locli's
BlockProp parser reads `block` and uses `at`; `delay` and `size` are still
the DNormal fields.

A wrong hash, a body mismatch, a short batch, or a retry that has not yet
passed emits no `CompletedBlockFetch`. The passing attempt emits one. The
first success sticks in locli, so a failure must not have emitted.

`SendFetchRequest`, once per `requested()`:

```
ns BlockFetch.Client.SendFetchRequest
data {
  "kind": "SendFetchRequest",
  "head": "<hex of the LAST header hash>",
  "length": <last.blockNo - first.blockNo + 1>,
  "peer": { "connectionId": "<remote>" }
}
```

`head` is the fragment head (newest). `length` is the upstream
`fragmentLength'` formula. Header count equals it only when block numbers
are contiguous. These batches are contiguous Praos/Conway/Dijkstra headers.
Assert that, and use the formula. Byron EBBs are not a bean batch. Do not
emit this from the per-block JFR `bean.block.Requested` loop.

`FromGenesisSync` uses the same client. Emit hash-keyed lines only when the
sync still has the header list in order and runs the same body check.
Otherwise emit no hash line.

### 4. Block send — N2N only, sending-started

Upstream's server tracer runs before `SendMsgBlock` returns. locli calls
the phase "Sending started". Emit immediately before `channel.send` of the
block, not after the write returns. Document that choice. One line per
block handed to the mux. No line for `MsgNoBlocks`, a cap refusal, or a
point preflight dropped.

```
ns BlockFetch.Server.SendBlock
data {
  "kind": "BlockFetchServer",
  "block": "<point hash hex, or GenesisHash>",
  "peer": { "connectionId": "<server peer label>" }
}
```

Install the listener on both constructors: `node-diffusion` `N2nResponders`
and `network-protocols` `RelayServer`. Do not install it on an N2C server.

### 5. Header announce — N2N only, through the wrappers

`ChainSyncResponder.handleNext` calls `onServedForward` after a successful
`MsgRollForward`, on both the parked path and the immediate `nextHeader`
path. Extend the callback with the blocking flag, and forward that flag
through every wrapper that implements the method today:

- `LoggingChainReader` (it currently does not call the delegate; the locli
  emit belongs here, next to `diffusion.onAnnounce`, only when this reader
  is the N2N serve path).
- `ConsumerTrackingChainReader`, `ParkedAtTipReader`, and the
  `InboundN2nListener` adapter, so a flag added on the responder is not
  dropped on the way.

`blocking = true` only when the header came from `awaitNextHeader` after
`AwaitReply`. Immediate `nextHeader` is `blocking = false`. locli drops the
false flag. Catch-up must not be marked true.

```
ns ChainSync.ServerHeader.Update
data {
  "kind": "ChainSyncServer.Update",
  "addBlock": "<64-hex>@<slot>",
  "blockingRead": true|false,
  "tip": { "slot": <long>, "block": "<hex or genesis>", "blockNo": <long> }
}
```

Omit `risingEdge`. Absent is the edge locli keeps. Do not emit a second,
earlier, invented rising edge. The timestamp is send-started (immediately
before `channel.send` of the roll-forward), consistent with the block-send
edge. Upstream's rising edge is before encode. The remaining skew is encode
plus the time from the trace call to the bytes leaving. Record that in the
comparability note.

No announce for `MsgRollBackward`. No announce from
`LocalChainSyncServer`.

`ForgedBlock` is emitted before announce publish (§1), so a parked peer
served from the buffer still sees forge first in the forger's own file.
The follower's file has no forge line for that hash. That is correct: the
forger's file is the forger MachView.

### 6. Tx inbound — one pair per outcome

On the receive thread, for one `receive` call:

1. `Collected` with `count: 1` at entry (already there).
2. Exactly one `Processed` after the admit verdict or the cap decision,
   `accepted + rejected = 1`, same thread.

```
ns TxSubmission.TxInbound.Processed
data { "kind": "Processed", "peer": {}, "accepted": 0|1, "rejected": 0|1 }
```

A shed-before-admit is `rejected: 1`. A fatal admission failure that
produces no verdict emits no `Processed` and must not invent one. A second
`Collected` before `Processed` is a bug: MachPerf would keep only the later
timestamp. Tests cover consecutive receives, two threads, a reject, and a
cap shed.

`Mempool.RemoveTxs` after each real removal batch, with `mempoolSize` the
post-removal `numTxs` and `bytes`. Sites: the forge drain, capacity eviction
where a single choke already exists, and `MempoolPruneBlockSink`'s immediate
and batched follower prunes. A rejection is already `RejectedTx` and is not
a removal. Do not add a lock to create a choke. locli reads
`mempoolSize.numTxs` only. Without a follower prune line, MachPerf keeps the
previous count into later slots.

### 7. LedgerMetrics — only with both real numbers

Emit only when the live ledger can supply `ledgerTableSize` and the chain
fragment can supply `fragmentChainDensity`, under those definitions.
`delegMapSize` is in the Haskell object and locli ignores it. Omit it until
bean has the same number. Until both required numbers exist, emit nothing.

MachPerf overwrites the current timeline head on each `LedgerMetrics`. A new
slot starts those fields at 0. A synthetic gap slot inherits. A guessed
density still overwrites the head it lands on. Do not guess.

### 8. Host identity

The shim exports `TRACE_DISPATCHER_LOGGING_HOSTNAME` to a distinct node id
whenever it sets `BEAN_LOCLI_TRACE`. A workbench manifest that names the
logs must use those same ids. Separate files are necessary and not
sufficient: host statistics merge equal hosts, and the loader replaces the
envelope host from the manifest.

## What this plan does not emit

- Haskell forge stages bean does not run, including as empty objects.
- A `PraosTiebreakerView`, or `chainLengthDelta`, on `AddedToCurrentChain`.
- `AddedToCurrentChain` for a fork switch or a no-op.
- One `SendFetchRequest` per block, or a length of 1 that the range is not.
- `CompletedBlockFetch` on unverified bytes, or at batch return for the
  whole range.
- Catch-up announces marked blocking, an N2C announce or send, or a fake
  rising edge.
- `DidntAdoptBlock` for a slot that never built a block.
- JFR `bean.block.*` copied under locli namespaces.
- Leios fetch or EB announce under Praos BlockFetch or ChainSync names.
- A peer id on `Collected` that `receive` does not have.
- A `Processed` for an admission failure that has no verdict.

## Tests

- One leader slot on the forge thread, trace forced on: start, is-leader,
  forged, adopted, in that order, and the forged line is before
  `announceBuffer.publish`. A cache-hit leader takes the same callbacks.
  A non-leader slot is start + not-leader. A leaped slot is silence.
  `TIP_MOVED` after a built block is forged + `DidntAdoptBlock` and no
  adopt, and nothing is published. `AdoptedBlock.blockSize` matches the
  Haskell estimate vector.
- Consolidated producer (`produceAllForLocalSlot`): the winning pool's
  forged line is not preceded by a later pool's `StartLeadershipCheck`.
  A test that only calls the listener in order, without the production
  driver, does not count for this.
- Follower: a real one-block extension emits one `AddedToCurrentChain` and
  no `AdoptedBlock`. An already-on-chain no-op emits nothing. A fork switch
  emits `SwitchedToAFork` and not `AddedToCurrentChain`. A rejected adopt
  that kept a prefix emits the prefix tip only. Single-peer extend and
  single-peer reorg do the same.
- `BlockFetchClient`: `requested` once per send; arrival instants are per
  `MsgBlock`; `NoBlocks` is `rejected` and zero completions. The translator
  emits one `SendFetchRequest` (`head` = last hash, `length` = blockNo
  span) and a `CompletedBlockFetch` only for indexes whose body check
  passed. Wrong hash, bad body, short batch, and a failed-then-successful
  retry emit one completion, for the success.
- A two-block range is present as a raw observation on the head and is
  excluded by `boChainDelta == 1`. A one-block range is eligible. The test
  does not assert that multi-block heads appear in the peer CDF.
- Server: one `SendBlock` per `channel.send`, none for `MsgNoBlocks`, and
  neither N2C path emits one. The callback runs before the send.
- Responder plus `LoggingChainReader`: parked N2N serve emits
  `blockingRead: true`; immediate `nextHeader` emits false; rollback emits
  nothing; N2C emits nothing; a wrapper that forgets to forward the flag
  fails the test.
- `receive`: `Collected` then one `Processed` on that thread,
  `accepted + rejected = 1`. Consecutive receives do not nest. Two threads
  do not share a pair. Cap shed is `rejected: 1`. A thrown admit emits no
  `Processed`.
- Trace off: listeners stay no-op.

Locli smoke, not a benchmark. Two jsonl files, distinct manifest hosts, a
few blocks, BlockProp on the pair. Pass means: no `missing:` crash; forger
size is the estimate; forge's envelope `at` is before that block's announce
and send; announce and send deltas for a served block are not the constant
0.01; a one-block fetch is an eligible peer sample; a multi-block fetch's
head is not. A full profile report remains the later `wb analyse` step.

## Files

- `consensus/.../ForgeLoop.java` — listener at check, decision, forged
  (before append), adopted or refused (before announce publish). Both the
  live lottery and the cache-hit path.
- `node-app/.../ProducerWiring.java` — install the listener. Remove the
  locli forge emit from `onForged`.
- `node-app/.../forge/ProducerService.java` — test the production
  suppression; do not depend on `onForged` for locli order.
- `node-app/.../MultiPeerFollower.java` and `NodeFollower.java` — adoption
  from the committed transition; `DownloadedHeader` on the single-peer
  accepted header; fetch translation after the body check.
- `node-app/.../ChainDbReorgExecutor.java` — the transition the emit reads
  (tip actually appended, extension versus fork versus no-op). No new
  policy in the executor beyond exposing that fact if it is not already
  on `ExecReport`.
- `network-protocols/.../blockfetch/BlockFetchClient.java` — request
  callback and per-block arrival times. No completion emit.
- `network-protocols/.../blockfetch/BlockFetchServer.java` — sending-started
  callback. Wired from `N2nResponders` and `RelayServer` for N2N only.
- `network-protocols/.../chainsync/ChainSyncResponder.java`,
  `ChainReader`, `LoggingChainReader`, `ConsumerTrackingChainReader`,
  `ParkedAtTipReader` — blocking flag, forwarded, N2N announce only.
- `node-app/.../relay/MempoolTxConsumer.java` and
  `MempoolPruneBlockSink.java` — the `Processed` pair and removal batches.
- `node-observability-api/.../trace/TraceEvents.java` — slot-only
  leadership check; `AddedToCurrentChain` without select view or
  `chainLengthDelta`; `SwitchedToAFork`; `ServerHeader.Update` with a tip
  object. `LocliTraceEmitter` javadoc corrected for MachPerf's use of
  `thread`. `emitAt` only if a line's envelope time is not "now".
- `scripts/cardano-node-compat/cardano-node.sh` — per-node
  `TRACE_DISPATCHER_LOGGING_HOSTNAME`, matching the manifest id.
- `lode/runbooks/wb-substitution-comparability.md` — forge-stage deltas
  including the cache hit, announce and send edges, header-estimate size,
  blocking-only announce, multi-block fetches excluded from peer CDFs,
  fork switches invisible to locli adoption.
