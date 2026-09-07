# Adversarial sweep — consensus and network

**Question asked here:** not "what would a reimplementer get wrong?" (that is the 857-finding
catalogue) but **"what would an attacker send?"** Everything below is reachable by a peer that
speaks the protocols correctly enough to be accepted, or that deliberately does not.

Companion to `conformance/catalogue/09..13`. Where a finding sharpens an existing catalogue
entry, the ID is named. Where it is new, `NONE`.

---

## Source provenance — read this before trusting any constant

Three trees were read. **Two of them are behind what `cardano-node` master actually pins.**

| Tree | What was read | Version | What cardano-node pins |
|---|---|---|---|
| network | `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76` | `ouroboros-network` **1.1.0.0** + 24 unreleased `changelog.d` fragments dated to 2026-06-26; `network-mux` 0.10.1.0; `cardano-diffusion` 1.0.0.0 | `ouroboros-network:{...} ^>= 1.2` (`cardano-node/cardano-node.cabal:180`), from CHaP at `index-state: cardano-haskell-packages 2026-08-25T16:32:51Z` |
| consensus | `/Users/angerman/Projects/iohk/ouroboros-consensus` @ `0ce94ef215312633d44d049ea1a7e30eb4b3deb6` (2026-09-01) | `ouroboros-consensus` **4.0.0.0** | `ouroboros-consensus:{...} ^>= 4.1` (`cardano-node/cardano-node.cabal:179`) |
| node | `/Users/angerman/Projects/iohk/cardano-node` @ `a38eac60b` | — | — |

**Consequence:** every numeric constant below is "as of ouroboros-network 1.1.0.0 + dev
fragments" or "as of ouroboros-consensus 4.0.0.0". None of them has been confirmed against the
1.2 / 4.1 series. The findings whose *shape* is version-independent (partial functions,
unsigned-arithmetic overflow, missing bounds, the chain-order relation) are much more durable
than the findings that turn on a specific number. Each finding says which it is.

Additionally: the store tree contains `ObjectDiffusion` / Peras mini-protocols and a
`cardano-diffusion` package split that do **not** exist in the 1.2 line as shipped; those were
read but are out of scope here.

---

## The single most important configuration fact

`cardano-node`'s shipped mainnet configuration sets `"ConsensusMode": "PraosMode"`
(`cardano-node/configuration/cardano/mainnet-config.json:8`,
`cardano-node/configuration/cardano/mainnet-config.yaml:69`). That routes through
`POM.hs:907-912` to `mkGenesisConfig Nothing`, which is:

```haskell
mkGenesisConfig Nothing =
  -- disable Genesis
  GenesisConfig
    { gcBlockFetchConfig = GenesisBlockFetchConfiguration { gbfcGracePeriod = 0 }
    , gcChainSyncLoPBucketConfig = ChainSyncLoPBucketDisabled
    , gcCSJConfig = CSJDisabled
    , gcLoEAndGDDConfig = LoEAndGDDDisabled
    , gcHistoricityCutoff = Nothing
    }
```
`ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Node/Genesis.hs:108-120`

So on a default mainnet node **the Limit on Patience, ChainSync Jumping, the Limit on
Eagerness / Genesis Density Disconnect, the historicity cutoff, and the BlockFetch starvation
grace period are all off.** A reimplementer who reads the Genesis papers and implements the LoP
bucket as *the* defence against a slow ChainSync server will have built a defence the reference
node does not run, and will not have built the ones it does (the network-layer per-state
timeouts). This colours ADV-N-10, ADV-N-11, ADV-N-12 and ADV-N-18 below.

---

# Findings

## Divergence

### ADV-N-01: Chain selection is a fold over *arrival order* of a non-transitive relation; an attacker who controls delivery order picks which of two honest nodes lands on which chain
- **Severity**: CONSENSUS-CRITICAL
- **Deviation**: MUST-INHERIT — selection is the acceptance set at this altitude: fold
  `preferCandidate` over arrival events rather than taking a maximum over a set, and
  reproduce the non-transitive `RestrictedVRFTiebreaker 5` exactly.
- **Threat class**: DIVERGENCE
- **Reachable from**: ChainSync + BlockFetch. The attacker needs one elected slot triple (three
  valid blocks at the same block number, pairwise different issuers, slots spread so that the
  outer pair is more than 5 slots apart) and two victim nodes to which it delivers those blocks
  in different orders. No invalid data is sent; nothing is punished.
- **Behaviour**: `preferCandidate` for Conway uses `RestrictedVRFTiebreaker 5`
  (`ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Config.hs:86-93`),
  which arms the VRF comparison only when `slotDist v1 v2 <= maxDist`
  (`ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos/Common.hs:158-164`)
  and is *documented* to be non-transitive. `ChainSel` only ever considers candidates that
  contain the newly arrived block, and only those preferable to the **current** selection:
- **Naive-implementation trap**: a Java implementation that keeps all known candidates and picks
  `max` under a comparator (or worse, `Collections.sort` with that comparator — which is not a
  valid total order and will throw `IllegalArgumentException: Comparison method violates its
  general contract!` from TimSort) will not reproduce the Haskell result and will diverge on
  exactly the inputs an attacker constructs. The reference behaviour is a *fold over arrival
  events*, not a maximum over a set.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos/Common.hs:213-228`
  ```haskell
  -- === Non-transitivity of 'RestrictedVRFTiebreaker'
  -- When using @cfg = 'RestrictedVRFTiebreaker' maxDist@, the chain order is not
  -- transitive. As an example, suppose @maxDist = 5@ ...
  -- |      | a | b | c |
  -- | Slot | 0 | 3 | 6 |
  -- | VRF  | 3 | 2 | 1 |
  -- Then we have @'preferCandidate' cfg a b@ and @'preferCandidate' b c@, but
  -- __not__ @'preferCandidate' a c@ (despite @a < c@).
  ```
  and `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/ChainSel.hs:772-777`
  ```haskell
  pure
    [ (chain, reason)
    | chain <- fragments
    , -- Only keep candidates preferable to the current chain.
    ShouldSwitch reason <- [preferAnchoredCandidate bcfg weights curChain $ Diff.getSuffix chain]
    ]
  ```
- **Consequence if wrong**: two implementations on the same block set select different chains
  and each treats the other's blocks as a fork. Sustained, this is a network split with no
  invalid data anywhere. This is the highest-value finding in this sweep.
- **Test vector**: parent `P` at block number `n`, three children all at `n+1`, pairwise
  different pool issuers, equal opcert issue numbers: `a` (slot 100, tiebreak VRF 3), `b` (slot
  103, VRF 2), `c` (slot 106, VRF 1). Feed node A `a, b, c` — A must select `c`. Feed node B
  `a, c, b` — B must select `b` (at the `c` step, `slotDist(100,106) = 6 > 5`, the VRF is not
  armed, issuers differ so the issue-number tiebreaker is not armed either, so
  `ShouldNotSwitch EQ` and `c` is stored but not selected; the later `b` step only considers
  candidates through `b`). Both nodes hold `{P,a,b,c}`.
- **Existing catalogue entry**: sharpens SEL-07 and SEL-58 — those state that the order is
  non-transitive and that candidates are validated in `Ord` order. Neither states that the
  *node-level* selection is therefore a function of arrival order.
- **Already bounded by**: NONE. There is no hash tiebreak of last resort — `comparePraos`
  bottoms out at `ShouldNotSwitch EQ` (`Praos/Common.hs:141,147,150`) and the incumbent wins.

### ADV-N-02: Restart is not a fixed point of chain selection — a node can silently switch chains on restart with no new blocks
- **Severity**: CONSENSUS-CRITICAL
- **Deviation**: MUST-INHERIT — startup runs a *different* comparison (`Ord`, unrestricted)
  from steady state, and the chain a node holds after a restart is chain data; neither
  re-running normal selection nor restoring a persisted tip reproduces it.
- **Threat class**: DIVERGENCE
- **Reachable from**: the same construction as ADV-N-01, plus any node restart (operator
  action, crash, OOM kill — several of which an attacker can also provoke, see ADV-N-06).
- **Behaviour**: `initialChainSelection` rebuilds *all* maximal candidates from the VolatileDB
  against an **empty** current chain anchored at the immutable tip, so every candidate passes
  the `preferAnchoredCandidate` filter vacuously and the winner is decided by the `Ord`
  instance. `Ord (PraosTiebreakerView c)` hard-codes `UnrestrictedVRFTiebreaker`, i.e. the
  *total, transitive* comparison, not the configured restricted one.
- **Naive-implementation trap**: a Java implementation that re-runs its normal selection routine
  at startup (the obvious thing to do) will pick a different chain from the Haskell node, which
  runs a *different* comparison at startup than at steady state. Conversely, an implementation
  that persists "the selected chain" and restores it verbatim will also differ.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos/Common.hs:181-185`
  ```haskell
  instance Crypto c => Ord (PraosTiebreakerView c) where
    compare x y =
      case comparePraos UnrestrictedVRFTiebreaker x y of
        ShouldSwitch{} -> LT
        ShouldNotSwitch o -> o
  ```
- **Consequence if wrong**: node B in the ADV-N-01 vector, sitting on `b`, moves to `c` on the
  next restart with no new input. A reimplementation that does not reproduce this will disagree
  with the Haskell node after any restart in a contested window.
- **Test vector**: run the ADV-N-01 `a, c, b` sequence; assert the selection is `b`; restart;
  assert the selection is now `c`.
- **Existing catalogue entry**: NONE (SEL-03 notes that `Ord` and `preferCandidate` differ; it
  does not identify the restart path as the place where that difference decides the chain).
- **Already bounded by**: NONE.

### ADV-N-03: Within one `chainSelection` call the *sort key* and the *admission filter* are different relations
- **Severity**: VALIDITY
- **Deviation**: MUST-INHERIT — the admission filter (restricted) and the sort key
  (unrestricted) are two different relations and both decide which candidate is adopted; one
  comparator for both jobs selects a different chain.
- **Threat class**: DIVERGENCE
- **Reachable from**: any arrival that makes several candidates preferable at once — in
  particular the attacker delivering a fork's shared parent *after* its children.
- **Behaviour**: candidates are filtered by `preferCandidate curChain ·` (restricted,
  non-transitive) and then ordered by `compareChainDiffs`, which routes through
  `compareAnchoredFragments` → `compare` on `SelectView` → the `Ord` instance → *unrestricted*
  VRF. The first element of that sort that validates wins.
- **Naive-implementation trap**: an implementation that uses one comparator for both jobs (the
  natural design) will pick a different candidate in exactly the cases where the two disagree.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/ChainSel.hs:1137-1155`
  ```haskell
    $ go (sortCandidates (NE.toList chainDiffs))
   where
    sortCandidates = sortBy ((flip $ compareChainDiffs bcfg weights curChain) `on` fst)
    -- 1. Take the first candidate from the list of sorted candidates
    -- 2. Validate it
    go ((candidate, reason) : candidates0) = do
  ```
- **Consequence if wrong**: divergence in the same class as ADV-N-01, on a narrower input.
- **Test vector**: deliver `a`, `b`, `c` as in ADV-N-01 but with their shared parent `P`
  delivered last, so all three become candidates in one call; the required answer is `c`
  (unrestricted `Ord` max), even though a node that had already selected `a` would have refused
  `c`.
- **Existing catalogue entry**: sharpens SEL-03 / SEL-58.
- **Already bounded by**: NONE.

### ADV-N-04: Equivocated blocks are stored, never punished, and there is no equivocation detection at all
- **Severity**: VALIDITY
- **Deviation**: MUST-INHERIT — the sibling is a *valid* block the Haskell stores and can
  select, so the "obviously correct" anti-equivocation rule rejects blocks the network
  accepts; that is a self-inflicted eclipse, not a hardening.
- **Threat class**: DIVERGENCE / EXHAUSTION
- **Reachable from**: ChainSync `MsgRollForward` / `MsgRollBackward` from one peer, repeated:
  offer sibling header `B_1`, roll back one, offer `B_2`, … Every sibling is fetched by
  BlockFetch and written to the VolatileDB. The attacker must have been elected in the slot
  (it signs each header body with its own KES key), but *one* elected slot yields unboundedly
  many valid siblings.
- **Behaviour**: dedup is by block hash only; the second block at the same slot from the same
  issuer has a different body hash, so it is a different block, is stored, and chain selection
  runs on it. `InvalidBlockPunishment` fires only for *ledger-invalid* blocks. Grepping the
  consensus tree for `equivocat` hits only Peras certificates and votes, never headers or
  blocks. A zero-depth `MsgRollBackward` is explicitly never "historical", so it is free and
  unrate-limited (see ADV-N-26).
- **Naive-implementation trap**: an implementation that rejects a second block at the same
  (slot, issuer) — the "obviously correct" anti-equivocation rule — will refuse blocks the
  Haskell node accepts and stores, and will diverge on the fork that follows. This is a
  self-inflicted eclipse, not a hardening.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/ChainSel.hs:427-452`
  ```haskell
      | isMember (blockHash b) -> do
          lift $ traceWith addBlockTracer $ IgnoreBlockAlreadyInVolatileDB (blockRealPoint b)
      ...
      | otherwise -> do
          ... VolatileDB.putBlock cdbVolatileDB b
          chainSelectionForBlock cdb (BlockCache.singleton b) hdr blockPunish
  ```
- **Consequence if wrong**: two effects. (a) A strict implementation eclipses itself off the
  honest chain. (b) In the reference implementation, unbounded VolatileDB growth: siblings are
  only removed when the VolatileDB file containing them has *all* its blocks below the GC slot
  (`Storage/VolatileDB/Impl.hs:496-503`, `volMaxBlocksPerFile = 1000` at `:186`), so the
  attacker's window per elected slot is roughly the `k = 2160` block depth, ~12 h on mainnet.
- **Test vector**: from one peer, `MsgRollForward B_1`, `MsgRollBackward P`, `MsgRollForward
  B_2`, … for 10 000 distinct valid siblings of `P` at the same slot from the same issuer.
  Required: all 10 000 are accepted, fetched and stored; the connection is not dropped; the
  selection is whichever sibling arrived first (all compare `EQ`).
- **Existing catalogue entry**: NONE for equivocation. Storage side sharpens STO-17/STO-19.
- **Already bounded by**: VolatileDB GC by slot, and the ChainSync/BlockFetch throughput. In
  Genesis mode the LoP bucket also applies, but it is off by default (see the configuration
  note above).

---

## Exhaustion

### ADV-N-05: `MsgFindIntersect` has no bound on the number of points, and each miss can force a full ImmutableDB chunk-index load
- **Severity**: VALIDITY
- **Deviation**: MAY-HARDEN — a point-count cap changes no verdict, so bound it; but the
  honest client sends only ~18 fibonacci-spaced points while the reference serves up to
  ~1 670, so set the cap far above honest use (≥ 64) and refuse the over-long *message*
  rather than answering over a prefix — a truncated search returns a false
  `MsgIntersectNotFound` and eclipses an honest peer.
- **Threat class**: EXHAUSTION
- **Reachable from**: any peer that has completed the node-to-node handshake and opened the
  ChainSync *responder*. It sends `MsgFindIntersect` with a maximal point list of
  plausible-but-nonexistent `(slot, hash)` pairs, slots chosen ≤ our tip and spread across
  distinct ImmutableDB chunks. Repeat back to back; `StIdle` has no per-message rate limit.
- **Behaviour**: the consensus ChainSync server passes the list straight to
  `ChainDB.followerForward`, with an in-source `TODO`. `forward` runs `findM
  checkIfPointOnChain`; for a point outside the last-`k` in-memory fragment it calls
  `ImmutableDB.streamAfterPoint`, which reaches `getSlotInfo` → `Index.readOffset` →
  `getChunkInfo`. A cache miss runs `loadPastChunkInfo`, which reads **the entire primary index
  and the entire secondary index** for that chunk. The LRU holds `pastChunksToCache = 250`
  chunks (`Storage/ImmutableDB/Impl.hs:191`) out of ~7 400 on mainnet, so an attacker that
  rotates chunks misses essentially always.
- **Naive-implementation trap**: a Java implementation with a smaller or absent index cache, or
  one that memory-maps and parses per lookup, has the same amplification or worse. An
  implementation that *adds* a point-count cap risks refusing an honest client — but note the
  honest client sends ~18 fibonacci-spaced points
  (`MiniProtocol/ChainSync/Client.hs:1056-1061`, `mkOffsets` at `:2039`), so a cap of, say, 64
  is safe. That cap does not exist upstream.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Server.hs:157-165`
  ```haskell
    handleFindIntersect ::
      [Point blk] ->
      m (ServerStIntersect b (Point blk) (Tip blk) m ())
    handleFindIntersect points = do
      -- TODO guard number of points
      changed <- ChainDB.followerForward flr points
  ```
  and `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Impl/Index/Cache.hs:605-612`
  ```haskell
  loadPastChunkInfo hasFS chunkInfo chunk = do
    (primaryIndex, firstIsEBB) <- readPrimaryIndex (Proxy @blk) hasFS chunkInfo chunk
    entries <- readSecondaryIndex hasFS chunk firstIsEBB
  ```
- **Consequence if wrong**: the `StIdle` byte limit is `smallByteLimit = 0xffff`
  (`Protocol/ChainSync/Codec.hs:38-44`, `Protocol/Limits.hs:131-132`); a point is ~39 bytes, so
  ~1 670 points fit in one message. On mainnet a primary index for a 21 600-slot chunk is
  ~86 KB and the secondary index ~50 KB, so one 64 KB request can cost on the order of
  200 MB of disk read and parse. That is a >2 000× read amplification, per message, per
  connection, with up to 512 inbound connections. This is the strongest pure-exhaustion finding
  in the sweep and it costs the attacker nothing.
- **Test vector**: `MsgFindIntersect` with 1 670 points, slot `s_i = i * 21600 + 7` for
  `i = 0..1669`, hashes random. Required: `MsgIntersectNotFound`. Measure the I/O. Then repeat
  with `i` offset by 1 to defeat the cache.
- **Existing catalogue entry**: NONE. (NET-20 covers the *encoding* of the point list.)
- **Already bounded by**: only the 65 535-byte per-message limit and the ChainSync idle timeout
  (`defaultChainSyncIdleTimeout = ChainSyncIdleTimeout 3373` in
  `cardano-diffusion/lib/Cardano/Network/Diffusion/Configuration.hs`, overridable via
  `ChainSyncIdleTimeout` in the node config, `cardano-node/src/Cardano/Node/Run.hs:513`), which
  does not limit the *rate* of requests.

### ADV-N-06: An `FsError` raised in any peer-driven thread is classified `ShutdownNode` — file-descriptor exhaustion is therefore a node-kill primitive
- **Severity**: VALIDITY
- **Deviation**: MAY-HARDEN — error classification touches no verdict, so map a peer-thread
  `FsError` / `IOException` onto close-the-connection instead of the reference's node-fatal
  path; diverge here deliberately and trace it.
- **Threat class**: EXHAUSTION / CRASH
- **Reachable from**: opening inbound connections up to `acceptedConnectionsHardLimit = 512`
  and driving each into a state that holds ImmutableDB file handles (a ChainSync follower in
  `FollowerInImmutableDB`, a BlockFetch iterator mid-batch), so that the process hits its
  `RLIMIT_NOFILE`. Any subsequent `hOpen` in a peer thread raises `FsError`.
- **Behaviour**: the consensus rethrow policy treats **every** `FsError` as node-fatal, on the
  documented theory that storage failures require a restart with recovery. The connection
  handler then `throwTo`s the main thread.
- **Naive-implementation trap**: a Java implementation that maps `IOException` from a socket or
  a chunk file onto the same fatal path inherits the bug; one that maps it onto a
  close-the-connection path diverges from the Haskell node's *operational* behaviour but is
  strictly safer. Worth diverging here deliberately, and saying so.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Node/RethrowPolicy.hs:78`
  ```haskell
      <> mkRethrowPolicy (\_ctx (_ :: FsError) -> shutdownNode)
  ```
  with `ShutdownNode -> throwTo mainThreadId` at
  `.../ouroboros-network/framework/lib/Ouroboros/Network/ConnectionHandler.hs:300-306`. The
  accept loop has the same shape: `.../framework/lib/Ouroboros/Network/Server.hs:229-231`
  treats every accept error other than `ECONNABORTED` as fatal to the whole process, and
  `EMFILE` is in that bucket.
- **Consequence if wrong**: node termination, i.e. a remotely triggerable liveness failure for
  a block producer. The severity is contingent on the operator's `RLIMIT_NOFILE` relative to
  512 connections × (1 socket + iterator handles) + the LedgerDB's own handles, which is why
  this is VALIDITY and not CONSENSUS-CRITICAL.
- **Test vector**: set `RLIMIT_NOFILE` to 1024, open 512 inbound connections, drive each
  ChainSync follower to a point older than `k` so it holds an ImmutableDB iterator, then open
  one more. Required behaviour for a hardened implementation: the *connection* fails, the node
  survives.
- **Existing catalogue entry**: NONE.
- **Already bounded by**: `acceptedConnectionsHardLimit = 512` / soft 384 / delay 5 s
  (`ouroboros-network/lib/Ouroboros/Network/Diffusion/Configuration.hs:76-81`) — a bound on
  connections, not on descriptors. **UNVERIFIED** whether the descriptor budget is actually
  reachable at 512 connections on a stock deployment; measuring open fds at 512 established
  peers with followers past `k` would settle it.

### ADV-N-07: The BlockFetch client never enforces the expected block size, and the byte accounting uses a header field the peer chooses
- **Severity**: VALIDITY
- **Deviation**: MAY-HARDEN — refusing at `MsgBlock` receipt reaches the same outcome as the
  later exact-size envelope check, so bound the read by the header's declared size; do not
  invent a bound tighter than the one that check already enforces.
- **Threat class**: EXHAUSTION
- **Reachable from**: BlockFetch `MsgBlock`. The peer announces a header whose
  `hbBodySize` is small, and delivers a body up to the codec limit.
- **Behaviour**: acknowledged in-source as an open resource-consumption issue. The only bound
  on the delivered bytes is the `BFStreaming` byte limit of `largeByteLimit = 2 500 000` **per
  `MsgBlock`** (`Protocol/BlockFetch/Codec.hs:35-45`, `Protocol/Limits.hs:128-129`), while the
  in-flight budget (`inFlightBytesHighWatermark`, ≥ 393 216 bytes, derived per-peer from DeltaQ
  at `BlockFetch/DeltaQ.hs:116-138`) is debited by `estimateBlockSize`, i.e. by the header's
  declared `pHeaderBlockSize`. Under-declaring lets a peer be granted far more blocks per
  request than the watermark intends, and then send oversized bodies for each. The body *is*
  checked against the header hash (`blockMatchesHeader`,
  `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Block.hs:220-226`),
  but the *size* is not, and consensus' own `BlockSize` envelope check (`==`, exact — PRA-33)
  runs later, at ledger validation, after the bytes are on the heap and in the VolatileDB.
- **Naive-implementation trap**: a Java implementation that pre-allocates a buffer of
  `hbBodySize` and then reads until the message ends will either truncate silently or grow
  unboundedly. One that pre-allocates from the *mux* SDU length is bounded at 65 535 (see
  ADV-N-15); one that pre-allocates from the CBOR byte-string length prefix is bounded only by
  2 500 000 and only if it checks the running limit between chunks.
- **Evidence**: `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76/ouroboros-network/lib/Ouroboros/Network/BlockFetch/Client.hs:239-245`
  ```haskell
            (MsgBlock block, header:headers') -> ReceiverEffect $ do
              now <- getCurrentTime
              nowMono <- getMonotonicTime
              --TODO: consider how to enforce expected block size limit.
              -- They've lied and are sending us a massive amount of data.
              -- Resource consumption attack.
  ```
- **Consequence if wrong**: memory pressure proportional to (2.5 MB × number of concurrently
  streaming peers), and a permanently mis-scaled in-flight budget for that peer. That peer is
  eventually dropped when the block fails the exact-size envelope check at validation, so the
  steady-state cost is bounded; the transient is not.
- **Test vector**: announce a header with `hbBodySize = 1024`; deliver a 2 400 000-byte body
  whose body hash matches the header. Required: `blockMatchesHeader` passes at the network
  layer (this is not a protocol failure), and the block is rejected later at
  `BlockSizeTooLarge`/exact-size envelope validation. A hardened implementation should refuse
  at `MsgBlock` receipt instead.
- **Existing catalogue entry**: sharpens NET-26 (which gives the 2 500 000 limit) and PRA-33.
- **Already bounded by**: the 2 500 000-byte `BFStreaming` per-message limit; the tx-submission
  path has an analogous but *enforced* check (`const_MAX_TX_SIZE_DISCREPANCY = 32`), which is
  the contrast worth noting.

### ADV-N-08: BlockFetch byte and time limits are per *message*, so a batch can be drip-fed indefinitely while holding the only fetch slot
- **Severity**: VALIDITY
- **Deviation**: MAY-HARDEN — a batch-level deadline that rotates to another peer changes no
  verdict; applying the per-message 60 s / 2.5 MB limits to the *whole batch* is the wrong
  tightening, since it drops honest peers on slow links.
- **Threat class**: EXHAUSTION / ECLIPSE
- **Reachable from**: BlockFetch. Answer `MsgRequestRange` with `MsgStartBatch`, then send one
  `MsgBlock` every 59 s forever.
- **Behaviour**: `runDecoderWithLimit` restarts its byte accumulator at 0 for each message
  (`framework/lib/Ouroboros/Network/Driver/Limits.hs:295`), and the time limit is measured from
  *entering the state*, which `MsgBlock` re-enters. There is no cap on batch duration, batch
  byte total, or batch block count. Meanwhile `bfcMaxConcurrencyBulkSync = 1` and
  `bfcMaxConcurrencyDeadline = 1`
  (`cardano-diffusion/lib/Cardano/Network/Diffusion/Configuration.hs:85-95`), so exactly one
  peer is the active fetch source at a time.
- **Naive-implementation trap**: an implementation that applies the 60 s timeout to the whole
  batch will disconnect honest peers on a slow link during bulk sync; one that applies the
  2.5 MB limit to the whole batch will refuse legitimate multi-block batches. Both are
  self-inflicted eclipses. The correct reading is strictly per message.
- **Evidence**: `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/BlockFetch/Codec.hs:56-64`
  ```haskell
  timeLimitsBlockFetch = ProtocolTimeLimits stateToLimit
    where
      stateToLimit SingBFIdle      = waitForever
      stateToLimit SingBFBusy      = longWait
      stateToLimit SingBFStreaming = longWait
  ```
- **Consequence if wrong**: block fetching stalls. In Genesis mode the 10 s
  `gbfcGracePeriod` starvation check (`BlockFetch/Decision/Genesis.hs:277-292`) rotates away
  from the offender; **in Praos mode `gbfcGracePeriod = 0` and there is no equivalent**, so the
  only recovery is peer churn.
- **Test vector**: request a 100-block range; reply `MsgStartBatch`, then `MsgBlock` at t=59 s,
  118 s, 177 s… Required: the connection stays up (this is conformant) and — for a hardened
  implementation — a *batch-level* deadline exists and rotates to another peer.
- **Existing catalogue entry**: sharpens NET-26 and NET-44.
- **Already bounded by**: the per-message 60 s / 2.5 MB limits only.

### ADV-N-09: `MsgNoBlocks` is explicitly not policed — a peer can announce a chain and never deliver it, forever
- **Severity**: VALIDITY
- **Deviation**: MAY-HARDEN — bounding the retries against a peer that never delivers is
  free peer handling; treating `MsgNoBlocks` itself as a protocol violation is not, because
  an honest peer sends it whenever its chain forked after the announcement.
- **Threat class**: ECLIPSE
- **Reachable from**: ChainSync announces headers; every `MsgRequestRange` is answered
  `MsgNoBlocks`.
- **Behaviour**: the fetch client resets its in-flight accounting and returns to idle; the
  failure point is not recorded, so the decision logic (which reruns every
  `bfcDecisionLoopIntervalPraos = 0.01` s) may immediately choose the same peer and the same
  range again.
- **Naive-implementation trap**: an implementation that treats `MsgNoBlocks` as a protocol
  violation will disconnect honest peers whose chain forked between the ChainSync announcement
  and the fetch — the very case the comment describes. An implementation that copies the
  Haskell exactly inherits a potential busy loop.
- **Evidence**: `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76/ouroboros-network/lib/Ouroboros/Network/BlockFetch/Client.hs:206-214`
  ```haskell
          -- FIXME: For now we will not do the detailed error checking to check
          -- that the peer is not cheating us. Nor will we track these failure
          -- points to make sure we do not ask for extensions of this again.
          MsgNoBlocks   ->
            ReceiverEffect $ do
              -- Update our in-flight stats and our current status
              rejectedFetchBatch tracer blockFetchSize inflightlimits
                                 range headers stateVars
  ```
- **Consequence if wrong**: with `maxConcurrencyDeadline = 1`, one peer offering a strictly
  better chain (which requires it to hold an elected slot, or to relay an honest tip first) can
  keep us from fetching anything while never delivering. Recovery is by churn, not by protocol.
  For a peer that merely relays the honest tip fastest, `prioritisePeerChains` round-robins
  peers with the *same* head point (`transpose ∘ groupBy` at `Decision.hs:748-756`), so the
  eclipse requires a genuinely better chain.
- **Test vector**: announce a valid header one block ahead of the honest tip (attacker's own
  elected slot); answer every `MsgRequestRange` with `MsgNoBlocks`. Required: bounded number of
  retries against that peer, then rotation.
- **Existing catalogue entry**: NONE.
- **Already bounded by**: peer churn; in Genesis mode, the 10 s grace period.

### ADV-N-10: The per-peer ChainSync candidate fragment is bounded by the *forecast horizon*, not by `k`
- **Severity**: VALIDITY
- **Deviation**: MUST-INHERIT — the forecast horizon is the bound, not `k`: a `k`-cap on the
  candidate fragment stalls bulk sync against every honest peer, so the ~8 640 header and
  `HeaderState` pairs per peer are a memory budget to size, not a limit to impose.
- **Threat class**: EXHAUSTION
- **Reachable from**: ChainSync `MsgRollForward`, repeatedly, from a peer serving headers our
  ledger cannot yet validate against — the code's own list of causes includes "when an attacker
  is serving us headers from the future".
- **Behaviour**: there is no `anchorNewest`, no `trimToInvariant` and no `k`-cap anywhere in the
  ChainSync client. The candidate fragment is trimmed only when *our own* selection advances
  past its anchor. The real bound is `checkTime` blocking at the forecast horizon.
- **Naive-implementation trap**: a Java implementation that caps the candidate at `k` headers
  will disconnect or mis-handle honest peers during bulk sync; one that caps at nothing will
  hold the same ~8 640 headers per peer the Haskell does, times the active-peer count, plus an
  equally long `HeaderStateHistory` of full `HeaderState`s (each carrying a `ChainDepState`).
  The second is the correct behaviour and is a genuine memory budget item that must be sized.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Client.hs:542-549`
  ```haskell
  -- For PBFT this is @2160 + 4320 = 6480@ headers, for TPraos this is @2160 +
  -- 6480 = 8640@ headers. The header state history will have the same length.
  --
  -- This worst case can happen when:
  -- * We are more than 6480 or respectively 8640 blocks behind, bulk syncing, ...
  -- * When our clock is running behind ...
  -- * When an attacker is serving us headers from the future.
  ```
- **Consequence if wrong**: ~8 640 header+`HeaderState` pairs per peer × 20 active peers. Not a
  crash, but it is the dominant per-peer memory term and it must be budgeted, not discovered.
- **Test vector**: from one peer, serve 8 640 valid headers whose slots run to the forecast
  horizon and then stop. Required: memory grows to the documented bound and then the client
  blocks rather than growing further.
- **Existing catalogue entry**: NONE (SEL-16 covers `k` on the *selection*; this is the
  candidate).
- **Already bounded by**: the forecast horizon `retry` in `readLedgerStateHelper`
  (`Client.hs:1814-1819`); in Genesis mode also the LoP bucket, which is off by default.

### ADV-N-11: `MsgAwaitReply` pauses the Limit on Patience and buys 601–911 s; for a `IsTrustable` peer it buys unbounded time
- **Severity**: VALIDITY
- **Deviation**: MAY-HARDEN — timeouts are peer handling, but 601–911 s is the honest-peer
  floor (ChainSync legitimately goes quiet) and the per-connection uniform draw is
  deliberate; a fixed or shorter timeout drops honest peers, predictably.
- **Threat class**: EXHAUSTION / ECLIPSE
- **Reachable from**: ChainSync. Send one cheap header, then `MsgAwaitReply`, then stall.
  Repeat forever.
- **Behaviour**: `onMsgAwaitReply` sets idling, calls `lbPause loPBucket` (so the 200 s patience
  budget stops draining), and disengages the peer from CSJ — forcing an O(#peers) STM
  transaction if it was the dynamo. The `StNext StMustReply` timeout is uniform in
  `[minChainSyncTimeout, maxChainSyncTimeout] = [601, 911]` s for untrusted peers and `Nothing`
  — no timeout at all — for `IsTrustable` peers.
- **Naive-implementation trap**: two traps. (a) Implementing the `StMustReply` timeout as a
  fixed constant instead of a per-entry uniform draw makes the node's disconnect times
  correlated and predictable — the randomisation is deliberate. (b) Implementing the LoP bucket
  without the pause makes honest peers that legitimately have nothing to send get disconnected.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Client.hs:1397-1406`
  ```haskell
          onMsgAwaitReply = do
            HistoricityCheck.judgeMessageHistoricity ...
            idlingStart idling
            lbPause loPBucket
            Jumping.jgOnAwaitReply jumping
  ```
  Timeout constants at
  `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/ChainSync/Codec.hs:53-58`
  (`minChainSyncTimeout = 601`, `maxChainSyncTimeout = 911`).
- **Consequence if wrong**: a peer holds its candidate fragment, header-state history, jumping
  state, mux ingress slot and BlockFetch registration for ~15 minutes per cycle, at the cost of
  two messages. Repeatable indefinitely. With `IsTrustable` (topology-declared trusted peers)
  it is unbounded — which is a deliberate trust decision, but a reimplementation must not
  extend that leniency to non-trusted peers.
- **Test vector**: `MsgRollForward h; MsgAwaitReply;` then silence for 600 s; then
  `MsgRollForward h'`. Required: not disconnected at 600 s; disconnected somewhere in
  [601, 911] s if the silence continues; and the LoP bucket must not have drained during the
  silence.
- **Existing catalogue entry**: sharpens NET-24 (which gives the 601–911 s range) — the new part
  is that the LoP is *paused* and that the cycle is repeatable.
- **Already bounded by**: the 601–911 s `StMustReply` timeout only. Note the Haddock table at
  `cardano-diffusion/protocols/lib/Cardano/Network/Protocol/ChainSync/Codec/TimeLimits.hs` still
  documents "135 – 269" — the comment is stale; implement the constants.

### ADV-N-12: A remote peer can make the node spend up to `mempoolTimeoutHard` of exclusive mempool-lock time per transaction, at zero cost to itself, and is never disconnected for it
- **Severity**: VALIDITY
- **Deviation**: MAY-HARDEN — mempool admission and peer scoring are local policy, so a
  per-peer validation-*rate* limit and validation outside the state lock are free; keep the
  capacity budget charged to accepted transactions only, as the reference does.
- **Threat class**: EXHAUSTION
- **Reachable from**: TxSubmission2. Advertise txids for transactions that pass phase 1
  (correct fees, witnesses, collateral) and whose Plutus scripts *succeed* but take ~1.2 s to
  evaluate — between `mempoolTimeoutSoft` and `mempoolTimeoutHard`.
- **Behaviour**: `doAddTx` runs the whole validation inside `withTMVarAnd istate`, i.e. holding
  the single mempool state lock, under `timeout (mempoolTimeoutHard toCfg)`. Node defaults are
  soft 1 s / hard 1.5 s / capacity 5 s
  (`cardano-node/src/Cardano/Node/Configuration/POM.hs:893-897`,
  `(Nothing, Nothing, Nothing) -> pure (1, 1.5, 5)`), always `Just`-wrapped at
  `cardano-node/src/Cardano/Node/Run.hs:388-392`. A tx over the *soft* timeout is rejected
  (`MempoolTxTooSlow`) and the peer stays connected; only the *hard* timeout throws and drops
  the peer. Crucially, **a rejected transaction never enters `isTxs`, so it consumes none of
  `mempoolTimeoutCapacity`** — the capacity dimension is computed from `TxSeq.toSize (isTxs
  is)`, the accepted set. And because the tx is rejected everywhere, it never lands in a block,
  so no fee and no collateral is ever paid.
- **Naive-implementation trap**: an implementation that omits the timeouts (they are a `Maybe`
  in the API and `Nothing` in every test harness) has *no* bound at all on per-tx validation
  work from a peer. An implementation that validates concurrently but still commits under one
  lock has the same head-of-line blocking. An implementation that charges rejected txs against
  a capacity budget diverges from the reference on mempool fullness.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Update.hs:239-243`
  ```haskell
                  mbX <- do
                    let f m = case mbToCfg of
                          Nothing -> Just <$> m
                          Just toCfg -> timeout (mempoolTimeoutHard toCfg) m
                    f $ do
                      x <- evaluate $ pureTryAddTx mpEnv cfg wti tx is tbs txsz1
  ```
  Capacity is measured on accepted txs only:
  `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Update.hs:422-425`
  ```haskell
            | Just toCfg <- mbToCfg
            , let MkTxMeasureWithDiffTime _txssz txsdifftime = currentSize
            , not $ txsdifftime Measure.<= FiniteDiffTimeMeasure (mempoolTimeoutCapacity toCfg) ->
                NotEnoughSpaceLeft
  ```
  Forging reads the same lock: `Mempool/Query.hs:30` `is <- atomically $ readTMVar istate`.
- **Consequence if wrong**: sustained ~100 % occupancy of the mempool validation path, adding
  up to 1.5 s of latency per queued tx to the forging thread's snapshot acquisition. On a block
  producer that is a block-production liveness risk. The network-layer punishment is
  negligible: the peer's score rises 1 per rejection, clamps at `scoreMax = 900`, and the only
  effect is a claim delay in `[0.010, maxPeerClaimDelay = 0.250]` s
  (`TxSubmission/Inbound/V2/State.hs:757-759`,
  `TxSubmission/Inbound/V2/Policy.hs:99-104`). **A peer that offers nothing but invalid or slow
  transactions is never disconnected.**
- **Test vector**: from one peer, advertise 10 txids (the `maxUnacknowledgedTxIds` window),
  deliver 10 phase-1-valid transactions whose scripts take 1.2 s each, ack, repeat. Required:
  each is rejected with a soft-timeout error, the connection survives, and — for a hardened
  implementation — there is a per-peer *rate* limit on validation time, not only a per-tx one.
- **Existing catalogue entry**: sharpens MEM-12, MEM-13 and MEM-15. New part: rejected txs are
  free of the capacity budget, the lock is held for the whole validation, and the peer-side
  punishment is bounded at 250 ms.
- **Already bounded by**: `mempoolTimeoutHard = 1.5` s per tx. Nothing bounds the rate.

### ADV-N-13: The ChainDB `addBlock` queue is 10 entries node-wide and the fetch client blocks on it while holding in-flight budget
- **Severity**: COSMETIC
- **Deviation**: MAY-HARDEN — the depth of 10 is a sizing constant Bean may change; the
  *global serialisation* it enforces is not, because selection is a fold over arrival order
  (ADV-N-01), so do not split the queue per peer.
- **Threat class**: EXHAUSTION
- **Reachable from**: BlockFetch. Any peer whose blocks are slow to chain-select (large fork
  graph, expensive ledger validation) fills the queue and stalls every other peer's fetch
  client.
- **Behaviour**: `cdbsBlocksToAddSize = 10`, a `TBQueue` shared by all peers *and* by Peras
  cert/vote messages and LoE reprocessing. `addBlockToAdd` blocks when full; the caller is the
  BlockFetch client thread, which at that moment still holds its in-flight reservation and is
  not awaiting a message, so the 60 s `BFStreaming` timer is not running either.
- **Naive-implementation trap**: an implementation with an unbounded queue converts this
  backpressure into memory growth; one with a *per-peer* queue loses the global serialisation
  the single ChainSel thread assumes.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/Args.hs:120-124`
  ```haskell
  defaultSpecificArgs =
    ChainDbSpecificArgs
      { cdbsBlocksToAddSize = 10
      , cdbsGcDelay = secondsToDiffTime 60
      , cdbsGcInterval = secondsToDiffTime 10
  ```
  `cardano-node` does not override it.
- **Consequence if wrong**: throughput, not safety. Say plainly: this is backpressure working as
  designed; the finding is that the queue is *node-wide* and 10 deep, which a reimplementer will
  otherwise size wrong.
- **Test vector**: n/a as an attack; it is a sizing constant to reproduce.
- **Existing catalogue entry**: sharpens STO-32.
- **Already bounded by**: itself.

### ADV-N-14: The mux accepts a declared SDU payload length of up to 65 535 regardless of the negotiated SDU size of 12 288
- **Severity**: INTEROP
- **Deviation**: MAY-HARDEN — bounding the per-SDU allocation is free; enforcing the
  negotiated 12 288 on ingress is not, because the reference accepts any 16-bit length and
  honest peers batch up to 65 535, with `maximumIngressQueue` as the real limit.
- **Threat class**: EXHAUSTION
- **Reachable from**: any post-handshake SDU. Set the 16-bit length field to 0xffff.
- **Behaviour**: `mhLength :: Word16`; the socket bearer reads exactly that many bytes with
  `recvLen'`. `sduSize = SDUSize 12_288` is referenced **only on the egress path** to chop
  outbound data; nothing on ingress compares the declared length to it. The backstop is the
  per-protocol `maximumIngressQueue`, applied *after* the full payload is in memory.
- **Naive-implementation trap**: a Java implementation that allocates `new byte[len]` on the
  header is fine at 64 KB, but one that *rejects* a length above 12 288 will drop conformant
  traffic from any peer that batches; one that trusts the length for a larger field width will
  be worse. The correct rule is: 16-bit length, no upper check beyond the field width, and the
  ingress queue is the real limit.
- **Evidence**: `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76/network-mux/src/Network/Mux/Bearer/Socket.hs:85-95`
  ```haskell
            recvRem !h0 = do
                hbuf <- recvLen' (Mx.msHeaderLength - BL.length h0) [h0]
                case Mx.decodeSDU hbuf of
                     Left  e ->  throwIO e
                     Right header@Mx.SDU { Mx.msHeader } -> do
                         traceWith tracer $ Mx.TraceRecvHeaderEnd msHeader
                         !blob <- recvLen' (fromIntegral $ Mx.mhLength msHeader) []
  ```
- **Consequence if wrong**: 5.3× more per-SDU buffering than the negotiated size suggests.
  Bounded by the ingress queue, which for block-fetch is 23 068 694 bytes and for chain-sync
  462 000 bytes (`cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:344-345, 366-367`), so
  this is a sizing surprise, not a break.
- **Test vector**: send a chain-sync SDU with `mhLength = 0xffff` and 65 535 bytes of payload.
  Required: accepted at the mux layer, then rejected by the ChainSync codec's 65 535-byte state
  limit or the ingress queue — never by an SDU-size check.
- **Existing catalogue entry**: sharpens NET-03 and NET-06.
- **Already bounded by**: `maximumIngressQueue` per mini-protocol; overflow throws
  `IngressQueueOverRun` in the demuxer, which tears down the **whole bearer**, not one protocol
  (`network-mux/src/Network/Mux/Ingress.hs:122-134`, `network-mux/src/Network/Mux.hs:477-487`).

### ADV-N-15: The mux SDU read timeout does not cover the first byte, and a batched write can hang for 3 000 s
- **Severity**: VALIDITY
- **Deviation**: MAY-HARDEN — tighten the 3 000 s batched-write timeout freely; do not add a
  read timeout on the first byte, which disconnects idle-but-healthy peers that ChainSync
  legitimately leaves quiet for up to 911 s.
- **Threat class**: EXHAUSTION
- **Reachable from**: connect, complete the handshake, then send nothing at all (first case); or
  complete the handshake, request a large BlockFetch range, and advertise a zero TCP window
  (second case).
- **Behaviour**: `readSocket` waits for the first header chunk with **no timeout**, then applies
  `sduTimeout = 30` s to the rest of the SDU. This is documented, not accidental
  (`network-mux/src/Network/Mux/Bearer.hs:49-52`). On the write side, `Socket.hs:224` applies
  `length sdus * sduTimeout` to a batched write, and `maxSDUsPerBatch = 100`, so one write can
  block for 100 × 30 = 3 000 s before `SDUWriteTimeout`.
- **Naive-implementation trap**: an implementation that puts a read timeout on the first byte
  will disconnect idle-but-healthy peers (ChainSync legitimately goes quiet for up to 911 s).
  One that copies the 3 000 s write timeout inherits a 50-minute resource pin per slow reader.
- **Evidence**: `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76/network-mux/src/Network/Mux/Bearer/Socket.hs:69-75`
  ```haskell
        readSocket tracer timeout = do
            traceWith tracer Mx.TraceRecvHeaderStart
            -- Wait for the first part of the header without any timeout
            h0 <- recvAtMost True Mx.msHeaderLength
            -- Optionally wait at most sduTimeout seconds for the complete SDU.
            r_m <- timeout sduTimeout $ recvRem h0
  ```
- **Consequence if wrong**: a silent connection is held indefinitely at the mux layer; it is
  reclaimed only by the mini-protocol time limits above it (which for ChainSync `StIdle` is
  `defaultChainSyncIdleTimeout = 3373` s, and for TxSubmission2 `StIdle` is `waitForever`). A
  zero-window reader pins a connection's threads and buffers for up to 50 minutes.
- **Test vector**: complete the handshake; send zero bytes; hold. Required: the connection is
  reclaimed by a mini-protocol timeout, not by the SDU timeout, and the node's inbound slot
  count reflects it.
- **Existing catalogue entry**: sharpens NET-04.
- **Already bounded by**: the per-mini-protocol time limits and, for connections that never
  negotiate, the handshake `shortWait = 10` s. Note that `sduHandshakeTimeout = 10`
  (`framework/lib/Ouroboros/Network/ConnectionHandler.hs:85-102`) is **dead**: the handshake
  runs on `bearerAsChannel`, which passes `noTimeout`
  (`network-mux/src/Network/Mux/Types.hs:302-322`).

### ADV-N-16: The invalid-block cache is a plain `Map` bounded only by the GC slot horizon
- **Severity**: COSMETIC
- **Deviation**: MAY-HARDEN — the invalid-block cache is local storage: an LRU costs only a
  re-fetch and a re-validation rather than a different verdict, while an unbounded map
  without the slot-based prune grows forever.
- **Threat class**: EXHAUSTION
- **Reachable from**: delivering blocks that pass `blockMatchesHeader` at the network layer and
  then fail ledger validation. Each insertion stores the full `ExtValidationError`.
- **Behaviour**: entries are pruned only by `garbageCollectBlocks`, filtered on
  `invalidBlockSlotNo >= slotNo`. Entries at or above the GC slot persist. Every insertion also
  bumps a fingerprint, invalidating downstream caches keyed on it.
- **Naive-implementation trap**: an implementation using an LRU here will forget an invalid
  block and re-fetch it; one using an unbounded map without the slot-based prune will grow
  forever.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/Background.hs:444-448`
  ```haskell
  garbageCollectBlocks CDB{..} slotNo = do
    VolatileDB.garbageCollect cdbVolatileDB slotNo
    atomically $ do
      modifyTVar cdbInvalid $ fmap $ Map.filter ((>= slotNo) . invalidBlockSlotNo)
  ```
- **Consequence if wrong**: bounded in practice by the punishment policy — an invalid *parent*
  always disconnects (`MiniProtocol/BlockFetch/ClientInterface.hs:216-224`), so the attacker
  gets few insertions per connection. Say plainly: that peer is disconnected and little else
  happens. The finding is the pruning rule, which must be reproduced exactly.
- **Test vector**: deliver an invalid block at a slot above the GC horizon; assert the entry
  survives GC; deliver one below; assert it is pruned.
- **Existing catalogue entry**: sharpens STO-34 (which covers implicit poisoning of descendants,
  not the cache bound).
- **Already bounded by**: the GC slot filter and `InvalidBlockPunishment`.

### ADV-N-17: `maximalCandidates` has no size limit on the block-arrival path, although the startup path was explicitly limited for adversarial reasons
- **Severity**: VALIDITY
- **Deviation**: MUST-INHERIT — the candidate set decides which chain is selected, so the
  arrival path must pass no limit and the startup path `Just k` under LoE; enumerating
  lazily and stopping at the first valid candidate is the part that is free.
- **Threat class**: EXHAUSTION
- **Reachable from**: any block arrival whose VolatileDB subtree is large. The enumeration
  produces one list per root-to-leaf path in the subtree below the newly added block, each of
  length equal to its depth, so the cost is O(leaves × depth) — quadratic in the worst
  (caterpillar) shape, on the single ChainSel thread, with no cap.
- **Behaviour**: the *initial* selection path passes `Just k` when the LoE is on, with a comment
  naming the adversarial motivation. The arrival path passes `Nothing` in both call sites
  (`ChainSel.hs:745` and, via `extendWithSuccessors`, `Paths.hs:126`).
- **Naive-implementation trap**: an implementation that materialises the candidate list eagerly
  (the obvious Java translation of a Haskell lazy list) pays the full cost where the Haskell may
  short-circuit after the first candidate validates (`ChainSel.hs:1155`, `go` stops at the first
  `FullyValid`). This is one of the places where laziness is load-bearing.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/ChainSel.hs:199-206`
  ```haskell
        -- We now prevent selecting more than k blocks in maximalCandidates
        -- when the LoE is enabled to avoid circumventing the LoE on startup.
        -- Shutting down a syncing node and then restarting it should not cause
        -- it to select the longest chain the VolDB, since that chain might be
        -- adversarial (ie the LoE did not allow the node to select it when it
        -- arrived).
        suffixesAfterI :: [NonEmpty (HeaderHash blk)]
        suffixesAfterI = Paths.maximalCandidates succsOf (unNonZero <$> limit) (AF.anchorToPoint i)
  ```
- **Consequence if wrong**: ChainSel-thread stall, which with the 10-slot queue (ADV-N-13)
  backs up into every peer's BlockFetch client.
- **Test vector**: **UNVERIFIED** as a practical attack. Building a large subtree *below a
  block that arrives late* is constrained by ChainSync's in-order header delivery and by
  BlockFetch delivering blocks in the order we request them. What would settle it: a simulation
  that delivers a fork graph across several peer identities and measures whether any single
  `addBlock` sees a subtree of more than a few hundred leaves. The *absence of the limit* and the
  asymmetry with the startup path are verified facts regardless.
- **Existing catalogue entry**: NONE.
- **Already bounded by**: the VolatileDB's own contents (blocks must have passed header
  validation, so building a wide graph requires stake — see ADV-N-04) and GC.

### ADV-N-18: No per-IP or per-subnet connection limiting; one source address can occupy all 512 inbound slots
- **Severity**: VALIDITY
- **Deviation**: MAY-HARDEN — per-IP or per-subnet admission is pure peer handling and the
  reference's flat 512 is a known weakness; size it so a legitimate multi-homed relay behind
  NAT is not the peer it refuses.
- **Threat class**: EXHAUSTION
- **Reachable from**: opening connections from varying source ports on one IP.
- **Behaviour**: the connection manager is keyed on `ConnectionId { localAddress, remoteAddress
  }` where `remoteAddress` includes the source port, and `countIncomingConnections` is a flat
  count with no grouping by address. `acceptedConnectionsHardLimit = 512` blocks the accept loop
  entirely once reached, so legitimate inbound peers are starved. A connection that only
  completes TCP and then stalls costs one slot for the handshake `shortWait = 10` s plus
  `defaultTimeWaitTimeout = 60` s in `TerminatingState`, ≈70 s per attempt; ~7 conn/s of junk
  saturates the table.
- **Naive-implementation trap**: an implementation that adds per-IP limiting is *more* robust
  but will refuse a legitimate multi-homed relay behind NAT; one that copies the flat limit
  inherits the weakness. This is a place to diverge deliberately.
- **Evidence**: `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76/ouroboros-network/framework/lib/Ouroboros/Network/ConnectionManager/Core.hs:809-814`
  ```haskell
            numberOfCons <- atomically $ countIncomingConnections state
            let -- Check if after accepting this connection we get above the
                -- hard limit
                canAccept = numberOfCons + 1 <= fromIntegral hardLimit
  ```
- **Consequence if wrong**: inbound peer starvation. Outbound (initiator) peers are unaffected,
  so a relay keeps its own view of the chain; the damage is to the peers that wanted to connect
  to it. Pruning when over the soft limit does sort unnegotiated/inbound connections first
  (`ouroboros-network/lib/Ouroboros/Network/Diffusion/Policies.hs:236-254`), which is the right
  bias.
- **Test vector**: 512 concurrent TCP connections from one IP, each completing the handshake and
  then idling. Required: a 513th connection from a different IP is still accepted, for a
  hardened implementation.
- **Existing catalogue entry**: NONE.
- **Already bounded by**: `AcceptedConnectionsLimit { hard = 512, soft = 384, delay = 5 }`
  (`ouroboros-network/lib/Ouroboros/Network/Diffusion/Configuration.hs:76-81`), overridable in
  the node config.

### ADV-N-19: The PeerSharing server has no rate limit and sorts its whole share set per request
- **Severity**: COSMETIC
- **Deviation**: MAY-HARDEN — rate-limiting `MsgShareRequest` is free; caching the sorted
  share set across requests is not, because it defeats the deliberate 823 s salt rotation
  that decides which peers are shared.
- **Threat class**: EXHAUSTION
- **Reachable from**: `MsgShareRequest` repeated back to back; `StIdle` is `waitForever`.
- **Behaviour**: each request runs an `O(n log n)` `sortBy` over `availableToShare`, computing
  `hashWithSalt` per comparison, before taking at most `min 10 amount`.
- **Naive-implementation trap**: caching the sorted list across requests would change which
  peers are shared and break the deliberate `ps_POLICY_PEER_SHARE_STICKY_TIME = 823` s salt
  rotation.
- **Evidence**: `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76/ouroboros-network/lib/Ouroboros/Network/PeerSharing.hs:229-234`
  ```haskell
    let availableToShareSet = availableToShare publicState
        randomList = take (fromIntegral psPolicyPeerShareMaxPeers `min` fromIntegral amount)
                   $ sortBy (\a b -> compare (hashWithSalt salt a) (hashWithSalt salt b))
                   $ Set.elems availableToShareSet
  ```
- **Consequence if wrong**: with `n` in the low hundreds this is tens of microseconds per
  request; the honest answer is that this costs the attacker a round trip and costs us less.
  Report it because the *missing rate limit* is the pattern, not the cost.
- **Test vector**: 10 000 `MsgShareRequest` messages back to back. Required: all answered, each
  with ≤10 peers, connection stays up.
- **Existing catalogue entry**: sharpens NET-36.
- **Already bounded by**: the 5 760-byte peer-sharing ingress queue and TCP round trips.

---

## Crash rather than reject

### ADV-N-20: `MsgRequestRange` with `Origin` as an endpoint, or with start after end, throws from the BlockFetch server
- **Severity**: INTEROP
- **Deviation**: MECHANISM-FREE — the reference throws and kills exactly this connection, so
  a clean protocol rejection reaches the same outcome; what must be reproduced is the
  *confinement* to one connection, not the exception.
- **Threat class**: CRASH
- **Reachable from**: BlockFetch `MsgRequestRange [[],[slot,hash]]` (origin as the start point),
  or a range whose start is newer than its end.
- **Behaviour**: `receiveReq'` pattern-matches only `(BlockPoint, BlockPoint)` and throws
  `NoGenesisBlock` otherwise. A nonsensical range reaches `newIterator`, which throws
  `InvalidIteratorRange`. Both are contained: `BlockFetchServerException -> distantPeer` and
  `ChainDbError`'s `InvalidIteratorRange{} -> theyBuggyOrEvil`, both `ShutdownPeer`.
- **Naive-implementation trap**: a Java implementation that dereferences the origin point (which
  has no hash) will NPE; if that NPE is not confined to the connection handler it takes down
  more than the connection. The reference behaviour is: throw, kill exactly this connection,
  node unaffected.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/BlockFetch/Server.hs:107-112`
  ```haskell
    receiveReq' (ChainRange start end) =
      case (start, end) of
        (BlockPoint s h, BlockPoint s' h') ->
          receiveReq (RealPoint s h) (RealPoint s' h')
        _otherwise ->
          throwIO NoGenesisBlock
  ```
  and `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Node/RethrowPolicy.hs:84-90`
  ```haskell
      <> mkRethrowPolicy
        ( \_ctx (e :: ChainDbError blk) ->
            case e of
              ClosedDBError{} -> shutdownNode
              ClosedFollowerError{} -> ourBug
              InvalidIteratorRange{} -> theyBuggyOrEvil
        )
  ```
- **Consequence if wrong**: in the reference, that peer is disconnected and nothing else
  happens. Stated plainly so it is not over-weighted. The value here is the *classification*: a
  reimplementation must confine it.
- **Test vector**: `MsgRequestRange` with start = `[]` (origin). Required: this connection dies,
  every other connection and the node survive.
- **Existing catalogue entry**: NONE.
- **Already bounded by**: the rethrow policy.

### ADV-N-21: ChainSync Jumping calls `succ` on a peer-supplied `SlotNo` before any validation
- **Severity**: INTEROP
- **Deviation**: MECHANISM-FREE — the peer is dropped before the header is validated either
  way, so detect the `SlotNo` overflow and drop cleanly; Java's silent `long` wrap is the
  one answer that differs, because it mis-schedules the jump instead of failing.
- **Threat class**: CRASH
- **Reachable from**: Genesis mode only (`CSJEnabled`). A peer that is the CSJ dynamo sends
  `MsgRollForward` with a header at slot `2^64 - 1`.
- **Behaviour**: `rollForward` calls `Jumping.jgOnRollForward` *before* `checkTime` and
  `checkValid`. `succWithOrigin = withOrigin minBound succ`, and `SlotNo` derives `Enum` from
  `Word64`, so `succ maxBound` raises `Prelude.Enum.Word64.succ: bad argument` inside an STM
  transaction. On the same line, `jumpSize context + succWithOrigin lastJumpSlot` is wrapping
  `Word64` addition with no overflow check.
- **Naive-implementation trap**: Java `long` arithmetic wraps silently rather than throwing, so
  a direct translation produces a *different* outcome — the jump boundary becomes negative, the
  comparison flips, and CSJ jump scheduling goes wrong instead of the connection dying.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Client/Jumping.hs:488-490`
  ```haskell
      Dynamo _ lastJumpSlot
        | let jumpBoundaryPlus1 = jumpSize context + succWithOrigin lastJumpSlot
        , succWithOrigin (pointSlot point) > jumpBoundaryPlus1 -> do
  ```
  with `succWithOrigin = withOrigin minBound succ` at
  `.../Ouroboros/Consensus/Block/Abstract.hs:330-331`.
- **Consequence if wrong**: an `ErrorCall` is not in the consensus rethrow policy's list, so it
  falls through to `mempty = ShutdownPeer` — that peer is disconnected and nothing else
  happens. The finding matters because the Java translation *does not* fail the same way.
- **Test vector**: with CSJ enabled, become the dynamo and send `MsgRollForward` at slot
  `0xFFFFFFFFFFFFFFFF`. Required: the connection is dropped before the header is validated.
- **Existing catalogue entry**: NONE.
- **Already bounded by**: CSJ is disabled in `PraosMode` (the shipped default), and by the
  header envelope check on any path that reaches validation.

### ADV-N-22: Unsigned arithmetic in in-flight accounting is guarded by `assert`, which is compiled out
- **Severity**: INTEROP
- **Deviation**: MAY-HARDEN — in-flight and txid accounting is local state: make every one
  of these subtractions a checked operation rather than an assertion the shipped build
  compiles out.
- **Threat class**: CRASH / EXHAUSTION
- **Reachable from**: not directly by a message — it requires an internal accounting
  inconsistency. Listed because the *guard* is not a check.
- **Behaviour**: `deleteHeaderInFlight` subtracts `blockFetchSize header` from
  `peerFetchBytesInFlight` under an `assert` that the former is not larger; `SizeInBytes` and
  `Word` are unsigned. With `-O` and no `-fno-ignore-asserts` the assert is gone and the
  subtraction underflows to ~2^64, permanently pinning the peer at `PeerFetchStatusBusy`. The
  same shape appears in `TxSubmission/Inbound/V2/State.hs:1334-1336`
  (`assert (requestedTxIds <= peerRequestedTxIds peerState) (peerRequestedTxIds peerState -
  requestedTxIds)`) and in the consensus `assertWithMsg` family, which is gated by a cabal flag
  `asserts` that defaults to `False` (`ouroboros-consensus.cabal:34-38`) and is *not* enabled by
  cardano-node's `cabal.project`.
- **Naive-implementation trap**: a Java implementation using `int`/`long` will go *negative*
  rather than wrap to a huge positive, so the same bug produces the opposite symptom (the peer
  looks permanently idle instead of permanently busy). Either way the accounting must be
  reconciled with real checks, not assertions.
- **Evidence**: `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76/ouroboros-network/lib/Ouroboros/Network/BlockFetch/ClientState.hs:299-306`
  ```haskell
  deleteHeaderInFlight blockFetchSize header inflight =
      assert (peerFetchBytesInFlight inflight >= blockFetchSize header) $
      assert (blockPoint header `Set.member` peerFetchBlocksInFlight inflight) $
      inflight {
        peerFetchBytesInFlight  = peerFetchBytesInFlight inflight
                                - blockFetchSize header,
  ```
- **Consequence if wrong**: a peer that is never asked for blocks again, or one that is asked
  without limit. Not remotely triggerable on its own; it is the failure mode of any *other* bug
  in this area.
- **Test vector**: n/a — this is a "do not rely on assertions" note. The concrete requirement:
  every one of these subtractions must be a checked operation in the reimplementation.
- **Existing catalogue entry**: NONE.
- **Already bounded by**: the invariants the asserts document, none of which are enforced at
  runtime in a release build.

---

## Peer-level protocol abuse

### ADV-N-23: The TxSubmission2 outbound guard `unackedNo - ackNo + reqNo > maxUnacked` is `Word16` arithmetic and overflows
- **Severity**: VALIDITY
- **Deviation**: MAY-HARDEN — evaluating the guard in a width that cannot wrap is free,
  since the txid window is not consensus; keep the boundary at `maxUnacked = 10` exactly, or
  honest peers are disconnected at the wrong point.
- **Threat class**: PROTOCOL-ABUSE / EXHAUSTION
- **Reachable from**: TxSubmission2, our *outbound* (client) side. `NumTxIdsToReq` is decoded
  with a bare `CBOR.decodeWord16` and is not range-checked
  (`Protocol/TxSubmission2/Codec.hs:397-398`). The peer first makes a blocking request for 1
  txid so `unackedSeq` is non-empty, then sends
  `MsgRequestTxIds NonBlocking ack=0 req=65535`.
- **Behaviour**: with `unackedNo = 1`, `ackNo = 0`, `reqNo = 65535`, the sum `1 - 0 + 65535`
  wraps to `0` in `Word16`, which is `<= maxUnacked = 10`, so the guard **passes**. The
  non-blocking branch then evaluates `take (fromIntegral reqNo) txs` over
  `mempoolTxIdsAfter lastIdx` and appends every returned txid to `unackedSeq`. Because the peer
  never acknowledges, `unackedSeq` accumulates every txid we ever advertise on that connection;
  the attacker re-picks `reqNo = 65536 - unackedNo + j` each round to keep wrapping. Note also
  that `unackedNo = fromIntegral (Seq.length unackedSeq) :: Word16` itself truncates once the
  sequence exceeds 65 535.
- **Naive-implementation trap**: a Java implementation using `int` for these counters does *not*
  wrap and will correctly reject the request — diverging from the reference by being stricter,
  which here is safe. But one using `short`/`char` reproduces the bug, and one that reads the
  guard as written without noting the width will get the boundary wrong in the other direction
  and disconnect honest peers.
- **Evidence**: `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76/ouroboros-network/lib/Ouroboros/Network/TxSubmission/Outbound.hs:100-108`
  ```haskell
          when (getNumTxIdsToAck ackNo > fromIntegral (Seq.length unackedSeq)) $
            throwIO ProtocolErrorAckedTooManyTxids

          let unackedNo = fromIntegral (Seq.length unackedSeq)
          when (  unackedNo
                - getNumTxIdsToAck ackNo
                + getNumTxIdsToReq reqNo
                > getNumTxIdsToAck maxUnacked) $
            throwIO (ProtocolErrorRequestedTooManyTxids reqNo unackedNo maxUnacked)
  ```
  `NumTxIdsToAck`/`NumTxIdsToReq` are `Word16` newtypes
  (`Protocol/TxSubmission2/Type.hs:140-152`); `txSubmissionMaxUnacked` is 10
  (`cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:430`).
- **Consequence if wrong**: the immediate reply is bounded by our mempool size (a few hundred
  txids ≈ 10 KB), so there is no single large allocation. The real cost is that `unackedSeq`
  grows without bound for the life of the connection — every txid we ever advertise, roughly
  one per second on mainnet, at ~50–80 bytes per entry with `Seq` overhead. Around 7 MB per
  peer per day; a handful of long-lived attacker connections make that hundreds of megabytes.
  `recvMsgRequestTxs` then does a linear `find` over that sequence *per requested txid*
  (`Outbound.hs:177-180`, with the comment "The window size is expected to be small (currently
  10) so the find is acceptable"), turning a documented O(10) scan into O(|unackedSeq|).
- **Test vector**: blocking `MsgRequestTxIds ack=0 req=1`; collect one txid; then
  `MsgRequestTxIds NonBlocking ack=0 req=65535`. Required for a hardened implementation: the
  guard is evaluated in a width that cannot wrap, and the request is refused with
  `ProtocolErrorRequestedTooManyTxids`.
- **Existing catalogue entry**: sharpens NET-61 (which records that the check uses the *pre-ack*
  outstanding count). The overflow is new.
- **Already bounded by**: NONE.

### ADV-N-24: A rollback past the candidate anchor is a graceful `MsgDone`, not a disconnect — and zero-depth rollbacks are free and unlimited
- **Severity**: VALIDITY
- **Deviation**: MAY-HARDEN — no verdict changes, but both available tightenings are wrong:
  tearing down the whole connection costs the peer's BlockFetch and TxSubmission too, and
  rate-limiting zero-depth rollbacks drops peers the reference tolerates. Bound the storage
  they feed (ADV-N-04) instead.
- **Threat class**: PROTOCOL-ABUSE / ECLIPSE
- **Reachable from**: ChainSync `MsgRollBackward`.
- **Behaviour**: two distinct leniencies. (a) A rollback to a point not on the candidate
  fragment terminates the *mini-protocol* with `RolledBackPastIntersection`; the mux connection
  and every other mini-protocol survive, and the exit policy applies only
  `RepromoteDelay 180`. The in-source comment says "just disconnect", which is not what the code
  does. (b) A rollback of depth zero produces `mOldestRewound = Nothing`, so the historicity
  check never fires — `HistoricityCheck.hs:56` states this explicitly ("rollbacks of depth zero
  are hence never historical") — and `TODO #423 rate-limit switching chains`
  (`Client.hs:534`) is unimplemented.
- **Naive-implementation trap**: an implementation that tears down the whole connection on (a)
  will disconnect honest peers that legitimately switched to a distant fork, losing their
  BlockFetch and TxSubmission service as well. An implementation that rate-limits (b) will drop
  peers the reference tolerates. Both are self-inflicted eclipses.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Client.hs:1545-1578`
  (elided; the `Nothing ->` case opens at :1548, the quoted comment ends at :1559, and
  `terminateAfterDrain` is at :1574)
  ```haskell
           in case attemptRollback rollBackPoint (theirFrag, theirHeaderStateHistory) of
                Nothing ->
                  -- ... it rolled back to some point that is not on the
                  -- fragment ... We could never switch to this fork anyway,
                  -- so just disconnect.
                  terminateAfterDrain n $
                    RolledBackPastIntersection rollBackPoint (ourTipFromChain ourFrag) theirTip
  ```
  and `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Node/ExitPolicy.hs:25-34`
  ```haskell
  returnPolicy NoInitiatorResult = RepromoteDelay 10
  returnPolicy (ChainSyncInitiatorResult result) = case result of
    CSClient.ForkTooDeep _ _ourTip _theirTip -> RepromoteDelay 120
    CSClient.NoMoreIntersection _ourTip _theirTip -> RepromoteDelay 120
    CSClient.RolledBackPastIntersection _ _ourTip _theirTip -> RepromoteDelay 180
  ```
- **Consequence if wrong**: (b) is the enabler for ADV-N-04 — unlimited free rollbacks are what
  let one peer stream unboundedly many equivocated siblings.
- **Test vector**: `MsgRollBackward` to the current candidate tip, 100 000 times in a row.
  Required: no disconnect, no historicity error, no rate limit. Then `MsgRollBackward` to a
  point before the candidate anchor: required behaviour is `MsgDone` on ChainSync only, with
  BlockFetch and TxSubmission2 on the same connection still running.
- **Existing catalogue entry**: sharpens SEL-60.
- **Already bounded by**: for (a), the 180 s repromotion delay. For (b), nothing.

### ADV-N-25: `MsgIntersectFound` need only name a point on our fragment, not one of the points we offered
- **Severity**: INTEROP
- **Deviation**: MAY-HARDEN — checking the reply against the offered point set is a low-risk
  tightening an honest server never trips, but it is still a divergence from
  `attemptRollback`'s fragment-membership test; make it deliberate and record which side
  Bean took.
- **Threat class**: PROTOCOL-ABUSE
- **Reachable from**: ChainSync. Reply to `MsgFindIntersect` with any point on our current chain
  fragment other than the ~18 fibonacci-spaced offsets we sent.
- **Behaviour**: the check is `attemptRollback` = `AF.rollback (castPoint p) frag`, which
  accepts any point within the fragment bounds. The in-source comment asserts a stronger
  property than the code enforces.
- **Naive-implementation trap**: an implementation that checks membership in the *offered* set
  (the natural reading of the comment) is stricter than the reference. That is probably safe —
  an honest server has no reason to answer with an unoffered point — but it is a divergence, and
  it should be a deliberate one.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Client.hs:1128-1140`
  ```haskell
            Nothing ->
              -- The @intersection@ is not on our fragment, even
              -- though we sent only points from our fragment to find
              -- an intersection with. The node must have sent us an
              -- invalid intersection point.
              disconnect $
                InvalidIntersection intersection (ourTipFromChain ourFrag) theirTip
  ```
  Contrast the CSJ path, which *is* exact: `Client.hs:1324-1336`, `pt == dynamoTipPt` else
  `throwIO InvalidJumpResponse`.
- **Consequence if wrong**: minimal on its own — the peer must already know a hash on our chain,
  so it gains at most a differently-anchored candidate. Report it because the comment misleads.
- **Test vector**: offer 18 points; reply `MsgIntersectFound` with a 19th point that lies on our
  fragment. Required (reference): accepted. Required (hardened, if you choose to diverge):
  `InvalidIntersection`. Pick one and document it.
- **Existing catalogue entry**: NONE.
- **Already bounded by**: fragment membership.

### ADV-N-26: `CandidateTooSparse` disconnects an honest peer whose chain has a slot gap larger than a forecast window
- **Severity**: INTEROP
- **Deviation**: MAY-HARDEN — a ChainSync disconnect decision, not a verdict; but the
  reference check is already over-tight and upstream-marked for removal, so reproduce it as
  pinned and invent no sparseness rule of Bean's own.
- **Threat class**: PROTOCOL-ABUSE (self-inflicted eclipse)
- **Reachable from**: any peer whose chain legitimately contains a long empty-slot run — and,
  adversarially, a peer that positions itself so that we block at the horizon.
- **Behaviour**: when the client blocks at the forecast horizon it additionally requires the
  peer's fragment to be preferable to our selection, and throws `CandidateTooSparse` otherwise.
  The code flags its own cost and the check is marked for removal.
- **Naive-implementation trap**: this is one to *not* implement eagerly. A reimplementation that
  invents its own sparseness rule will disconnect peers the Haskell keeps, or vice versa.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Client.hs:1830-1841`
  ```haskell
    -- In particular, this means that we will disconnect from peers who offer us
    -- a chain containing a slot gap larger than a forecast window.
    ...
    -- TODO: remove this entire check, see https://github.com/tweag/cardano-peras/issues/64
  ```
- **Consequence if wrong**: losing honest peers, which is an eclipse the attacker did not have
  to pay for.
- **Test vector**: serve a valid chain with a 4 000-slot empty gap while our selection is
  behind. Required: reproduce the reference decision exactly, whichever it is at the pinned
  version.
- **Existing catalogue entry**: NONE.
- **Already bounded by**: n/a — this *is* the bound, and it is over-tight.

### ADV-N-27: Byron relaxes both the block-number and the slot-number monotonicity rules, so duplicate-looking headers must be accepted
- **Severity**: INTEROP
- **Deviation**: MUST-INHERIT — this is header validation: an EBB shares its predecessor's
  block number and its successor shares the EBB's slot, so strict monotonicity rejects real
  mainnet blocks and Bean cannot sync from genesis at all.
- **Threat class**: PROTOCOL-ABUSE (self-inflicted eclipse)
- **Reachable from**: replaying the Byron portion of the chain during bulk sync.
- **Behaviour**: the default `expectedNextBlockNo = succ` and `minimumNextSlotNo = succ`
  (`HeaderValidation.hs:324, 342`) are overridden for Byron: an EBB shares its block number with
  its predecessor, and a regular block following an EBB shares the EBB's slot.
- **Naive-implementation trap**: an implementation that hard-codes "strictly increasing slot,
  block number exactly +1" cannot sync mainnet from genesis at all. This is a hard bulk-sync
  blocker, not a subtle divergence.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Ledger/HeaderValidation.hs:43-52` — the
  `(IsNotEBB, IsEBB) -> b` and `(IsEBB, IsNotEBB) -> s` cases.
- **Consequence if wrong**: cannot sync. Also worth noting alongside: `prevBlockNo` in
  `Storage/ChainDB/Impl/Paths.hs:349-362` carries an in-code caveat that consecutive EBBs make
  its prediction *silently wrong* rather than throwing.
- **Test vector**: replay Byron blocks around any epoch boundary. Required: EBB and its
  successor are both accepted.
- **Existing catalogue entry**: sharpens SEL-21 and SEL-22.
- **Already bounded by**: n/a.

### ADV-N-28: Diffusion pipelining deliberately forgives an invalid block at the candidate tip
- **Severity**: INTEROP
- **Deviation**: MAY-HARDEN — peer punishment, not block validity: the invalid block is
  rejected either way, but disconnecting on an invalid *tip* drops honest peers on every
  contested slot, which is exactly what pipelining forgiveness exists to prevent.
- **Threat class**: PROTOCOL-ABUSE
- **Reachable from**: BlockFetch delivering one ledger-invalid block whose *parent* is valid,
  with `DiffusionPipeliningOn` (the Cardano default).
- **Behaviour**: `InvalidBlockPunishment.branch` disconnects unconditionally for an invalid
  *prefix* but, when pipelining is on, applies `pipeliningPunishment` for the block itself,
  which forgives it if it is better than the previous invalid block from that peer. Symmetrically
  `invalidBlockRejector` skips the candidate tip and `checkKnownInvalid` only scrutinises
  `headerPrevHash`.
- **Naive-implementation trap**: an implementation that disconnects on any invalid block will
  drop honest peers that pipelined a block whose validity they had not yet confirmed — this is
  exactly what diffusion pipelining is for. Getting this wrong costs peers during every
  contested slot.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/BlockFetch/ClientInterface.hs:216-224`
  ```haskell
        let punishment = InvalidBlockPunishment.branch $ \case
              -- invalid parents always cause a disconnect
              InvalidBlockPunishment.BlockPrefix -> disconnect
              -- when pipelining, we forgive an invalid block itself if it's
              -- better than the previous invalid block this peer delivered
              InvalidBlockPunishment.BlockItself -> case enabledPipelining of
                DiffusionPipeliningOff -> disconnect
                DiffusionPipeliningOn -> pipeliningPunishment bcfg (getHeader blk) disconnect
  ```
- **Consequence if wrong**: peer loss under normal operation, or (in the other direction)
  tolerating an attacker that feeds a stream of invalid tips. The upstream TODO at
  `ClientInterface.hs:209-215` acknowledges the residual.
- **Test vector**: deliver one invalid block at the tip whose parent is valid, twice, the second
  strictly better by the tiebreaker. Required: not disconnected.
- **Existing catalogue entry**: NONE.
- **Already bounded by**: `pipeliningPunishment`'s "better than the previous" rule.

### ADV-N-29: The handshake holds an unauthenticated connection for 20 s in query mode, and the node-to-client handshake has no time limit at all
- **Severity**: COSMETIC
- **Deviation**: MAY-HARDEN — handshake timeouts are peer handling: shorten the 20 s query
  hold freely, but do not put the node-to-node limit on the node-to-client handshake, which
  breaks slow local clients.
- **Threat class**: PROTOCOL-ABUSE
- **Reachable from**: `MsgProposeVersions` with `query = true`, then silence.
- **Behaviour**: after answering `MsgQueryReply` the server holds the connection for
  `handshake_QUERY_SHUTDOWN_DELAY = 20` s
  (`framework/lib/Ouroboros/Network/Protocol/Handshake.hs:282-283`, used at
  `ConnectionHandler.hs:456-457`). Node-to-node uses `timeLimitsHandshake` (`shortWait = 10` s
  per state); node-to-client uses `noTimeLimitsHandshake`
  (`cardano-diffusion/lib/Cardano/Network/NodeToClient.hs:244, 293`).
- **Naive-implementation trap**: implementing the NTC handshake with the NTN time limit will
  break slow local clients; implementing NTN without it leaves an unauthenticated hold.
- **Evidence**: as cited. Handshake byte limit is `maxTransmissionUnit = 4 * 1440 = 5760` for
  both states (`framework/lib/Ouroboros/Network/Protocol/Handshake/Codec.hs:51-65`).
- **Consequence if wrong**: 20 s × one inbound slot per query, plus the 60 s TIME-WAIT. Combined
  with ADV-N-18 this is the cheapest way to hold the inbound table. That peer is otherwise
  harmless.
- **Test vector**: `query = true` handshake, read the reply, then hold the socket. Required: the
  connection is closed at 20 s.
- **Existing catalogue entry**: sharpens NET-15 and NET-53.
- **Already bounded by**: the 20 s delay and the 512-connection limit.

### ADV-N-30: Node-to-client mini-protocols have a ~4 GiB mux ingress queue
- **Severity**: INTEROP
- **Deviation**: MAY-HARDEN — a sizing constant on a trusted local socket: choose a bound a
  JVM can survive rather than copying `0xffffffff` into a 4 GiB per-protocol buffer.
- **Threat class**: EXHAUSTION
- **Reachable from**: anything that can open the local node socket. Out of the "hostile remote
  peer" threat model, but in scope for a reimplementation's sizing decisions.
- **Behaviour**: `maximumIngressQueue = 0xffffffff` (0x7fffffff on wasm32) for
  local-chain-sync, local-tx-submission, local-state-query and local-tx-monitor.
- **Naive-implementation trap**: copying this constant into a Java implementation gives a
  4 GiB per-protocol buffer bound; a JVM will OOM long before reaching it, and the OOM will not
  be confined to the connection.
- **Evidence**: `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76/cardano-diffusion/lib/Cardano/Network/NodeToClient.hs:192-200`
  ```haskell
  maximumMiniProtocolLimits =
      MiniProtocolLimits {
        maximumIngressQueue = 0xffffffff
      }
  ```
- **Consequence if wrong**: the local socket is a trusted interface, so this is a sizing note,
  not an attack. Stated so it is not copied blindly.
- **Test vector**: n/a.
- **Existing catalogue entry**: NONE.
- **Already bounded by**: local socket permissions.

---

## Summary

Counted by the finding's **primary** class (the first one named in its header); secondary
classes are listed separately below the table. 30 findings, ADV-N-01 … ADV-N-30.

| Threat class | Primary | IDs |
|---|---:|---|
| DIVERGENCE | 4 | ADV-N-01, 02, 03, 04 |
| EXHAUSTION | 15 | ADV-N-05, 06, 07, 08, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 30 |
| CRASH | 3 | ADV-N-20, 21, 22 |
| PROTOCOL-ABUSE | 7 | ADV-N-23, 24, 25, 26, 27, 28, 29 |
| ECLIPSE | 1 | ADV-N-09 |

Secondary classes: EXHAUSTION also in 04, 22, 23; CRASH also in 06; ECLIPSE also in 08, 11, 24,
and — as *self-inflicted* eclipse, i.e. a strict implementation dropping honest peers — in 04,
09, 26, 27, 28.

By severity: **2 CONSENSUS-CRITICAL, 15 VALIDITY, 9 INTEROP, 4 COSMETIC.**

Genuinely reachable today, with the mechanism verified end to end in source: ADV-N-01, 02, 03,
04, 05, 07, 08, 09, 10, 11, 12, 13, 14, 15, 16, 18, 19, 20, 23, 24, 25, 26, 27, 28, 29 — 25 of
30. Reachability is qualified for ADV-N-06 (depends on the deployment's `RLIMIT_NOFILE`),
ADV-N-17 (marked **UNVERIFIED**; the missing limit is verified, the practical construction is
not), ADV-N-21 (Genesis mode only, off by default), ADV-N-22 (needs another bug to trigger it)
and ADV-N-30 (local socket, outside the remote-peer model).

**How much of this is genuinely exploitable.** Most of it is not, and it is worth saying so
plainly. The great majority of protocol misbehaviour in this stack ends the same way: the
offending peer's connection is torn down, every other connection and the node itself keep
running, and the attacker has spent a TCP connection and a handshake to achieve nothing. The
consensus rethrow policy is the reason — every `ChainSyncClientException`, every
`BlockFetchProtocolFailure`, every `TxSubmissionProtocolError`, every `ProtocolLimitFailure`,
every `DecoderFailure`, and (via `mempty = ShutdownPeer`) every unclassified `ErrorCall` maps to
`ShutdownPeer`. **Nothing a ChainSync, BlockFetch or TxSubmission peer can send reaches
`ShutdownNode`.** ADV-N-20, ADV-N-21, ADV-N-22 and ADV-N-29 all belong in this bucket: report
them so a Java implementation confines the same failures, not because they are dangerous in the
reference. ADV-N-06 is the one exception worth watching — an `FsError` *is* node-fatal by
design, and file-descriptor exhaustion is a way to manufacture one from the network.

Three things are genuinely different in kind.

The first is **ADV-N-01/02/03**, the chain-order findings. These are not resource problems; they
are correctness problems, they are free for the attacker, they require no invalid data, and
nothing in the stack detects or punishes them. The Conway tiebreaker is deliberately
non-transitive, chain selection is a fold over arrival order rather than a maximum over a set,
the sort key and the admission filter are different relations, and restart is not a fixed point.
An attacker with one elected slot triple gets one attacker-chosen bit of chain identity per
victim. A reimplementation that models selection as "keep candidates, sort, take the best" —
the obvious design — will diverge from the Haskell node on exactly these inputs, and will
additionally crash in Java's TimSort, which validates comparator transitivity at runtime.

The second is **ADV-N-05**, the unbounded `MsgFindIntersect` point list. This one has a real
amplification factor — roughly 2 000× read amplification from a 64 KB message, per connection,
with 512 connections available and no rate limit — and upstream has an in-source `TODO`
acknowledging the missing guard. It is the one finding here where a single unprivileged peer
imposes a cost on us that is orders of magnitude larger than its own.

The third is **ADV-N-12**, the mempool validation asymmetry. A peer can make the node spend up
to 1.5 s of *exclusive mempool-lock* time per transaction, is charged nothing for it (the
transaction is rejected, so it never lands in a block and no fee or collateral is paid), the
rejected work consumes none of the `mempoolTimeoutCapacity` budget, and the network-layer
punishment tops out at a 250 ms claim delay — the peer is never disconnected. The forging
thread reads the same lock. On a block producer this is a production-liveness lever, and the
only thing standing between it and a much worse outcome is a `Maybe MempoolTimeoutConfig` that
every test harness in the tree sets to `Nothing`.

Everything else is untidy rather than exploitable: unbounded-in-principle structures that are
bounded in practice by GC or by the cost of producing valid headers (ADV-N-04, 16, 17), missing
rate limits whose per-request cost is microseconds (ADV-N-19), timeouts that are longer than
they look but still finite (ADV-N-08, 11, 15), and a set of leniencies that matter far more as
*strictness traps* than as attacks — ADV-N-04, 09, 24, 26, 27 and 28 are all places where a
Java implementation that is "more correct" than the Haskell will disconnect honest peers and
eclipse itself. For a from-scratch reimplementation, those leniencies are probably the highest
expected cost in this document, because they will fire in normal operation rather than only
under attack.
