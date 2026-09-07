# NET: Node-to-node / node-to-client mini-protocols — conformance edge cases

Scope: handshake, mux SDU framing, ChainSync, BlockFetch, TxSubmission2, KeepAlive,
PeerSharing, LocalTxMonitor, LocalStateQuery, LocalTxSubmission; wire format, state
machines, versioning, per-state timeouts and byte limits.

## Source provenance (read this first)

**Review status.** Every finding below carries a `**Verified**` bullet recording the
outcome of the adversarial review of 2026-09-03
(`conformance/reviews/review-13-network.md`): 48 findings reviewed, 42 CONFIRMED,
6 CORRECTED (NET-14, NET-30, NET-37, NET-40, NET-41, NET-45), none refuted as a whole,
plus 14 new findings (NET-49 … NET-62) added from its gap analysis.

### Trees the findings were read from

`ouroboros-network` is **not** checked out under `/Users/angerman/Projects/iohk/`.
A complete source tree was located in the nix store and read directly:

```
ON = /nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76
OC = /Users/angerman/Projects/iohk/ouroboros-consensus   (git 0ce94ef21, 2026-09-01)
CN = /Users/angerman/Projects/iohk/cardano-node          (master a38eac60b)
```

`$ON` is the `ouroboros-network` monorepo at git rev `4b3ab76`, i.e. the **development
tip** of:

| Package | Version read | `changelog.d` |
|---|---|---|
| `network-mux` | **0.10.1.0** | unreleased fragments present |
| `ouroboros-network` (`api`, `framework`, `protocols`, `tracing`, `orphan-instances`) | **1.1.0.0** (`CHANGELOG.md` top entry `1.1.0.0 -- 2026-03-12`) | 24 unreleased fragments up to `20260626_194958_karl.fb.knutsson_flaky_sockets.md` |
| `cardano-diffusion` | **1.0.0.0** | unreleased fragments present |

`$OC` is `ouroboros-consensus 4.0.0.0`; `$CN` is `cardano-node` master.

### What remains unconfirmed

**Both `ouroboros-consensus` (`0ce94ef21`) and `cardano-node` master pin
`ouroboros-network ^>= 1.2`** (`$OC/…/ouroboros-consensus.cabal:389, 1137`;
`$CN/cardano-node/cardano-node.cabal:174-182`, which also pins
`cardano-diffusion ^>= 1.1.1`, `network-mux >= 0.8`, `ouroboros-consensus ^>= 4.1`).
The tree read is 1.1.0.0 / 1.0.0.0 / 0.10.1.0 — the tip 1.2 was cut from. **No 1.2
tarball and no CHaP checkout are on disk** (`ls -d /nix/store/*CHaP*` is empty), and both
checkouts' `dist-newstyle/cache/plan.json` are stale (Feb 2026, `ouroboros-network
0.22.x`) and were not used.

Consequently **every tuning constant in this catalogue — timeouts, byte limits, ingress
queue caps — is unconfirmed against the version `cardano-node` actually builds.** Findings
and appendix rows that rest on such a constant are marked inline:

> ⚠ *Constant unconfirmed against `ouroboros-network` 1.2 / `cardano-diffusion` 1.1.1 /
> `network-mux` 0.11; read from the 1.1.0.0 / 1.0.0.0 / 0.10.1.0 tip.*

The affected constants are: `sduTimeout 30`, `sduHandshakeTimeout 10`,
`SDUSize 12_288` / `24_576`, `batch 131_072`, `maxSDUsPerBatch 100`,
`maxTransmissionUnit 5760`, `smallByteLimit 0xffff`, `largeByteLimit 2_500_000`,
`shortWait 10`, `longWait 60`, `minChainSyncTimeout 601`, `maxChainSyncTimeout 911`,
`defaultChainSyncIdleTimeout 3373`, keep-alive `97`/`60`, `KeepAliveInterval 10` (OC),
`ps_POLICY_PEER_SHARE_STICKY_TIME 823`, `ps_POLICY_PEER_SHARE_MAX_PEERS 10`,
`defaultTimeWaitTimeout 60`, `defaultProtocolIdleTimeout 5`,
`local_PROTOCOL_IDLE_TIMEOUT 2`, `local_TIME_WAIT_TIMEOUT 0`,
`handshake_QUERY_SHUTDOWN_DELAY 20`, accepted-connections `384/512/5`,
`chainSyncPipeliningHighMark 300`, `blockFetchPipeliningMax 100`,
`maxUnacknowledgedTxIds 10`, `maxNumTxIdsToRequest 6`, `max_TX_SIZE 65_540`,
`const_MAX_TX_SIZE_DISCREPANCY 32`, and all `maximumIngressQueue` values.

### How much weight to put on each kind of claim

Two things bound the risk of the version gap, and they cut differently for constants and
for wire formats:

1. **Changelog fragments.** Every `changelog.d` fragment in `ouroboros-network`,
   `network-mux` and `cardano-diffusion` was read. **None** of the 24-plus unreleased
   fragments mentions a change to a timeout, byte limit, ingress-queue size, protocol
   number, message tag, version number or CBOR layout. The only protocol-adjacent items
   are the Peras additions (`NodeToNodeV_16`, mini-protocols 16/17, `perasSupport`) and
   "Remove central decision from tx-submission v2"
   (`20260519_133402_karl.fb.knutsson_tx_undecision_main.md`), which changes V2 scheduling
   internals, not the invariants in NET-31/NET-32. This makes the constants *"almost
   certainly unchanged"* — but it is not proof, so they stay marked.
2. **Wire formats are corroborated independently.** Every wire-format claim (tags,
   version integers, HFC envelopes, era indices) is additionally confirmed by the
   `ouroboros-consensus` checkout, which itself targets `^>= 1.2`: its
   `ouroboros-consensus-cardano/cddl/{base,node-to-node/**}.cddl` specs and its
   `ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/*` byte files.
   **Wire-format claims therefore do not depend on the 1.1.0.0 tree at all** and carry
   full weight; only the tuning constants are exposed to the gap.

`sop-extras` (`Data/SOP/Index.hs`) is **not on disk in source form** (only built
`sop-extras-lib-*-0.4.1.{0,1}` outputs). The 0-based `Word8` era index is instead
confirmed by `$OC/ouroboros-consensus-cardano/cddl/base.cddl:11-19` (`ns8` = `[0, byron]`
… `[7, dijkstra]`), by `Serialise (EraIndex xs) = encode . nsToIndex`
(`$OC/…/HardFork/Combinator/Abstract/SingleEraBlock.hs:173-174`), by the
`nsToIndex tx' <= 23` one-byte-uint optimisation
(`$OC/…/HardFork/Combinator/Mempool.hs:319`), and by the golden bytes below.

### Golden data and CDDL, by tree

**`$ON/cardano-diffusion/protocols/cddl/specs/` — mini-protocol grammars (normative):**
`network.base.cddl`, `handshake-node-to-node-v14.cddl`, `handshake-node-to-client.cddl`,
`node-to-node-version-data-v14.cddl`, `node-to-node-version-data-v16.cddl`,
`chain-sync.cddl`, `block-fetch.cddl`, `tx-submission2.cddl`, `keep-alive.cddl`,
`peer-sharing-v14.cddl`, `local-state-query.cddl`, `local-tx-monitor.cddl`,
`local-tx-submission.cddl`, `object-diffusion.cddl`, plus `obsolete/` for v11–v13.
Driver: `$ON/cardano-diffusion/protocols/cddl/Main.hs` (round-trip + `unit_decode*` tests).
All 15 files exist and every line number cited in this catalogue was checked.

**`$OC/ouroboros-consensus-cardano/` — the payloads those grammars declare as `any`.**
This is the half the catalogue originally missed; it fills every `any` hole in
`network.base.cddl` and is directly usable as conformance input:

| Path | Covers |
|---|---|
| `cddl/base.cddl:11-19` | `ns8` — the 0-based era index table (Byron 0 … Dijkstra 7) |
| `cddl/node-to-node/chainsync/header.cddl` | ChainSync `header = ns8<byronHeader, #6.24(bytes .cbor era.header), …>`; Byron header = `[[0\|1, word32], #6.24(…)]` |
| `cddl/node-to-node/blockfetch/block.cddl` | `#6.24(bytes .cbor cardanoBlock)`, `cardanoBlock = byron.block / [2, shelley.block] / … / [8, dijkstra.block]` |
| `cddl/node-to-node/txsubmission2/tx.cddl` | `tx = ns8<byron.transaction, #6.24(bytes .cbor era.transaction), …>` |
| `cddl/node-to-node/txsubmission2/txId.cddl` | `txId = ns8<byronTxId, era.transaction_id, …>`. **Caveat:** its argument list is `… alonzo, conway, dijkstra, babbage`, putting babbage last (own `TODO(geo2a)` at `:1`); the code (`dispatchEncoder`) uses era-list order — babbage 5, conway 6, dijkstra 7. Harmless for validation, since all three ids are `bstr .size 32`, but **do not copy the ordering**. |
| `golden/cardano/CardanoNodeToNodeVersion2/{Header,Block,SerialisedHeader,SerialisedBlock,GenTx,GenTxId}_{Byron_EBB,Byron_regular,Shelley,…,Dijkstra}` | Exact NtN bytes for **every era**. Verified prefixes: `Header_Shelley` `82 01 …`, `Header_Babbage` `82 05 …`, `Header_Conway` `82 06 d8 18 59 03 51 …`, `Header_Dijkstra` `82 07 d8 18 59 03 51 …`, `Header_Byron_EBB` `82 00 82 82 00 18 5e d8 18 58 50 …`, `Header_Byron_regular` `82 00 82 82 01 19 03 65 d8 18 59 02 5e …`, `Block_Byron_EBB` `d8 18 58 57 82 00 …`, `Block_Conway` `d8 18 59 1e 7a 82 07 …`, `Block_Dijkstra` `d8 18 59 03 58 82 08 …`, `GenTx_Conway` `82 06 d8 18 4e …` (19 bytes), `GenTxId_Conway` `82 06 58 20 …`, `GenTxId_Byron` `82 00 82 00 58 20 …` |
| `golden/cardano/QueryVersion{2,3}/CardanoNodeToClientVersion{12..19}/` | NtC query / result goldens per version (NET-40) |
| `test/cardano-test/Test/Consensus/Cardano/{GenCDDLs,Golden,Serialisation}.hs` | the drivers that validate all of the above |
| `golden/cardano/disk/`, `cddl/disk/` | on-disk formats — **out of scope here**; note for the storage catalogue |

Also read (checked out locally, read-only): `$OC` (HFC era envelopes, query encoding,
Cardano version tables) and `$CN` (version gating).

---

### NET-01: Mux SDU header is 8 bytes big-endian; bit 15 is the *sender's* role, not the protocol's

- **Severity**: INTEROP (re-graded CONSENSUS-CRITICAL -> INTEROP on 2026-09-03: the worst outcome is that the node cannot communicate — it fails to connect, stalls, or is disconnected — not that the chain diverges. See the severity rule in conformance/README.md.)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — framing and the direction bit decide how every SDU is routed; the constraint is interoperability rather than consensus, but a wrong bit means Bean cannot talk to any peer.
- **Applies to**: all NtN and NtC versions (framing is unversioned)
- **Behaviour**: every SDU is `[u32be transmission-time][u16be numAndMode][u16be payloadLen][payload]`.
  `numAndMode = miniProtocolNum | (0x8000 if sender is the responder)`. The receiver
  masks with `0x7fff` to get the number and **flips** the direction bit to find its own
  queue: an SDU marked `ResponderDir` is delivered to the receiver's `InitiatorDir`
  mini-protocol instance.
- **Naive-implementation trap**: assuming the bit identifies the *mini-protocol's*
  client/server role (e.g. always 0 for chain-sync because the consumer "is the client"),
  or setting it per message direction. On a full-duplex NtN connection both roles of
  chain-sync run simultaneously, so a wrong bit routes your ChainSync *requests* into the
  peer's ChainSync *client* and it fails to decode.
- **Evidence**: `$ON/network-mux/src/Network/Mux/Codec.hs:43-49`
  ```haskell
        Bin.putWord32be $ unRemoteClockModel $ msTimestamp sdu
        Bin.putWord16be $ putNumAndMode (msNum sdu) (msDir sdu)
        Bin.putWord16be $ fromIntegral $ BL.length $ msBlob sdu
    putNumAndMode :: MiniProtocolNum -> MiniProtocolDir -> Word16
    putNumAndMode (MiniProtocolNum n) InitiatorDir = n
    putNumAndMode (MiniProtocolNum n) ResponderDir = n .|. 0x8000
  ```
  and `$ON/network-mux/src/Network/Mux/Ingress.hs:115-118`
  ```haskell
      case lookupMiniProtocol dispatchTable (msNum sdu)
                              -- Notice the mode reversal, ResponderDir is
                              -- delivered to InitiatorDir and vice versa:
                              (flipMiniProtocolDir $ msDir sdu) of
  ```
  **The in-source haddock comment above `encodeSDU` is inverted and must not be trusted.**
  `$ON/network-mux/src/Network/Mux/Codec.hs:29-32` says
  ```
  -- * @d@: mini-protocol direction (`MiniProtocolDir`):
  --     * 1 - initiator direction
  --     * 0 - responder direction
  ```
  which is the **opposite** of the code at `:47-49` (initiator = `n`, responder =
  `n .|. 0x8000`). The specification agrees with the code, not the comment:
  `$ON/docs/network-spec/mux.tex:97-99` — *"The mode is set to $0$ in segments from the
  initiator, i.e. the side that initially has agency and $1$ in segments from the
  responder."* **Trust the code and `mux.tex`, never the comment above `encodeSDU`** — an
  implementer who "corrects" the implementation to match the haddock inverts the bit and
  misroutes every SDU. See also NET-58.
- **Consequence if wrong**: silently disconnected (decode failure in the wrong protocol
  instance tears down the whole mux).
- **Test vector**: initiator sends ChainSync `MsgRequestNext` at ts `0x01020304`:
  `01 02 03 04 00 02 00 02 | 81 00`. Responder's `MsgAwaitReply`:
  `<ts> 80 02 00 02 | 81 01`. Ground truth is `$ON/docs/network-spec/mux.tex:97-99` plus
  `Codec.hs:47-49`; **do not use `mux.lua` as the oracle** — its
  `min_mini_protocol_num = 1` (`mux.lua:18`) makes the dissector skip handshake SDUs
  (num 0) and its `max = 15` drops the Peras protocols 16/17. `cardano-ping`
  (`$ON/cardano-diffusion/ping/Cardano/Network/Ping.hs`) is a usable second reference.
- **Existing golden data**: `$ON/docs/network-spec/mux.tex:97-99` (normative wording);
  `$ON/network-mux/wireshark-plugin/mux.lua:107-113` (field offsets only — range-limited,
  see above).

### NET-02: A zero-length SDU is a hard decode error ("short SDU")

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: a conforming sender never emits a zero-length SDU, and a peer that receives one drops the connection with no protocol-level reason.
- **Applies to**: all versions (framing), as of this revision of `network-mux`
- **Behaviour**: `decodeSDU` rejects any SDU whose 16-bit length field is `0`. This is a
  `SDUDecodeError`, which propagates out of the bearer read loop and kills the connection.
- **Naive-implementation trap**: a reimplementer will naturally emit a 0-length SDU as a
  keep-the-connection-warm probe, or as the tail of a fragmentation loop when the payload
  size is an exact multiple of the SDU size, or when flushing an empty egress queue.
- **Evidence**: `$ON/network-mux/src/Network/Mux/Codec.hs:58-65`
  ```haskell
         Right (_, _, h) ->
           if mhLength h > 0
             then
               Right $ SDU {
                     msHeader = h
                   , msBlob   = BL.empty
                   }
             else Left $ SDUDecodeError "short SDU"
  ```
- **Consequence if wrong**: peer drops the connection immediately with no protocol-level
  reason; from your side it looks like a random RST.
- **Test vector**: send `00 00 00 00 00 02 00 00` (chain-sync, initiator, len 0) →
  peer closes. Any non-zero length is accepted.
- **Existing golden data**: NONE (framing has no CDDL).

### NET-03: Maximum SDU payload is 12288 bytes on TCP, 24576 on a Windows named pipe

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the 12288-byte fragment size is local egress policy the receiver does not check, so Bean may fragment smaller; exceeding it starves the other mini-protocols and outruns the timeout the SDU size was chosen for.
- **Applies to**: all versions
- **Behaviour**: the egress side fragments each mini-protocol message into SDUs of at most
  `sduSize` bytes; for `makeSocketBearer` that is `SDUSize 12_288`. Node-to-client over a
  unix domain socket uses the *same* socket bearer (12288); only Windows named pipes use
  24576. The header length field is `Word16`, so 65535 is the absolute protocol ceiling,
  but a conforming sender never emits more than 12288 on TCP.
  ⚠ *Constants (12 288, 24 576, 131 072) unconfirmed against `network-mux` 0.11; read from
  the 0.10.1.0 tip.*
- **Naive-implementation trap**: using 65535 (the field maximum) as the fragment size.
  Nothing in the receiver rejects that today — but the 30 s `sduTimeout` is sized for
  `8 + 0xffff` bytes at 17 kbps, and oversized SDUs starve the other mini-protocols
  because the demuxer processes one whole SDU at a time.
- **Evidence**: `$ON/network-mux/src/Network/Mux/Bearer.hs:83-87`
  ```haskell
  makeSocketBearer' egressInterval = MakeBearer $ pureBearer $ \sduTimeout fd rb ->
      socketAsBearer size batch rb sduTimeout egressInterval fd
    where
      size = SDUSize 12_288
      batch = 131_072
  ```
  `$ON/ouroboros-network/framework/lib/Ouroboros/Network/Snocket.hs:450-457` (local bearer
  is the socket bearer on non-Windows); `$ON/network-mux/src/Network/Mux/Egress.hs:199-204`
  (`BL.splitAt (fromIntegral sduSize) d`).
- **Consequence if wrong**: stall / head-of-line blocking of other mini-protocols; latency
  regressions that look like the peer is slow.
- **Test vector**: a 20000-byte BlockFetch `MsgBlock` must appear as two SDUs of 12288 and
  7712 bytes, both with mini-protocol number 3.
- **Existing golden data**: NONE.

### NET-04: SDU read timeout is 30 s but is *not* applied to the first header byte

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — read timeouts are local resource policy and Bean may bound the first-header-byte wait the reference leaves unbounded; the direction that costs is treating a peer legitimately quiet on `MsgAwaitReply` as dead.
- **Applies to**: all versions
- **Behaviour**: `readSocket` blocks with **no timeout** waiting for the first bytes of the
  next SDU header; once any byte of the header has arrived, the remainder of the header
  *and the whole payload* must arrive within `sduTimeout = 30`s. Handshake uses a tighter
  `sduHandshakeTimeout = 10`s. The same `sduTimeout` is applied on the **write** path
  (`$ON/network-mux/src/Network/Mux/Bearer/Socket.hs:189`).
  ⚠ *Constants (30 s, 10 s) unconfirmed against `ouroboros-network` 1.2; read from the
  1.1.0.0 tip.*
- **Naive-implementation trap**: applying a single idle timeout to the whole read loop
  (you then disconnect idle-but-healthy peers), or applying no timeout at all (a peer that
  sends one header byte and stops pins a thread forever).
- **Evidence**: `$ON/network-mux/src/Network/Mux/Bearer/Socket.hs:73-77`
  ```haskell
          -- Wait for the first part of the header without any timeout
          h0 <- recvAtMost True Mx.msHeaderLength
          -- Optionally wait at most sduTimeout seconds for the complete SDU.
          r_m <- timeout sduTimeout $ recvRem h0
  ```
  `$ON/ouroboros-network/framework/lib/Ouroboros/Network/ConnectionHandler.hs:94-102`
  (`sduTimeout = 30`, `sduHandshakeTimeout = 10`).
- **Consequence if wrong**: you disconnect healthy peers (they legitimately go quiet on
  `MsgAwaitReply`), or you leak connections.
- **Test vector**: send an SDU header, then 1 byte of a 100-byte payload, then nothing →
  peer must close after ~30 s (~10 s during handshake).
- **Existing golden data**: NONE.

### NET-05: An SDU for a mini-protocol number that was not negotiated kills the connection

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: the negotiated set is the dispatch table on both sides, so Bean must not send on a protocol that negotiated off; how Bean reacts to a peer that does is its own peer handling.
- **Applies to**: all NtN/NtC versions
- **Behaviour**: the demuxer's dispatch table is built from the *negotiated* mini-protocol
  set. An SDU with an unknown number throws `UnknownMiniProtocol`; an SDU for a known
  number but an unused direction throws `InitiatorOnly`. Both are fatal for the whole mux,
  not just that protocol.
- **Naive-implementation trap**: speculatively opening PeerSharing (num 10) when
  `peerSharing` negotiated to `PeerSharingDisabled` — the protocol is *not in the table*
  in that case (`Cardano/Network/NodeToNode.hs:314-324`). Same for the Peras protocols
  (16/17) when `perasSupport` negotiated to `PerasUnsupported`.
- **Evidence**: `$ON/network-mux/src/Network/Mux/Ingress.hs:119-121`
  ```haskell
      Nothing   -> throwIO (UnknownMiniProtocol (msNum sdu))
      Just MiniProtocolDirUnused ->
                   throwIO (InitiatorOnly (msNum sdu))
  ```
  `$ON/cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:281-283, 314-324`
  (Peras and PeerSharing are conditional on negotiated version data).
- **Consequence if wrong**: peer bans/drops you; you never learn why.
- **Test vector**: negotiate NtN v14 with `peerSharing = 0`, then send
  `<ts> 00 0a 00 02 81 02` → connection closes.
- **Existing golden data**: NONE.

### NET-06: Exceeding a mini-protocol's ingress queue limit kills the connection, not just the protocol

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — Bean's own ingress caps are local resource policy and may be tighter, but the reference's values are the budget Bean's *pipelining* must stay inside, since the peer enforces its own and an overrun kills the whole mux.
- **Applies to**: all NtN versions
- **Behaviour**: the demuxer accumulates undelivered payload per (protocol, direction). If
  the accumulated length would exceed `maximumIngressQueue`, it throws
  `IngressQueueOverRun`. With defaults: ChainSync `300*1400*1.1 = 462000`,
  BlockFetch `max(20971540, 100*90112)*1.1 = 23068694`, TxSubmission2
  `10*(44+65540)*1.1 = 721424`, KeepAlive `1408`, PeerSharing `5760`
  (PeerSharing has **no** safety margin added). Note the `div` in
  ``addSafetyMargin x = x + x `div` 10`` is *integer* division; all the values above are
  exact.
  ⚠ *All ingress-queue caps unconfirmed against `cardano-diffusion` 1.1.1; read from the
  1.0.0.0 tip.*
- **Naive-implementation trap**: pipelining more aggressively than the peer's queue allows
  — e.g. answering a BlockFetch range with blocks faster than the client drains, or
  pipelining 400 ChainSync requests because "the limit is per message".
- **Evidence**: `$ON/network-mux/src/Network/Mux/Ingress.hs:122-134`
  ```haskell
      Just (MiniProtocolDispatchInfo q qMax) ->
        atomically $ do
          len :!: buf <- readTVar q
          let !len' = len + BL.length (msBlob sdu)
          if len' <= fromIntegral qMax
              then do ...
              else throwSTM $ IngressQueueOverRun (msNum sdu) (msDir sdu)
  ```
  limits: `$ON/cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:344-345, 366-367,
  434-435, 441, 452`; margin `:328` (`addSafetyMargin x = x + x \`div\` 10`).
- **Consequence if wrong**: silently disconnected mid-sync.
- **Test vector**: with KeepAlive negotiated, send **one** SDU of 1409 payload bytes —
  `<ts> 00 08 05 81 <1409 bytes>` (protocol 8, initiator, length field `05 81`) → the peer
  throws `IngressQueueOverRun` deterministically, because a single SDU is appended to the
  queue atomically (`Ingress.hs:122-134`) and `1409 > 1408`. A 1408-byte SDU is accepted.
  Do **not** test this by "sending 1409 bytes without the peer reading": the responder is
  started on demand and drains the queue, so that formulation is racy.
- **Existing golden data**: NONE.

### NET-07: NodeToNode version numbers are exactly 14, 15, 16 — and 16 is not advertised by default

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: the codec accepts exactly 14, 15 and 16, and a stock mainnet node offers only {14, 15}, so requiring 16 means never connecting.
- **Applies to**: NtN
- **Behaviour**: `nodeToNodeVersionCodec` encodes/decodes only `TInt 14`, `TInt 15`,
  `TInt 16`. 14 = Plomin HF (mandatory on mainnet since 2025-01-29), 15 = SRV support,
  16 = Peras support (experimental). Consensus maps all three to
  `CardanoNodeToNodeVersion2`. `latestReleasedNodeVersion` is `(Just NodeToNodeV_15, Just
  NodeToClientV_23)`, and `cardano-node` truncates the advertised map at that unless
  `ExperimentalProtocolsEnabled` is set — so a stock mainnet node offers **only {14,15}**.
- **Naive-implementation trap**: offering 16 unconditionally (harmless — highest-common
  picks 15), or *requiring* 16 (you will never connect to a stock node), or assuming that
  because v16 exists you may put the 5th field in the version data at v15.
- **Evidence**: `$ON/cardano-diffusion/api/lib/Cardano/Network/NodeToNode/Version.hs:100-106`
  ```haskell
      encodeTerm NodeToNodeV_14 = CBOR.TInt 14
      encodeTerm NodeToNodeV_15 = CBOR.TInt 15
      encodeTerm NodeToNodeV_16 = CBOR.TInt 16
      decodeTerm (CBOR.TInt 14) = Right NodeToNodeV_14
      decodeTerm (CBOR.TInt 15) = Right NodeToNodeV_15
      decodeTerm (CBOR.TInt 16) = Right NodeToNodeV_16
  ```
  `OC/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:441-446, 460`;
  `cardano-node/src/Cardano/Node/Run.hs:555-565`.
- **Consequence if wrong**: cannot connect.
- **Test vector**: propose `{16: [...]}` only to a stock node → it replies
  `MsgRefuse (VersionMismatch [14,15] [])` = `82 02 82 00 82 0e 0f`.
- **Existing golden data**: `.../cddl/specs/handshake-node-to-node-v14.cddl:21-25`.

### NET-08: NodeToClient version numbers have bit 15 set: 16→32784 … 23→32791

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: CLIENT-CONTRACT — the NtC version codec is what every wallet and `cardano-cli` speaks: bit 15 is what keeps an NtN client off the socket, and an integer without it is silently skipped, leaving a misleading refusal.
- **Applies to**: NtC
- **Behaviour**: `nodeToClientVersionCodec` encodes version *n* as `TInt (n .|. 0x8000)`
  and refuses any integer without bit 15 set. Supported: 16..23 → 32784..32791.
  This is deliberate so that pointing an NtN client at an NtC socket fails in handshake.
- **Naive-implementation trap**: sending `TInt 16` on the NtC socket. The peer's
  `decodeTerm` returns `Left`, `decodeVersions` **silently skips** the entry
  (see NET-13), the version map ends up empty, and you get
  `MsgRefuse (VersionMismatch <server versions> [])` with no hint that the problem was
  the missing bit.
- **Evidence**: `$ON/cardano-diffusion/api/lib/Cardano/Network/NodeToClient/Version.hs:96-125`
  ```haskell
          enc :: Int -> CBOR.Term
          enc = CBOR.TInt . (`setBit` nodeToClientVersionBit)
          dec (CBOR.TInt x) | x `testBit` nodeToClientVersionBit
                            = Right (x `clearBit` nodeToClientVersionBit)
                            | otherwise
                            = Left (unknownTag x)
      -- The 16th bit to distinguish `NodeToNodeVersion` and `NodeToClientVersion`.
      nodeToClientVersionBit = 15
  ```
- **Consequence if wrong**: cannot connect; refusal reason is misleading.
- **Test vector**: propose v23 with mainnet magic and `query=false`:
  `82 00 a1 19 80 17 82 1a 2d 96 4a 09 f4`.
- **Existing golden data**: `.../cddl/specs/handshake-node-to-client.cddl:21-23`
  (`versionNumber = 32784 / 32785 / ... / 32791`).

### NET-09: NtN `VersionData` gains a 5th field at v16 only; sending 4 fields at v16 (or 5 at v15) is a decode error

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: the version data is itself versioned and the decoder rejects both a missing and an extra trailing field, so there is no forward-compatible encoder to write.
- **Applies to**: NtN v14–v16
- **Behaviour**: `nodeToNodeCodecCBORTerm` is *versioned*. For v14/v15 the term is
  `[networkMagic:uint, initiatorOnly:bool, peerSharing:0..1, query:bool]`; for v16 it is
  that plus `perasSupport:bool`. The decoder matches the 4-element prefix and then
  requires the tail to be exactly `[]` for <v16 and exactly `[TBool _]` for >=v16 —
  anything else is `Left`. So this is **not** a "decoder must tolerate extra fields"
  situation: extra fields are rejected.
- **Naive-implementation trap**: writing one version-independent encoder that always emits
  5 fields (breaks v14/v15), or always 4 (breaks v16); or assuming forward-compatible
  trailing fields are ignored.
- **Evidence**: `$ON/cardano-diffusion/api/lib/Cardano/Network/NodeToNode/Version.hs:217-223`
  ```haskell
            decodePerasSupportOptional = \case
              []                        | version <  NodeToNodeV_16 -> pure PerasUnsupported
              [CBOR.TBool perasSupport] | version >= NodeToNodeV_16 -> pure $
                if perasSupport then PerasSupported else PerasUnsupported
              l -> err $ "invalid encoding for perasSupport given the version " <> show version <> ": " <> show l
  ```
  and `:177-189` (encoder appends the 5th element only for `version >= NodeToNodeV_16`).
- **Consequence if wrong**: `MsgRefuse (HandshakeDecodeError v "...")` → cannot connect.
- **Test vector**: mainnet magic 764824073, `InitiatorAndResponder`, PeerSharing off,
  query off:
  - v14/v15 data: `84 1a 2d 96 4a 09 f4 00 f4`
  - v16 data: `85 1a 2d 96 4a 09 f4 00 f4 f4`
- **Existing golden data**: `.../cddl/specs/node-to-node-version-data-v14.cddl:5`,
  `node-to-node-version-data-v16.cddl:5`.

### NET-10: `initiatorOnlyDiffusionMode` is a bool where `true` means initiator-only, and negotiation takes the `min`

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: the polarity of the bool and the `min`/`<>`/`||` combinators decide which protocols each side opens, and disagreeing opens a responder against an initiator-only peer.
- **Applies to**: NtN all
- **Behaviour**: the field encodes `InitiatorOnlyDiffusionMode -> True`,
  `InitiatorAndResponderDiffusionMode -> False`. Negotiation takes
  `diffusionMode local \`min\` diffusionMode remote` (the `Ord` on `DiffusionMode`), i.e.
  the connection is duplex only if **both** sides say `False`. `peerSharing` is combined
  with `<>` (both must be enabled), `query` with `||` (either side asking triggers query
  mode), `perasSupport` with `min`.
- **Naive-implementation trap**: reading the bool as "I am a responder" (inverted), or
  assuming the *server's* value in `MsgAcceptVersion` is a straight echo of yours. The
  server sends back the *agreed* data, which may differ from what you proposed; the client
  then re-runs `acceptableVersion` on it and refuses locally with
  `InvalidServerSelection` if it disagrees.
- **Evidence**: `$ON/cardano-diffusion/api/lib/Cardano/Network/NodeToNode/Version.hs:134-144`
  ```haskell
      acceptableVersion local remote
        | networkMagic local == networkMagic remote
        = let acceptedDiffusionMode = diffusionMode local `min` diffusionMode remote
              acceptedPerasSupport = perasSupport local `min` perasSupport remote
           in Accept NodeToNodeVersionData
                { networkMagic = networkMagic local
                , diffusionMode = acceptedDiffusionMode
                , peerSharing = peerSharing local <> peerSharing remote
                , query = query local || query remote
  ```
  client-side re-check: `$ON/ouroboros-network/framework/lib/Ouroboros/Network/Protocol/Handshake/Client.hs:161-172`.
- **Consequence if wrong**: you open responder-side protocols against an initiator-only
  peer → `InitiatorOnly` mux error (NET-05) → disconnected.
- **Test vector**: propose `diffusionMode=False`, peer proposes `True` → accepted data has
  `True` (the `min`); you must then run initiator-only over that connection.
- **Existing golden data**: `.../cddl/specs/node-to-node-version-data-v14.cddl:9`.

### NET-11: Version negotiation is "greatest common key", and the *client* also validates the server's choice

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: greatest-common-key, and the client's own re-validation of the server's choice, must match or the two sides run mini-protocols at different versions.
- **Applies to**: NtN + NtC
- **Behaviour**: `acceptOrRefuse` intersects the proposed map with the local map and takes
  `Map.lookupMax` — the numerically **highest** common version. If the intersection is
  empty → `VersionMismatch <our versions> <undecodable raw tags>`. If the version data
  fails to decode → `HandshakeDecodeError`. If `acceptableVersion` says no →
  `Refused`. Those are the only three refusal reasons.
- **Naive-implementation trap**: picking the highest version *you* support that is <= the
  peer's highest (wrong when version sets are non-contiguous); or, as the client, blindly
  accepting whatever `MsgAcceptVersion` names. The reference client rejects a version it
  did not propose (`NotRecognisedVersion`) — locally, **without telling the peer** — so
  the peer sees only a closed connection.
- **Evidence**: `$ON/ouroboros-network/framework/lib/Ouroboros/Network/Protocol/Handshake/Client.hs:201-222`
  ```haskell
      case lookupGreatestCommonKey versionMap (getVersions versions) of
        Nothing -> Left $ VersionMismatch (Map.keys $ getVersions versions) []
        Just (vNumber, (vParams, Version app vData)) ->
          case decodeData vNumber vParams of
            Left err -> Left (HandshakeDecodeError vNumber err)
            Right vData' -> case acceptVersion vData vData' of
              Accept agreedData -> Right (app agreedData, vNumber, agreedData)
              Refuse err -> Left (Refused vNumber err)
  lookupGreatestCommonKey l r = Map.lookupMax $ Map.intersectionWith (,) l r
  ```
  and `:149-152` (`NotRecognisedVersion` when the server names a version we did not offer).
- **Consequence if wrong**: cannot connect; or you connect at a version whose codecs you
  then get wrong.
- **Test vector**: you offer {14,16}, peer offers {14,15} → agreed 14.
- **Existing golden data**: `$ON/ouroboros-network/protocols/tests-lib/Ouroboros/Network/Protocol/Handshake/Test.hs`.

### NET-12: Handshake message tags: Propose=0(len2), Accept=1(len3), Refuse=2(len2), QueryReply=3(len2)

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: the decoder dispatches on `(state, key, len)`, so a correct tag with a wrong list length is still a hard failure.
- **Applies to**: NtN + NtC
- **Behaviour**: exact encodings —
  `MsgProposeVersions`: `encodeListLen 2, encodeWord 0, <map>`;
  `MsgAcceptVersion`: `encodeListLen 3, encodeWord 1, <versionTerm>, <dataTerm>`;
  `MsgRefuse`: `encodeListLen 2, encodeWord 2, <refuseReason>`;
  `MsgQueryReply`: `encodeListLen 2, encodeWord 3, <map>`.
  The decoder dispatches on `(state, key, len)` — a wrong list length is a decode failure
  even with a correct tag. `MsgReplyVersions` has **no distinct tag**: it is tag 0 decoded
  in `StConfirm` (simultaneous open).
- **Naive-implementation trap**: emitting `MsgAcceptVersion` with `encodeListLen 2` and a
  nested pair, or treating tag 0 in `StConfirm` as a protocol error rather than the
  simultaneous-open reply.
- **Evidence**: `$ON/ouroboros-network/framework/lib/Ouroboros/Network/Protocol/Handshake/Codec.hs:121-147, 156-179`
  ```haskell
        case (stok, key, len) of
          (SingPropose, 0, 2) -> ... MsgProposeVersions vMap
          (SingConfirm, 0, 2) -> ... MsgReplyVersions vMap
          (SingConfirm, 1, 3) -> ... MsgAcceptVersion
          (SingConfirm, 2, 2) -> ... MsgRefuse
          (SingConfirm, 3, 2) -> ... MsgQueryReply
  ```
- **Consequence if wrong**: cannot connect.
- **Test vector**: NtN accept of v14 on mainnet:
  `83 01 0e 84 1a 2d 96 4a 09 f4 00 f4`.
- **Existing golden data**: `.../cddl/specs/handshake-node-to-node-v14.cddl:10-14`.

### NET-13: `versionTable` must be a **definite-length map with strictly ascending keys**; unknown keys are skipped silently

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability in both directions: Bean must emit a definite, strictly ascending map, and must skip unknown keys rather than fail, or it refuses peers the reference accepts.
- **Applies to**: NtN + NtC
- **Behaviour**: `decodeVersions` calls `CBOR.decodeMapLen` (definite only) and then, for
  each entry, requires `next > prev` where `prev` is the previous **recognised** key.
  Unrecognised version numbers are dropped without error (`Left _ -> go (pred l) prev vs`)
  — note `prev` is *not* advanced for a skipped key, so a skipped key does not relax the
  ordering constraint on the next recognised one. Violating the ordering is a hard
  `fail "codecHandshake.Propose: unordered version"`.
- **Naive-implementation trap**: emitting an indefinite-length map (`bf ... ff`), or
  emitting versions in the order they appear in your config, or in *descending* order
  ("best first" is a very natural instinct).
- **Evidence**: `$ON/ouroboros-network/framework/lib/Ouroboros/Network/Protocol/Handshake/Codec.hs:221-234`
  ```haskell
    go 0  _     !vs = return $ Map.fromDistinctAscList $ reverse vs
    go !l !prev !vs = do
      vNumberTerm <- CBOR.decodeTerm
      vParams <- CBOR.decodeTerm
      case decodeTerm versionNumberCodec vNumberTerm of
        Left _        -> go (pred l) prev vs
        Right vNumber -> do
          let next = Just vNumber
          unless (next > prev) $ fail "codecHandshake.Propose: unordered version"
  ```
  CDDL notes the same: `.../cddl/specs/handshake-node-to-client.cddl:16-18`
  ("Entries must be sorted by version number. … The codec only accepts definite-length maps.")
- **Consequence if wrong**: cannot connect; a `fail` in the handshake decoder produces a
  bare connection close, not a `MsgRefuse`.
- **Test vector**: `82 00 a2 0f 84 ... 0e 84 ...` (15 before 14) → decode failure/close.
  Correct: `82 00 a2 0e 84 ... 0f 84 ...`.
- **Existing golden data**: CDDL above; `$ON/cardano-diffusion/protocols/cddl/Main.hs`
  mentions a `handshakeFix` used to sort in tests.

### NET-14: Handshake byte limit 5760 on both suites; the 10 s per-state time limit is **NtN only**

- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-03 — the 10 s handshake time limit is NtN-only; NtC uses `noTimeLimitsHandshake`
- **Deviation**: MUST-INHERIT — the 5760-byte cap is applied by the peer to Bean's proposal with no way to opt out; only whether Bean itself times an NtC handshake out is local, and a 10 s cutoff there rejects conforming clients (NET-53).
- **Applies to**: byte limit — NtN + NtC; time limit — **NtN only**
- **Behaviour**: `byteLimitsHandshake` = `4 * 1440 = 5760` for both `StPropose` and
  `StConfirm` **on NtN and NtC**; it is applied unconditionally inside
  `runHandshakeClient` / `runHandshakeServer`, so there is no way to opt out of it.
  `timeLimitsHandshake` (`shortWait` = 10 s per state) is applied **on NtN only**; NtC
  uses `noTimeLimitsHandshake`, so a slow NtC client is bounded only by the 10 s SDU
  timeout after its first header byte (`sduHandshakeTimeout`, NET-04). Exceeding the byte
  limit throws `ExceededSizeLimit`; exceeding the NtN time limit throws
  `ExceededTimeLimit`. Both close the connection with no message to the peer.
  ⚠ *Constants (5760, 10 s) unconfirmed against `ouroboros-network` 1.2 /
  `cardano-diffusion` 1.1.1; read from the 1.1.0.0 / 1.0.0.0 tip.*
- **Naive-implementation trap**: proposing a large historical version table, or padding
  the version data; also, taking >10 s to compute your NtN reply. And, on the test side,
  asserting that an NtC peer closes the connection after 10 s in `StPropose` — it does
  not; nothing at the protocol layer times an NtC handshake out (see NET-53).
- **Evidence**: `$ON/ouroboros-network/framework/lib/Ouroboros/Network/Protocol/Handshake/Codec.hs:51-52, 61-64, 83-84`
  ```haskell
  maxTransmissionUnit :: Word
  maxTransmissionUnit = 4 * 1440
      stateToLimit SingPropose = maxTransmissionUnit
      stateToLimit SingConfirm = maxTransmissionUnit
      stateToLimit SingPropose = shortWait
      stateToLimit SingConfirm = shortWait
  ```
  `shortWait = Just 10`: `$ON/ouroboros-network/api/lib/Ouroboros/Network/Protocol/Limits.hs:134-135`.
  Byte limit applied unconditionally:
  `$ON/ouroboros-network/framework/lib/Ouroboros/Network/Protocol/Handshake.hs:173, 220, 273`.
  **Wiring — the part that makes this NtN-only:** `timeLimitsHandshake` is passed only on
  the NtN paths (`$ON/cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:516`;
  `$ON/cardano-diffusion/lib/Cardano/Network/Diffusion.hs:82-91`,
  `haTimeLimits = timeLimitsHandshake`), while NtC passes `noTimeLimitsHandshake` on the
  client (`$ON/cardano-diffusion/lib/Cardano/Network/NodeToClient.hs:244, 293`,
  `ctaHandshakeTimeLimits = noTimeLimitsHandshake`) and on the server
  (`$ON/cardano-diffusion/lib/Cardano/Network/Diffusion.hs:92-101`,
  `haTimeLimits = noTimeLimitsHandshake`). The bearer-level `sduHandshakeTimeout = 10`
  (`$ON/ouroboros-network/framework/lib/Ouroboros/Network/ConnectionHandler.hs:101-102`)
  still applies to NtC once a header byte has arrived.
- **Consequence if wrong**: silently disconnected during handshake; or a conformance suite
  that fails a correct NtC implementation for not timing out.
- **Test vector**: send a `MsgProposeVersions` of 6000 bytes → close without `MsgRefuse`
  (both suites). On NtN, sit silent in `StPropose` for 15 s → close; on **NtC**, the same
  silence is *not* closed by the handshake driver (only the 10 s SDU timeout bites, and
  only after you have sent a partial header).
- **Existing golden data**: NONE.

### NET-15: Query mode: set `query=true`, get `MsgQueryReply`, and the connection is then torn down after 20 s

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: `query` is OR-combined, so a peer can put Bean into query mode, and Bean must answer `MsgQueryReply` rather than wait for an acceptance that never comes.
- **Applies to**: NtN v14+ (`query` field), NtC v16+
- **Behaviour**: if either side's version data has `query = True`, the responder replies
  with `MsgQueryReply <its own full version table>` instead of `MsgAcceptVersion`, and the
  handshake terminates — no mini-protocols are started. The client turns the reply into
  `HandshakeQueryResult (Map vNumber (Either Text vData))`, i.e. per-version data that may
  individually fail to decode. The querying side is expected to hang up;
  `handshake_QUERY_SHUTDOWN_DELAY = 20` seconds bounds how long the connection lingers.
  ⚠ *Constant (20 s) unconfirmed against `ouroboros-network` 1.2; read from the 1.1.0.0
  tip.*
- **Naive-implementation trap**: expecting `MsgAcceptVersion` and then starting chain-sync;
  or setting `query=true` in normal operation (note `query` is OR-combined, so *the peer*
  can force you into query mode).
- **Evidence**: `$ON/ouroboros-network/framework/lib/Ouroboros/Network/Protocol/Handshake/Server.hs:36-44`
  ```haskell
      MsgProposeVersions vMap  ->
        case acceptOrRefuse codec acceptVersion versions vMap of
          Right (_, _, agreedData) | query agreedData ->
            Yield (MsgQueryReply $ encodeVersions encodeData versions)
                  (Done (Right $ decodeQueryResult decodeData vMap))
  ```
  `$ON/ouroboros-network/framework/lib/Ouroboros/Network/Protocol/Handshake.hs:282-283`
  (`handshake_QUERY_SHUTDOWN_DELAY = 20`).
- **Consequence if wrong**: stall (you wait forever for `MsgAcceptVersion`).
- **Test vector**: NtN propose `{14: [764824073, false, 0, true]}` →
  reply begins `82 03 a2 ...` (tag 3 + the peer's own version map).
  **Precondition:** `MsgQueryReply` is produced only on the `Right … | query agreedData`
  branch (`Handshake/Server.hs:36-40`), so the version you propose must be one the peer
  supports *and* the network magic must match. Otherwise you get `MsgRefuse` — `82 02 …`,
  NET-16 — never `82 03`, even with `query = true`. Query tooling that proposes a stale
  version misreads this as a query failure (see NET-54).
- **Existing golden data**: `.../cddl/specs/handshake-node-to-node-v14.cddl:14`.

### NET-16: Refusal reasons: 0=VersionMismatch(list), 1=HandshakeDecodeError, 2=Refused

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: the refusal is the only diagnostic Bean gets, and a mis-shaped `VersionMismatch` leaves it retrying forever against a peer that will never accept it.
- **Applies to**: NtN + NtC
- **Behaviour**: `RefuseReason` is a nested 2- or 3-element array *inside* the
  `MsgRefuse` payload:
  `[0, [ *versionNumber ]]`, `[1, versionNumber, tstr]`, `[2, versionNumber, tstr]`.
  `VersionMismatch` carries only the versions the *sender* supports; the raw undecodable
  tags in the Haskell value (`[Int]`) are **not** transmitted — the encoder drops them
  (`encodeRefuseReason ... (VersionMismatch vs _)`). The decoder reconstructs that `[Int]`
  from version terms it cannot decode.
- **Naive-implementation trap**: encoding the second `[Int]` field of `VersionMismatch`
  (making a 3-element array). Note that getting the `refuseReason` **outer list length**
  wrong is *not* itself rejected: `decodeRefuseReason` discards that length
  (`Handshake/Codec.hs:261`, see NET-45), so a tag-1/2 reason written with length 2
  instead of 3 fails on the **missing `tstr`**, not on the length. The `[Int]` in the
  decoded Haskell value is rebuilt from the version terms the decoder could not decode
  (`Codec.hs:264-270`).
- **Evidence**: `$ON/ouroboros-network/framework/lib/Ouroboros/Network/Protocol/Handshake/Codec.hs:240-254`
  ```haskell
  encodeRefuseReason versionNumberCodec (VersionMismatch vs _) =
           CBOR.encodeListLen 2
        <> CBOR.encodeWord 0
        <> CBOR.encodeListLen (fromIntegral $ length vs)
        <> foldMap (CBOR.encodeTerm . encodeTerm versionNumberCodec) vs
  encodeRefuseReason versionNumberCodec (HandshakeDecodeError vNumber vError) =
           CBOR.encodeListLen 3 <> CBOR.encodeWord 1 ...
  ```
- **Consequence if wrong**: you cannot read the peer's refusal → you retry forever against
  a peer that will never accept you.
- **Test vector**: `MsgRefuse (VersionMismatch [14,15] [])` = `82 02 82 00 82 0e 0f`.
  `MsgRefuse (Refused 14 "nope")` = `82 02 83 02 0e 64 6e 6f 70 65`.
- **Existing golden data**: `.../cddl/specs/handshake-node-to-node-v14.cddl:27-34`.

### NET-17: Mini-protocol IDs: handshake 0, chain-sync 2, block-fetch 3, tx-submission2 4; NtC uses 5/6/7/9; keep-alive 8, peer-sharing 10

- **Severity**: INTEROP (re-graded CONSENSUS-CRITICAL -> INTEROP on 2026-09-03: the worst outcome is that the node cannot communicate — it fails to connect, stalls, or is disconnected — not that the chain diverges. See the severity rule in conformance/README.md.)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: the protocol numbers are the demultiplexing key, shared deliberately between NtN and NtC, and a wrong one is `UnknownMiniProtocol` and a dropped connection.
- **Applies to**: all
- **Behaviour**: the number space is shared between NtN and NtC deliberately so a single
  dissector works for both. There is no protocol 1 in Cardano.
- **Naive-implementation trap**: assuming keep-alive is 5 (it is 8) or local-tx-monitor is
  8 (it is 9); assuming NtC chain-sync is 2 (it is 5).
- **Evidence**: `$ON/ouroboros-network/framework/lib/Ouroboros/Network/Protocol/Handshake.hs:58-59`
  (`handshakeProtocolNum = Mx.MiniProtocolNum 0`);
  `$ON/cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:476, 479, 482, 485, 488, 491, 494`;
  `$ON/cardano-diffusion/lib/Cardano/Network/NodeToClient.hs:123, 126, 129, 132`.
- **Consequence if wrong**: `UnknownMiniProtocol` → disconnected (NET-05).
- **Test vector**: see appendix table (b).
- **Existing golden data**: `$ON/network-mux/wireshark-plugin/mux.lua:18-20` sanity-checks
  the range 1..15.

### NET-18: Responder mini-protocols are `StartOnDemand`; keep-alive is `StartOnDemandAny`

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: responders start on demand, so the initiator must speak first on every mini-protocol or both sides wait for each other forever.
- **Applies to**: NtN, NtC
- **Behaviour**: the responder side of every mini-protocol is started lazily, when the
  *first SDU for that protocol* arrives. KeepAlive is `StartOnDemandAny`: it starts when
  data arrives for **any** on-demand protocol. So merely opening chain-sync causes the
  peer's keep-alive responder to spin up (and its 97 s / 60 s timers to become live).
- **Naive-implementation trap**: waiting for the peer to send you something on a protocol
  before you send — deadlock, because the peer is also waiting. The initiator must speak
  first on every mini-protocol. Also: assuming keep-alive is inert until you send a
  `MsgKeepAlive`.
- **Evidence**: `$ON/cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:308-313`
  ```haskell
                MiniProtocol {
                  miniProtocolNum    = keepAliveMiniProtocolNum,
                  miniProtocolStart  = StartOnDemandAny,
  ```
  semantics: `$ON/network-mux/src/Network/Mux/Types.hs:166-176`.
- **Consequence if wrong**: stall.
- **Test vector**: after handshake, send nothing → peer sends nothing. Send
  `<ts> 00 02 00 02 81 00` → peer's chain-sync responder and keep-alive responder both
  start. **Then the clock is running:** if no `MsgKeepAlive` (e.g. cookie 1 =
  `<ts> 00 08 00 03 82 00 01`) arrives within 97 s, the peer closes the connection
  (`KeepAlive/Codec.hs:105`; `StartOnDemandAny` at
  `$ON/cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:308-313`). See NET-49.
- **Existing golden data**: NONE.

### NET-19: ChainSync message tags and list lengths (agency-sensitive)

- **Severity**: INTEROP (re-graded CONSENSUS-CRITICAL -> INTEROP on 2026-09-03: the worst outcome is that the node cannot communicate — it fails to connect, stalls, or is disconnected — not that the chain diverges. See the severity rule in conformance/README.md.)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: the tag/length table and the agency it encodes are exactly what the peer's decoder matches on.
- **Applies to**: all NtN/NtC versions
- **Behaviour**:
  `MsgRequestNext = [0]` (StIdle→StNext CanAwait, client),
  `MsgAwaitReply = [1]` (StNext CanAwait→StNext MustReply, **server**),
  `MsgRollForward = [2, header, tip]` (StNext any→StIdle),
  `MsgRollBackward = [3, point, tip]`,
  `MsgFindIntersect = [4, points]` (StIdle, client),
  `MsgIntersectFound = [5, point, tip]`, `MsgIntersectNotFound = [6, tip]` (StIntersect),
  `MsgDone = [7]` (StIdle, client).
  Agency: `StIdle = ClientAgency`, `StNext _ = ServerAgency`, `StIntersect = ServerAgency`.
  Decoding is keyed on `(key, len, state)`, so a correct tag in the wrong state fails.
- **Naive-implementation trap**: sending `MsgAwaitReply` twice (only `StNext StCanAwait`
  accepts it — after `MsgAwaitReply` you are in `StMustReply` and may only send
  `MsgRollForward`/`MsgRollBackward`); or sending `MsgDone` while in `StNext`.
  *(Overlap note: the `StNext` sub-state rule is stated in full, with its GADT evidence,
  in **NET-46**; this bullet is the short form. The two findings are kept separate — one
  is the tag/length table, the other the sub-state transition — but say the same thing
  here.)*
- **Evidence**: `$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/ChainSync/Codec.hs:103-136, 146-175`
  ```haskell
        (0, 1, SingIdle) -> return (SomeMessage MsgRequestNext)
        (1, 1, SingNext SingCanAwait) -> return (SomeMessage MsgAwaitReply)
        (2, 3, SingNext tok) -> ... MsgRollForward
        (3, 3, SingNext tok) -> ... MsgRollBackward
        (4, 2, SingIdle) -> ... MsgFindIntersect
        (5, 3, SingIntersect) -> ... MsgIntersectFound
        (6, 2, SingIntersect) -> ... MsgIntersectNotFound
        (7, 1, SingIdle) -> return (SomeMessage MsgDone)
  ```
  agency: `.../ChainSync/Type.hs:177-180`.
- **Consequence if wrong**: silently disconnected (`DecoderFailure`).
- **Test vector**: `81 00` = MsgRequestNext; `81 01` = MsgAwaitReply; `81 07` = MsgDone;
  `82 06 82 80 00` = `MsgIntersectNotFound TipGenesis`.
- **Existing golden data**: `.../cddl/specs/chain-sync.cddl:11-18`.

### NET-20: `MsgFindIntersect` encodes an **empty** point list definite (`0x80`) and a non-empty list **indefinite** (`0x9f…0xff`)

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: Bean's decoder must accept the indefinite form every real node sends for a non-empty intersect list, whatever the stale CDDL comment says; only the encoder has latitude, since the reference decoder takes either form.
- **Applies to**: all
- **Behaviour**: `encodeList` special-cases the empty list to `encodeListLen 0`; anything
  else uses `encodeListLenIndef` + `encodeBreak`. `decodeList` accepts either form
  (`decodeListLenOrIndef`). The CDDL comment in `network.base.cddl:14` ("The codec only
  accepts definite-length list") is **stale/incorrect** for chain-sync — the encoder emits
  indefinite lists.
- **Naive-implementation trap**: trusting the CDDL comment and writing a decoder that
  rejects `0x9f`. Real nodes send `0x9f` for every non-empty intersect request.
- **Evidence**: `$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/ChainSync/Codec.hs:197-207`
  ```haskell
  encodeList _   [] = CBOR.encodeListLen 0
  encodeList enc xs = CBOR.encodeListLenIndef
                   <> Prelude.foldr (\x r -> enc x <> r) CBOR.encodeBreak xs
  decodeList dec = do
    mn <- CBOR.decodeListLenOrIndef
    case mn of
      Nothing -> CBOR.decodeSequenceLenIndef (flip (:)) [] reverse   dec
      Just n  -> CBOR.decodeSequenceLenN     (flip (:)) [] reverse n dec
  ```
  vs `.../cddl/specs/network.base.cddl:14-15`.
- **Consequence if wrong**: cannot sync (first `MsgFindIntersect` fails to decode).
- **Test vector**: `MsgFindIntersect [Origin]` = `82 04 9f 80 ff`;
  `MsgFindIntersect []` = `82 04 80`.
- **Existing golden data**: `.../cddl/specs/chain-sync.cddl:15` + `network.base.cddl:15`
  (comment is wrong; the grammar `[ *point ]` is right).

### NET-21: `Point` is `[]` for origin and `[slot, hash]` for a block; `Tip` is `[point, blockNo]` and origin's blockNo is forced to 0

- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — this is chain data rather than framing: origin as `[]`, and a tip whose block number is forced to 0 at genesis, are how Bean and its peer agree where the chain is.
- **Applies to**: all
- **Behaviour**: `encodePoint Origin = encodeListLen 0`; `encodePoint (At b) =
  encodeListLen 2 <> slot <> hash`. `decodePoint` accepts list length 0 or 2 only.
  `encodeTip = encodeListLen 2 <> encodePoint tipPoint <> encode tipBlockNo`, where for
  `TipGenesis` the block number is written as **0** for backward compatibility, and the
  decoder maps `(GenesisPoint, anything)` back to `TipGenesis` — discarding the block
  number.
- **Naive-implementation trap**: encoding origin as `[0, <zero hash>]`, or round-tripping
  a tip and expecting the block number to survive when the point is origin.
- **Evidence**: `$ON/ouroboros-network/api/lib/Ouroboros/Network/Block.hs:410-415, 304-314, 319-325`
  ```haskell
  encodePoint encodeHash (Point pt) = case pt of
      Origin -> Enc.encodeListLen 0
      At blk -> Enc.encodeListLen 2 <> encode (Point.blockPointSlot blk) <> encodeHash ...
  encodeTip encodeHeaderHash tip = mconcat
      [ Enc.encodeListLen 2 , encodePoint encodeHeaderHash tipPoint , encode tipBlockNo ]
      -- note: 'encodePoint' would encode 'Origin' differently than @'Block' 0@,
      tipBlockNo = fromWithOrigin (BlockNo 0) (getTipBlockNo tip)
  ```
- **Consequence if wrong**: chain-sync decode failure → disconnected; or you mis-compute
  the peer's tip and mis-drive block fetch.
- **Test vector**: `TipGenesis` = `82 80 00`. Tip at slot 1000, blockNo 7 =
  `82 82 19 03 e8 58 20 <32-byte hash> 07`. **Use a 32-byte hash**: Cardano header hashes
  are `OneEraHash` of 32 bytes, so a 1-byte `41 aa` placeholder is not a well-formed
  Cardano `Tip` and will not round-trip against a real node.
- **Existing golden data**: `.../cddl/specs/network.base.cddl` (`point`, `tip` are `any`;
  the concrete shape comes from `Ouroboros.Network.Block`).

### NET-22: ChainSync headers on the wire are `[eraIndex, CBOR-in-CBOR(header)]` — and the era index is **not** the block era tag

- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — consensus, not merely interoperability: an off-by-one era index makes Bean read a Conway header as Babbage, which is chain data understood wrongly rather than a failure to communicate.
- **Applies to**: NtN v14+ with `CardanoNodeToNodeVersion2` (all current versions)
- **Behaviour**: `Header (HardForkBlock xs)` on NtN is `encodeNS`, i.e.
  `[ Word8 eraIndex, <era-specific encoding> ]`, with `eraIndex` = position in the era
  list. For Shelley-based eras the era-specific encoding is
  `wrapCBORinCBOR encodeShelleyHeader` = CBOR tag 24 over a byte string.
  **Blocks** (BlockFetch) use `wrapCBORinCBOR (encodeDiskHfcBlock ccfg)`, whose inner
  envelope is a *different* tag space because Byron occupies **two** tags.

  | Era | **Header** `eraIndex` (`ns8`) | **Block** inner tag |
  |---|---|---|
  | Byron EBB | 0 (with a nested `[0, size]` sub-envelope, below) | 0 (implicit — `byron.block` is emitted bare) |
  | Byron regular | 0 (with a nested `[1, size]` sub-envelope, below) | 1 (implicit — `byron.block` is emitted bare) |
  | Shelley | 1 | 2 |
  | Allegra | 2 | 3 |
  | Mary | 3 | 4 |
  | Alonzo | 4 | 5 |
  | Babbage | 5 | 6 |
  | Conway | 6 | 7 |
  | **Dijkstra** | **7** | **8** |

  So a Conway **header** is prefixed `82 06 …` and a Conway **block** is
  `d818 59xxxx (82 07 …)`; a Dijkstra header is `82 07 …` and a Dijkstra block's inner
  encoding begins `82 08 …`.

  **Byron header envelope (the piece the catalogue previously stopped short of).** Byron
  does not use `wrapCBORinCBOR` directly at index 0: the era-specific payload is itself a
  2-element array of a *nested context* and the tag-24 bytes, so the full NtN Byron header
  is

  ```
  [0, [[0|1, size:word32], #6.24(bytes)]]        -- 0 = EBB (boundary), 1 = regular
  ```

  where `size` is the block-size hint carried in the nested context. Confirmed
  byte-for-byte by the goldens: `Header_Byron_EBB` = `82 00 82 82 00 18 5e d8 18 58 50 …`
  (`[0, [[0, 94], #6.24(80 bytes)]]`) and `Header_Byron_regular` =
  `82 00 82 82 01 19 03 65 d8 18 59 02 5e …` (`[0, [[1, 869], #6.24(606 bytes)]]`).
- **Naive-implementation trap**: reusing one era-tag table for both headers and blocks —
  off by one for every Shelley-and-later era. This is the single most likely silent
  mis-decode in the whole stack. Second most likely: treating the Byron header at index 0
  as a plain `#6.24(…)` like the Shelley-based eras and missing the `[[0|1, size], …]`
  sub-envelope, which makes the first ~4.5 M slots of mainnet unsyncable (see NET-50).
- **Evidence**: header side —
  `OC/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/AcrossEras.hs:133-138`
  ```haskell
  encodeNS es ns = mconcat
      [ Enc.encodeListLen 2
      , Enc.encodeWord8 (nsToIndex ns)
      , hcollapse (hzipWith apFn es ns)
      ]
  ```
  block side —
  `OC/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:168-176`
  ```haskell
      BlockByron   blockByron     ->                encodeDisk ccfgByron    blockByron
      BlockShelley blockShelley   -> prependTag 2 $ encodeDisk ccfgShelley  blockShelley
      ...
      BlockConway  blockConway    -> prependTag 7 $ encodeDisk ccfgConway   blockConway
      BlockDijkstra blockDijkstra -> prependTag 8 $ encodeDisk ccfgDijkstra blockDijkstra
  ```
  Shelley header CBOR-in-CBOR:
  `OC/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Node/Serialisation.hs:163-168`.
  Byron nested-context envelope —
  `OC/ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Node/Serialisation.hs:215-230, 243-248`
  ```haskell
  instance EncodeDiskDepIx (NestedCtxt Header) ByronBlock where
    encodeDiskDepIx _ccfg (SomeSecond (NestedCtxt ctxt)) =
      mconcat [ CBOR.encodeListLen 2
              , case ctxt of
                  CtxtByronBoundary size -> CBOR.encodeWord8 0 <> CBOR.encodeWord32 (getSizeInBytes size)
                  CtxtByronRegular  size -> CBOR.encodeWord8 1 <> CBOR.encodeWord32 (getSizeInBytes size) ]
  ```
  **Both tables are now pinned directly by CDDL and golden bytes, not by inference:**
  `OC/ouroboros-consensus-cardano/cddl/base.cddl:11-19` (`ns8` = `[0, byron]` … `[7,
  dijkstra]`), `cddl/node-to-node/chainsync/header.cddl:1-15` (including
  `byronBoundaryIdx = [0, base.word32]` / `byronRegularIdx = [1, base.word32]`),
  `cddl/node-to-node/blockfetch/block.cddl:3-10` (`cardanoBlock = byron.block / [2,
  shelley.block] / … / [8, dijkstra.block]`), and the goldens under
  `OC/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/`:
  `Header_Conway` = `82 06 d8 18 59 03 51 …`, `Header_Dijkstra` = `82 07 d8 18 59 03 51 …`,
  `Block_Conway` = `d8 18 59 1e 7a 82 07 …`, `Block_Dijkstra` = `d8 18 59 03 58 82 08 …`,
  `Header_Byron_EBB` = `82 00 82 82 00 18 5e d8 18 58 50 …`, `Header_Byron_regular` =
  `82 00 82 82 01 19 03 65 d8 18 59 02 5e …`.
- **Consequence if wrong**: you decode Conway headers as Babbage → header validation fails
  → you treat honest peers as adversarial and disconnect; or you cannot sync at all.
- **Test vector**: `MsgRollForward = [2, header, tip]`. Real Praos headers are ~850–1100
  bytes, so the inner byte string needs a `59` (2-byte) length, **not** `58` — use the
  Conway golden: `83 02 82 06 d8 18 59 03 51 <849 bytes> <tip>`
  (`golden/cardano/CardanoNodeToNodeVersion2/Header_Conway`, 856 bytes total for the
  header term). Dijkstra is byte-identical with `82 07` in place of `82 06`. Byron EBB:
  `83 02 82 00 82 82 00 18 5e d8 18 58 50 <80 bytes> <tip>`.
- **Existing golden data**: `network.base.cddl` declares `header = any`, but
  `OC/ouroboros-consensus-cardano/cddl/node-to-node/chainsync/header.cddl` and
  `.../blockfetch/block.cddl` give the concrete grammar, and
  `OC/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/{Header,Block,SerialisedHeader,SerialisedBlock}_*`
  give exact bytes for every era. Drivers:
  `OC/ouroboros-consensus-cardano/test/cardano-test/Test/Consensus/Cardano/{GenCDDLs,Golden,Serialisation}.hs`.

### NET-23: CBOR-in-CBOR is exactly `tag 24` + a **definite** byte string, and the decoder enforces tag 24

- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: tag 24 over a definite byte string is enforced by the decoder for blocks, headers and transactions alike.
- **Applies to**: all
- **Behaviour**: `wrapCBORinCBOR enc = encodeTag 24 <> encodeBytes (serialise x)`.
  Decoding fails with "expected tag 24 (CBOR-in-CBOR)" for any other tag, and uses
  `decodeBytes` (definite-length byte string) — chunked/indefinite byte strings are not
  produced. This applies to: NtN blocks, NtN Shelley headers, `Serialised`/`SerialisedHeader`
  on the server side, and Shelley transactions (`ShelleyTx` `toCBOR`).
- **Naive-implementation trap**: emitting the header/block inline (no tag 24), or using an
  indefinite byte string for large blocks.
- **Evidence**: `$ON/ouroboros-network/api/lib/Ouroboros/Network/Block.hs:495-504`
  ```haskell
  instance Serialise (Serialised a) where
    encode (Serialised bs) = mconcat [ Enc.encodeTag 24 , Enc.encodeBytes (Lazy.toStrict bs) ]
    decode = do
        tag <- Dec.decodeTag
        when (tag /= 24) $ fail "expected tag 24 (CBOR-in-CBOR)"
        Serialised . Lazy.fromStrict <$> Dec.decodeBytes
  ```
- **Consequence if wrong**: silently disconnected.
- **Test vector**: 3-byte payload `01 02 03` wrapped = `d8 18 43 01 02 03`.
- **Existing golden data**: NONE (declared `any` in CDDL).

### NET-24: ChainSync per-state limits: 65535 bytes everywhere; `MsgAwaitReply` state has a **randomised 601–911 s** timeout

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — these are the deadlines Bean applies to a peer, so the values are local policy; the randomised `MustReply` window exists to desynchronise mass disconnects, and tightening it churns honest peers sitting at the tip.
- **Applies to**: NtN (consensus wiring)
- **Behaviour**: `byteLimitsChainSync` is `smallByteLimit = 0xffff` for *all* active states,
  including `StNext MustReply` (which carries a header + tip). Time limits:
  `StIdle` → `defaultChainSyncIdleTimeout = 3373` s (configurable; `0` means none),
  `StIntersect` → 10 s, `StNext StCanAwait` → 10 s,
  `StNext StMustReply` → **uniform random in [601, 911] seconds** per state entry for an
  untrusted peer, and **no timeout at all** for a peer marked `IsTrustable` in the topology.
  **Which side enforces what matters:** the `StIdle` limit is enforced by the *server*
  against an idle client; the `StNext` / `StIntersect` limits by the *client* against the
  server. The client side receives the peer's trust flag
  (`OC/…/Ouroboros/Consensus/Network/NodeToNode.hs:845`), while the server side always
  passes `IsNotTrustable` (`:885`).
  ⚠ *Constants (3373 s, 601, 911, 10 s, 65535) unconfirmed against `ouroboros-network` 1.2
  / `cardano-diffusion` 1.1.1; read from the 1.1.0.0 / 1.0.0.0 tip. `ChainSyncIdleTimeout`
  is in any case operator-configurable.*
- **Naive-implementation trap**: (a) using a fixed timeout in `MustReply` — the
  randomisation exists specifically to de-synchronise mass disconnects during long empty
  slot streaks; (b) trusting the in-source comment, which still says "the interval 135 –
  269" while the constants are 601 and 911; (c) applying the 10 s `CanAwait` timeout after
  `MsgAwaitReply` — you would disconnect every peer that is simply at the tip.
- **Evidence**: `$ON/cardano-diffusion/protocols/lib/Cardano/Network/Protocol/ChainSync/Codec/TimeLimits.hs:59-86`
  ```haskell
      stateToLimit SingIdle rnd | ChainSyncIdleTimeout timeout <- idleTimeout = (Just timeout, rnd)
                                | otherwise = (Nothing, rnd)
      stateToLimit SingIntersect            rnd = (shortWait, rnd)
      stateToLimit (SingNext SingCanAwait)  rnd = (shortWait, rnd)
      stateToLimit (SingNext SingMustReply) rnd =
        case peerTrustable of
          IsTrustable    -> (Nothing, rnd)
          IsNotTrustable -> ... randomR (minChainSyncTimeout, maxChainSyncTimeout)
  ```
  constants: `$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/ChainSync/Codec.hs:53-60`
  (`minChainSyncTimeout = 601`, `maxChainSyncTimeout = 911`);
  byte limits `:44-48`; idle default
  `$ON/cardano-diffusion/lib/Cardano/Network/Diffusion/Configuration.hs:76-77`
  (`ChainSyncIdleTimeout 3373`); node override `cardano-node/src/Cardano/Node/Run.hs:515-517`.
- **Consequence if wrong**: you disconnect honest peers at the tip (churn, poor
  connectivity), or you never time out a stalling adversary.
- **Test vector**: *(client-side limit)* as a chain-sync **server**, answer
  `MsgRequestNext` with `MsgAwaitReply` and then stay silent; a conforming client must not
  disconnect before 601 s and must disconnect by 911 s.
  *(server-side limit — the other half, which the vector above does not exercise)* as a
  chain-sync **client**, send `MsgFindIntersect`, take `MsgIntersectFound`, then send
  nothing for 3373 s → the server closes with `ExceededTimeLimit StIdle`. With
  `ChainSyncIdleTimeout: 0` in the server's node configuration it never does. See NET-56.
- **Existing golden data**: `$ON/cardano-diffusion/protocols/tests-lib/Cardano/Network/Protocol/ChainSync/Codec/TimeLimits/Test.hs`.

### NET-25: BlockFetch tags and the `BFStreaming` self-loop

- **Severity**: INTEROP (re-graded CONSENSUS-CRITICAL -> INTEROP on 2026-09-03: the worst outcome is that the node cannot communicate — it fails to connect, stalls, or is disconnected — not that the chain diverges. See the severity rule in conformance/README.md.)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: the BlockFetch state machine, including the `BFStreaming` self-loop and `MsgNoBlocks` for an empty answer, is what the peer decodes against.
- **Applies to**: all
- **Behaviour**: `MsgRequestRange = [0, point, point]` (BFIdle, client),
  `MsgClientDone = [1]` (BFIdle, client), `MsgStartBatch = [2]` (BFBusy, server),
  `MsgNoBlocks = [3]` (BFBusy, server), `MsgBlock = [4, block]`
  (BFStreaming → **BFStreaming**, server), `MsgBatchDone = [5]` (BFStreaming → BFIdle).
  The range is inclusive on both ends. Agency: `BFIdle` client, `BFBusy` and `BFStreaming`
  server.
- **Naive-implementation trap**: sending `MsgBatchDone` from `BFBusy` (you must send
  `MsgNoBlocks` for an empty answer), or sending `MsgBlock` before `MsgStartBatch`, or
  treating `MsgNoBlocks` as returning to `BFStreaming`.
- **Evidence**: `$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/BlockFetch/Codec.hs:112-121`
  ```haskell
      (SingBFIdle, 0, 3) -> ... MsgRequestRange (ChainRange from to)
      (SingBFIdle, 1, 1) -> return $ SomeMessage MsgClientDone
      (SingBFBusy, 2, 1) -> return $ SomeMessage MsgStartBatch
      (SingBFBusy, 3, 1) -> return $ SomeMessage MsgNoBlocks
      (SingBFStreaming, 4, 2) -> SomeMessage . MsgBlock <$> decodeBlock
      (SingBFStreaming, 5, 1) -> return $ SomeMessage MsgBatchDone
  ```
  agency `.../BlockFetch/Type.hs:80-83`.
- **Consequence if wrong**: silently disconnected.
- **Test vector**: `81 02` StartBatch, `81 05` BatchDone, and for `MsgBlock` use a real
  length prefix: mainnet blocks need a 2-byte (`59`) or 4-byte (`5a`) byte-string length,
  not `58`. Conway golden: `82 04 d8 18 59 1e 7a 82 07 …` (`Block_Conway`, 7802 payload
  bytes, from `OC/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/`).
- **Existing golden data**: `.../cddl/specs/block-fetch.cddl:16-21`;
  `OC/ouroboros-consensus-cardano/cddl/node-to-node/blockfetch/block.cddl` and
  `golden/cardano/CardanoNodeToNodeVersion2/{Block,SerialisedBlock}_*` for the payload.

### NET-26: BlockFetch byte limits differ by state: 65535 idle/busy, **2 500 000** streaming; timeouts none/60/60

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — these are the ceilings Bean applies to inbound messages and Bean may lower them; the 2.5 MB streaming limit is sized for real mainnet blocks, so a smaller one disconnects on ordinary traffic.
- **Applies to**: all
- **Behaviour**: `BFIdle` and `BFBusy` are `smallByteLimit = 0xffff`; `BFStreaming` is
  `largeByteLimit = 2_500_000`. Time limits: `BFIdle` = **no timeout**
  (`waitForever`), `BFBusy` = 60 s, `BFStreaming` = 60 s. The 60 s applies **per message**,
  i.e. per `MsgBlock`, not per batch.
  ⚠ *Constants (65535, 2 500 000, 60 s) unconfirmed against `ouroboros-network` 1.2; read
  from the 1.1.0.0 tip.*
- **Naive-implementation trap**: applying 65535 to `MsgBlock` (mainnet blocks are up to
  ~88 KiB, so you would disconnect on every large block), or applying a whole-batch
  60 s budget and aborting long batches.
- **Evidence**: `$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/BlockFetch/Codec.hs:39-42, 62-65`
  ```haskell
      stateToLimit SingBFIdle      = smallByteLimit
      stateToLimit SingBFBusy      = smallByteLimit
      stateToLimit SingBFStreaming = largeByteLimit
      stateToLimit SingBFIdle      = waitForever
      stateToLimit SingBFBusy      = longWait
      stateToLimit SingBFStreaming = longWait
  ```
  constants `$ON/ouroboros-network/api/lib/Ouroboros/Network/Protocol/Limits.hs:128-138`.
- **Consequence if wrong**: disconnect on large blocks / stall.
- **Test vector**: a 100 KiB `MsgBlock` must be accepted; a 2.6 MB one must be rejected
  with `ExceededSizeLimit`.
- **Existing golden data**: NONE.

### NET-27: TxSubmission2 is inverted — the *receiver* has agency in `StIdle` and pulls

- **Severity**: INTEROP (re-graded CONSENSUS-CRITICAL -> INTEROP on 2026-09-03: the worst outcome is that the node cannot communicate — it fails to connect, stalls, or is disconnected — not that the chain diverges. See the severity rule in conformance/README.md.)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: agency is inverted here, and a spontaneous `MsgReplyTxIds` is a state-machine violation the peer cannot decode.
- **Applies to**: all NtN
- **Behaviour**: agency is `StInit = ClientAgency`, `StIdle = ServerAgency`,
  `StTxIds b = ClientAgency`, `StTxs = ClientAgency`, `StDone = NobodyAgency`. The
  "client" is the *outbound* side (the one with transactions); the "server" is the
  *inbound* side (the one that wants them) and drives the conversation. The client's only
  spontaneous message is `MsgInit`; after that it only ever answers.
  ⚠ *The reference `maxNumTxIdsToRequest = 6` cited in the vector below is policy, not
  protocol, and is unconfirmed against `ouroboros-network` 1.2.*
- **Naive-implementation trap**: implementing it like every other protocol (initiator
  pushes). If you send `MsgReplyTxIds` unsolicited you are in the wrong state and the peer
  fails to decode.
- **Evidence**: `$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/TxSubmission2/Type.hs:291-295`
  ```haskell
    type StateAgency  StInit     = ClientAgency
    type StateAgency (StTxIds b) = ClientAgency
    type StateAgency  StTxs      = ClientAgency
    type StateAgency  StIdle     = ServerAgency
    type StateAgency  StDone     = NobodyAgency
  ```
  and `:52-62` (the "pull based … opposite of chain sync and block fetch" note).
- **Consequence if wrong**: silently disconnected on the first message.
- **Test vector**: initiator (mux `InitiatorDir`, protocol 4) sends `81 06` (`MsgInit`) and
  then waits; peer replies `84 00 f5 00 <n>` — a **blocking** request with `ack = 0` and
  `1 ≤ n ≤ 10`. The exact `n` is policy, not protocol: the reference implementation uses
  `maxNumTxIdsToRequest = 6` (`$ON/ouroboros-network/lib/Ouroboros/Network/TxSubmission/Inbound/V2/Policy.hs:93`),
  giving `84 00 f5 00 06`, but any `n` in range is conformant. *(Overlap note: the
  "first request must be blocking" rule is stated once, with its enforcement, in
  **NET-31**.)*
- **Existing golden data**: `.../cddl/specs/tx-submission2.cddl:19-24`.

### NET-28: `MsgInit` is tag **6**, out of sequence with the rest

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: `MsgInit` is tag 6, and the ObjectDiffusion table that looks interchangeable is shifted by one.
- **Applies to**: all NtN
- **Behaviour**: `MsgInit = [6]`, while `MsgRequestTxIds = 0`, `MsgReplyTxIds = 1`,
  `MsgRequestTxs = 2`, `MsgReplyTxs = 3`, `MsgDone = 4`. Tag 5 is unused. `MsgInit` is
  only valid in `StInit` (list length 1).
- **Naive-implementation trap**: assuming `MsgInit = [0]` by analogy with
  ObjectDiffusion, where `msgInit = [0]` and the other tags are shifted by one
  (`.../cddl/specs/object-diffusion.cddl:19-24`). Copying the ObjectDiffusion table into
  TxSubmission2 silently produces `MsgRequestTxIds`-shaped garbage.
- **Evidence**: `$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/TxSubmission2/Codec.hs:313-315, 392-393`
  ```haskell
    encode MsgInit = CBOR.encodeListLen 1 <> CBOR.encodeWord 6
    (SingInit, 1, 6) -> return (Annotator $ \_ -> SomeMessage MsgInit)
  ```
- **Consequence if wrong**: silently disconnected before any tx flows.
- **Test vector**: `81 06`.
- **Existing golden data**: `.../cddl/specs/tx-submission2.cddl:19`.

### NET-29: TxSubmission2 list encodings are **always indefinite** and the decoder rejects definite

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: the decoder calls `decodeListLenIndef`, so a definite list — the natural CBOR choice for an empty reply — is a hard failure.
- **Applies to**: all NtN
- **Behaviour**: `MsgReplyTxIds`, `MsgRequestTxs` and `MsgReplyTxs` all encode their list
  with `encodeListLenIndef` … `encodeBreak`, **including when empty** (`9f ff`). The
  decoder calls `CBOR.decodeListLenIndef` (not `…OrIndef`), so a definite-length list is a
  hard decode failure. This is the opposite convention from ChainSync's `MsgFindIntersect`
  (NET-20) and from PeerSharing (**NET-60**, which states PeerSharing's rule explicitly:
  `80` when empty, `9f … ff` otherwise, and the decoder accepts either).
- **Naive-implementation trap**: emitting `80` for an empty `MsgReplyTxIds`
  (non-blocking), which is the natural CBOR choice and what ChainSync does.
- **Evidence**: `$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/TxSubmission2/Codec.hs:326-353, 404-433`
  ```haskell
    encode (MsgReplyTxIds txids) =
        CBOR.encodeListLen 2 <> CBOR.encodeWord 1 <> CBOR.encodeListLenIndef <> foldr ... CBOR.encodeBreak txids'
    (SingTxIds b, 2, 1) -> do
      CBOR.decodeListLenIndef
      txids <- CBOR.decodeSequenceLenIndef ...
  ```
  CDDL agrees: `.../cddl/specs/tx-submission2.cddl:28-33` ("The codec only accepts
  indefinite-length lists.").
- **Consequence if wrong**: silently disconnected on the first non-blocking reply.
- **Test vector**: empty non-blocking `MsgReplyTxIds` = `82 01 9f ff`.
  `MsgRequestTxs []` = `82 02 9f ff`.
- **Existing golden data**: `.../cddl/specs/tx-submission2.cddl`.

### NET-30: `TxIdAndSize` is `[txId, uint32]` inside a **definite** 2-element array; the size is consensus' `txWireSize` and is checked **fuzzily, ±32 bytes**

- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-03 — the size check is fuzzy (±32 bytes), the size formula omits the HFC envelope, the txid vector was wrong, and the severity was VALIDITY
- **Deviation**: MUST-INHERIT — interoperability: the receiving peer checks the announced size (±32) and the txid is the HFC `[eraIdx, bstr32]`, so both the shape and the size formula are fixed by the other end.
- **Applies to**: all NtN
- **Behaviour**: each element of `MsgReplyTxIds` is `encodeListLen 2 <> txid <>
  encodeWord32 size`; the decoder uses `decodeListLenOf 2` and `decodeWord32`. For Cardano
  the `txId` is itself the HFC `GenTxId` = **`[eraIdx, bstr32]`**, not a bare 32-byte hash.

  The announced size is consensus' `txWireSize`: the exact length of the transaction as it
  will appear inside `MsgReplyTxs`, **including the HFC `[eraIdx, …]` envelope** and the
  tag-24 wrapper — `2 + 2 + lenHdr + n` for a Shelley-based era, where `n` is the ledger
  encoding length and `lenHdr ∈ {1,2,3,5}` is the CBOR byte-string length header.

  The receiver does **not** compare against the wire byte count. It recomputes
  `txWireSize` on the *decoded* transaction and throws
  `ProtocolErrorTxSizeError [(txid, received, advertised)]` only if the two differ by
  **more than `const_MAX_TX_SIZE_DISCREPANCY = 32` bytes**, in either direction.
  ⚠ *Constant (32) unconfirmed against `ouroboros-network` 1.2; read from the 1.1.0.0 tip.*
- **Naive-implementation trap**: announcing the ledger's `txsize` (the body size) rather
  than the wire size — that is off by the tag-24 wrapper *and* the HFC `[eraIdx, …]`
  envelope, more than 32 bytes for any realistic transaction. Equally: emitting the txid
  as a bare `58 20 <hash>` instead of `82 <eraIdx> 58 20 <hash>`. Note the ±32 tolerance
  cuts the other way too — an implementation that announces the plain wire byte count is
  already conformant, because the difference is only the HFC `+2`.
- **Evidence**: `$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/TxSubmission2/Codec.hs:330-334, 408-411`
  ```haskell
     <> foldr (\(txid, SizeInBytes sz) r -> CBOR.encodeListLen 2 <> encodeTxId txid <> CBOR.encodeWord32 sz <> r) ...
                 (do CBOR.decodeListLenOf 2
                     txid <- decodeTxId
                     sz   <- CBOR.decodeWord32
  ```
  **fuzzy comparison** — `$ON/ouroboros-network/lib/Ouroboros/Network/TxSubmission/Inbound/V2.hs:410-429`
  ```haskell
    collectWrongSizedTxs requestedTxIds receivedTxs =
      [ (txid', receivedSize, advertisedSize)
      | (txid', tx) <- Map.toList receivedTxs
      , let receivedSize = txSize tx          -- the *decoded* tx, not the wire bytes
      , Just advertisedSize <- [Map.lookup txid' requestedTxIds]
      , not (checkTxSize receivedSize advertisedSize) ]
    -- Fuzzy size comparison that allows for +/- const_MAX_TX_SIZE_DISCREPANCY.
    checkTxSize received advertised
      | received > advertised = received - advertised <= const_MAX_TX_SIZE_DISCREPANCY
      | otherwise             = advertised - received <= const_MAX_TX_SIZE_DISCREPANCY
  ```
  `const_MAX_TX_SIZE_DISCREPANCY = 32`:
  `$ON/ouroboros-network/lib/Ouroboros/Network/TxSubmission/Inbound/V2/Types.hs:100-103`.
  Throw site `V2.hs:383-392`. The `txSize` passed in is consensus' `txWireSize`
  (`OC/ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToNode.hs:360`),
  and the outbound side announces the *same* function
  (`OC/…/Ouroboros/Consensus/NodeKernel.hs:921-927`).
  **HFC `+2`** — `OC/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Mempool.hs:312-324`
  ```haskell
    txWireSize = \tx ->
      let tx' = getOneEraGenTx (getHardForkGenTx tx)
          overhead | nsToIndex tx' <= 23 = 2
                   | otherwise           = 3
       in (+ overhead) . hcollapse . hcmap proxySingle (K . txWireSize) $ tx'
  ```
  per-era value `wrapCBORinCBOROverhead (tx ^. wireSizeTxF)` = `2 + {1,2,3,5} + size`:
  `OC/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:507-525`.
  txid shape: `OC/…/HardFork/Combinator/Serialisation/SerialiseNodeToNode.hs:161-166`;
  `OC/ouroboros-consensus-cardano/cddl/node-to-node/txsubmission2/txId.cddl:2-10`.
- **Consequence if wrong**: `ProtocolErrorTxSizeError` → protocol error → the peer
  disconnects (`V2.hs:389-392`) and, with the V2 logic, penalises your score. This is a
  transport-level disconnect, not a validity judgement about the transaction.
- **Test vector**: a Conway transaction whose ledger encoding is 200 bytes appears in
  `MsgReplyTxs` as `82 06 d8 18 58 c8 <200 bytes>` — 206 bytes — so the matching
  `MsgReplyTxIds` element is
  ```
  82  82 06 58 20 <32-byte hash>  18 ce        ; [[6, h'…'], 206]
  ```
  Announcing `18 ee` (238 = +32) is still **accepted**; `18 ef` (239 = +33) throws
  `ProtocolErrorTxSizeError`. Golden cross-check: `GenTxId_Conway` starts `82 06 58 20 …`
  and `GenTx_Conway` = `82 06 d8 18 4e …` (19 bytes) with
  `txWireSize = 2 + 2 + 1 + 14 = 19`.
- **Existing golden data**: `.../cddl/specs/tx-submission2.cddl:31-34` for the
  `[txId, uint32]` shape;
  `OC/ouroboros-consensus-cardano/cddl/node-to-node/txsubmission2/{tx,txId}.cddl` for the
  HFC envelopes; `OC/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/{GenTx,GenTxId}_*`
  for exact per-era bytes.

### NET-31: The responder must alternate blocking/non-blocking exactly according to the outstanding FIFO

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: the sending side throws on each of these invariants, so Bean's request pattern must satisfy them exactly, blocking-ness computed after applying the ack included.
- **Applies to**: all NtN
- **Behaviour**: the outbound (client) side enforces, and throws on violation:
  - `ProtocolErrorAckedTooManyTxids` — `ackNo > length unackedSeq`.
  - `ProtocolErrorRequestedTooManyTxids reqNo unackedNo maxUnacked` —
    `unackedNo - ackNo + reqNo > maxUnacked` (default `maxUnacked = 10`).
  - `ProtocolErrorRequestedNothing` — blocking with `reqNo == 0`; or non-blocking with
    `reqNo == 0 && ackNo == 0`.
  - `ProtocolErrorRequestBlocking` — blocking request while the FIFO is **non-empty after
    applying the ack**.
  - `ProtocolErrorRequestNonBlocking` — non-blocking request while the FIFO is **empty
    after applying the ack**.
  - `ProtocolErrorRequestedUnavailableTx` — `MsgRequestTxs` naming any txid not currently
    in the unacknowledged FIFO (never announced, already acked, or already requested).
  Note the blocking/non-blocking decision is made on the FIFO state *after* the ack in the
  same message, not before, and that the `ProtocolErrorRequestedTooManyTxids` window uses
  the **pre-ack** outstanding count in the arithmetic — see NET-61 for a worked boundary.
  ⚠ *Constant (`maxUnacked = 10`) unconfirmed against `ouroboros-network` 1.2; read from
  the 1.1.0.0 tip.*
- **Naive-implementation trap**: always using non-blocking requests (a natural way to keep
  a poll loop simple) — the very first request, with an empty FIFO, is then
  `ProtocolErrorRequestNonBlocking`. Or computing blocking-ness from the pre-ack FIFO.
- **Evidence**: `$ON/ouroboros-network/lib/Ouroboros/Network/TxSubmission/Outbound.hs:100-108, 130-159, 181-182`
  ```haskell
          when (getNumTxIdsToAck ackNo > fromIntegral (Seq.length unackedSeq)) $
            throwIO ProtocolErrorAckedTooManyTxids
          when (unackedNo - getNumTxIdsToAck ackNo + getNumTxIdsToReq reqNo > getNumTxIdsToAck maxUnacked) $
            throwIO (ProtocolErrorRequestedTooManyTxids reqNo unackedNo maxUnacked)
          let !unackedSeq' = Seq.drop (fromIntegral ackNo) unackedSeq
          ... SingBlocking -> do when (reqNo == 0) $ throwIO ProtocolErrorRequestedNothing
                                unless (Seq.null unackedSeq') $ throwIO ProtocolErrorRequestBlocking
  ```
- **Consequence if wrong**: peer bans/disconnects you; tx diffusion from you stops.
- **Test vector**: first request must be `84 00 f5 00 06` (blocking, ack 0, req ≤ 10).
  Sending `84 00 f4 00 06` first → `ProtocolErrorRequestNonBlocking`.
- **Existing golden data**: `$ON/ouroboros-network/tests/lib/Test/Ouroboros/Network/TxSubmission/TxLogic.hs`.

### NET-32: The inbound side also enforces invariants on the outbound side

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: the pulling side rejects extra or unannounced transactions, so Bean may reply with fewer than requested but never with more.
- **Applies to**: all NtN
- **Behaviour**: symmetric checks on the *inbound* (server/pulling) side:
  `ProtocolErrorTxIdsNotRequested` if a `MsgReplyTxIds` is longer than the number
  requested; `ProtocolErrorTxNotRequested` if `MsgReplyTxs` contains a txid that was not
  in the corresponding `MsgRequestTxs`; `ProtocolErrorTxSizeError` for size mismatch.
  Note it is legal to reply with **fewer** transactions than requested (silently dropping
  ones that became invalid) but never with extra ones or reordered ids that were never
  announced.
- **Naive-implementation trap**: opportunistically including "bonus" transactions you
  think the peer wants, or replying with more ids than `reqNo` because you had them handy.
- **Evidence**: `$ON/ouroboros-network/lib/Ouroboros/Network/TxSubmission/Inbound/V2.hs:376-392`
  ```haskell
      CollectTxIds txIdsToReq txids -> do
        unless (length txids <= fromIntegral txIdsToReq) $ throwIO ProtocolErrorTxIdsNotRequested
      CollectTxs requested txs -> do
        let received = Map.fromList [ (txId tx, tx) | tx <- txs ]
            wrongSizedTxs = collectWrongSizedTxs requested received
        unless (Map.keysSet received `Set.isSubsetOf` Map.keysSet requested) $ throwIO ProtocolErrorTxNotRequested
  ```
  error type: `.../Inbound/V2/Types.hs:794-798`.
- **Consequence if wrong**: peer disconnects.
- **Test vector**: reply to `MsgRequestTxIds nonblocking ack=0 req=1` with two entries →
  disconnect.
- **Existing golden data**: as NET-31.

### NET-33: TxSubmission2 limits: blocking states have **no timeout**, non-blocking 10 s; ids/txs states allow 2.5 MB

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the per-state limits Bean enforces are local policy, and timing out `StTxIds Blocking` disconnects quiet honest peers; what is not free is the other direction, the peer's 10 s on a non-blocking reply.
- **Applies to**: all NtN
- **Behaviour**: byte limits — `StInit` 65535, `StIdle` 65535,
  `StTxIds Blocking` / `StTxIds NonBlocking` / `StTxs` = `largeByteLimit = 2_500_000`.
  Time limits — `StInit`, `StIdle`, `StTxIds Blocking` = **no timeout**;
  `StTxIds NonBlocking` and `StTxs` = 10 s.
  ⚠ *Constants (65535, 2 500 000, 10 s) unconfirmed against `ouroboros-network` 1.2; read
  from the 1.1.0.0 tip.*
- **Naive-implementation trap**: timing out `StTxIds Blocking` (the whole point of the
  blocking variant is that a quiet leaf node may take hours), or timing out `StIdle`
  (which would break the pull model). Conversely, taking >10 s to assemble a non-blocking
  reply gets you disconnected.
- **Evidence**: `$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/TxSubmission2/Codec.hs:51-56, 80-85`
  ```haskell
      stateToLimit SingInit                    = smallByteLimit
      stateToLimit (SingTxIds SingBlocking)    = largeByteLimit
      stateToLimit SingTxs                     = largeByteLimit
      stateToLimit SingIdle                    = smallByteLimit
      -- time
      stateToLimit SingInit                    = waitForever
      stateToLimit (SingTxIds SingBlocking)    = waitForever
      stateToLimit (SingTxIds SingNonBlocking) = shortWait
      stateToLimit SingTxs                     = shortWait
      stateToLimit SingIdle                    = waitForever
  ```
- **Consequence if wrong**: you disconnect quiet-but-honest peers, or you stall.
- **Test vector**: leave a blocking `MsgRequestTxIds` unanswered for 20 minutes — a
  conforming peer must not disconnect.
- **Existing golden data**: NONE.

### NET-34: `MsgDone` in TxSubmission2 is only legal from `StTxIds StBlocking`

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: `MsgDone` is legal only from `StTxIds StBlocking`, and an empty blocking reply is rejected inside the codec.
- **Applies to**: all NtN
- **Behaviour**: `MsgDone = [4]` and the decoder only accepts it in
  `(SingTxIds SingBlocking, 1, 4)`. There is no way for the pulling side to end the
  protocol politely; it must issue a **blocking** request and wait for the peer to answer
  `MsgDone`. Also, an empty list in `StTxIds StBlocking` is explicitly rejected:
  `"codecTxSubmission: MsgReplyTxIds: empty list not permitted"` — note this is a
  **decoder** `fail`, so it surfaces as `DecoderFailure`, a different exception class from
  the `ProtocolError*` family of NET-31/NET-32 (see NET-62).
- **Naive-implementation trap**: sending `MsgDone` from `StIdle` or from
  `StTxIds NonBlocking` when shutting down; or answering a blocking request with `9f ff`.
- **Evidence**: `$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/TxSubmission2/Codec.hs:421-422, 435-436`
  ```haskell
        (SingBlocking, []) -> fail "codecTxSubmission: MsgReplyTxIds: empty list not permitted"
      (SingTxIds SingBlocking, 1, 4) -> return (Annotator $ \_ -> SomeMessage MsgDone)
  ```
- **Consequence if wrong**: silently disconnected at shutdown (looks like a crash).
- **Test vector**: `81 04` in response to a blocking `MsgRequestTxIds`.
- **Existing golden data**: `.../cddl/specs/tx-submission2.cddl:24`.

### NET-35: KeepAlive: 16-bit cookie, tags 0/1/2, and a **cookie mismatch is a fatal error**

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: the cookie must be echoed exactly or the peer treats the mismatch as fatal, and the 97 s / 60 s deadlines are the peer's clock, not Bean's.
- **Applies to**: NtN (protocol 8)
- **Behaviour**: `MsgKeepAlive = [0, word16]` (client), `MsgKeepAliveResponse = [1, word16]`
  (server), `MsgDone = [2]` (client). The response **must echo the request's cookie
  exactly**; the client throws `KeepAliveCookieMissmatch` otherwise, killing the
  connection. Timeouts: `StClient` 97 s, `StServer` 60 s. Byte limit 65535 in both states.
  Ingress queue is only 1408 bytes. The 97 s `StClient` deadline is the one that bites a
  from-scratch implementation, because the responder starts on *any* on-demand traffic —
  see NET-49.
  ⚠ *Constants (97 s, 60 s, 65535, 1408) unconfirmed against `ouroboros-network` 1.2 /
  `cardano-diffusion` 1.1.1; read from the 1.1.0.0 / 1.0.0.0 tip.*
- **Naive-implementation trap**: replying with your own counter, or with 0, or ignoring the
  cookie. Also: the 60 s `StServer` limit means the responder must answer promptly — a
  TODO in the source notes it "should be 10s".
- **Evidence**: `$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/KeepAlive/Client.hs:49-53`
  ```haskell
     keepAliveClientStPeer (SendMsgKeepAlive cookieReq next) =
       Yield (MsgKeepAlive cookieReq) $
         Await $ \(MsgKeepAliveResponse cookieRsp) ->
           if cookieReq == cookieRsp then Effect $ keepAliveClientStPeer <$> next
                                     else Effect $ throwIO $ KeepAliveCookieMissmatch cookieReq cookieRsp
  ```
  codec `.../KeepAlive/Codec.hs:44-54, 64-70`; timeouts `:105-106`.
- **Consequence if wrong**: disconnected roughly one keep-alive period after connecting.
- **Test vector**: request cookie 1 = `82 00 01`; the only valid reply is `82 01 01`.
  Cookie 0x1234: `82 00 19 12 34` → `82 01 19 12 34`.
- **Existing golden data**: `.../cddl/specs/keep-alive.cddl:9-11`.

### NET-36: PeerSharing: `MsgShareRequest` is a `word8` cap and returning more peers than asked is a protocol violation

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: returning more addresses than requested is a violation the requester enforces; how many Bean chooses to share, and its re-salting cadence, are local policy.
- **Applies to**: NtN v14+ with `peerSharing = 1` on both sides (protocol 10)
- **Behaviour**: `MsgShareRequest = [0, word8]`, `MsgSharePeers = [1, peerAddresses]`,
  `MsgDone = [2]`. Returning more than `amount` addresses raises
  `PeerSharingProtocolViolation amount received` on the requesting side. The reference
  server caps its own answers at `take (min maxPeers amount)` with
  `ps_POLICY_PEER_SHARE_MAX_PEERS = 10` regardless of the request
  (`$ON/ouroboros-network/lib/Ouroboros/Network/PeerSharing.hs:230-234`), and re-salts its
  selection every `ps_POLICY_PEER_SHARE_STICKY_TIME = 823` s.
  Address encoding: IPv4 `[0, word32, word16 port]`, IPv6
  `[1, w32, w32, w32, w32, word16 port]` — **see NET-37 for the byte order of those
  words**. Byte limit 5760 both states; timeouts `StIdle` = none, `StBusy` = 60 s.
  ⚠ *Constants (823, 10, 5760, 60 s) unconfirmed against `ouroboros-network` 1.2 /
  `cardano-diffusion` 1.1.1; read from the 1.1.0.0 / 1.0.0.0 tip.*
- **Naive-implementation trap**: returning your whole known-peer set; or assuming a
  request for 255 will be honoured (you get at most 10).
- **Evidence**: `$ON/ouroboros-network/lib/Ouroboros/Network/PeerSharing.hs:127-130, 168-174`
  ```haskell
      SendMsgShareRequest amount $ \result -> do
        let numOfReceived = length result
        when (numOfReceived > fromIntegral amount) $
          throwIO (PeerSharingProtocolViolation amount numOfReceived)
  ps_POLICY_PEER_SHARE_STICKY_TIME = 823  -- seconds
  ps_POLICY_PEER_SHARE_MAX_PEERS = 10
  ```
  address codec `$ON/ouroboros-network/api/lib/Ouroboros/Network/PeerSelection/PeerSharing/Codec.hs:29-65`;
  limits `.../PeerSharing/Codec.hs:127-139, 152-161`.
- **Consequence if wrong**: peer disconnects (violation) or you get far fewer peers than
  you planned for.
- **Test vector**: `MsgShareRequest 10` = `82 00 0a`;
  `MsgSharePeers [1.2.3.4:3001]` = `82 01 9f 83 00 1a 04 03 02 01 19 0b b9 ff`
  — note the IPv4 word is the dotted quad **reversed**, because it is a host-order
  `HostAddress` on a little-endian node (NET-37);
  `MsgSharePeers [[::1]:3001]` = `82 01 9f 86 01 00 00 00 01 19 0b b9 ff`;
  empty = `82 01 80`. A request for 255 (`82 00 18 ff`) yields at most 10 addresses.
- **Existing golden data**: `.../cddl/specs/peer-sharing-v14.cddl:9-18`.

### NET-37: The PeerSharing IPv4 word is a **host-order** `HostAddress` — a little-endian node sends the dotted quad reversed; the IPv6 words are endianness-independent

- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-03 — resolved from UNVERIFIED — the IPv4 host-order claim holds, the IPv6 claim is withdrawn
- **Deviation**: MUST-INHERIT — interoperability: real nodes put the `network` package's host-order `HostAddress` on the wire, so Bean must reproduce the IPv4 endianness leak and must not "fix" the IPv6 words that are already correct.
- **Applies to**: NtN v14+ peer sharing
- **Behaviour**: **IPv4.** `encodeRemoteAddress` writes `SockAddrInet pn w -> …
  encodeWord32 w` and `decodeRemoteAddress` reads it back verbatim, where
  `w :: HostAddress` is the `network` package's raw representation. `network`'s own
  documentation for `HostAddress` states: *"The raw network byte order number is read
  using host byte order. Therefore on little-endian architectures the byte order is
  swapped. For example 127.0.0.1 is represented as 0x0100007f on little-endian hosts and
  as 0x7f000001 on big-endian hosts."* **Nothing anywhere in the stack normalises it**, so
  on every little-endian node — which is every supported platform, x86-64 and aarch64 —
  the value on the wire is the dotted quad **reversed**:

  ```
  a.b.c.d  →  (d<<24)|(c<<16)|(b<<8)|a          e.g. 1.2.3.4 → 1a 04 03 02 01
  ```

  **IPv6 is different, and the earlier claim that it "has the same issue per 32-bit word"
  is wrong.** `network` documents `HostAddress6 = (Word32, Word32, Word32, Word32)` as
  *"Independent of endianness. For example ::1 is stored as (0, 0, 0, 1)."* The four IPv6
  words are therefore plain big-endian 32-bit groups on every platform, and need no
  swapping: `::1` encodes as `[1, 0, 0, 0, 1, port]`.
- **Naive-implementation trap**: implementing the "obvious" reading for **IPv4** (dotted
  quad `a.b.c.d` → `(a<<24)|(b<<16)|(c<<8)|d`) and getting every shared IPv4 address
  byte-reversed relative to real nodes. The mirror-image trap is to *also* byte-swap the
  IPv6 words "for consistency", which corrupts addresses that were correct.
- **Evidence**: `$ON/ouroboros-network/api/lib/Ouroboros/Network/PeerSelection/PeerSharing/Codec.hs:29-41`
  ```haskell
  encodeRemoteAddress _ = \case
    SockAddrInet pn w -> CBOR.encodeListLen 3
                      <> CBOR.encodeWord 0
                      <> CBOR.encodeWord32 w
                      <> encodePortNumber pn
    SockAddrInet6 pn _ (w1, w2, w3, w4) _ -> CBOR.encodeListLen 6
                                          <> CBOR.encodeWord 1
                                          <> CBOR.encodeWord32 w1 <> ... <> encodePortNumber pn
  ```
  decode side `:51-65` (also verbatim, no swap). `HostAddress` / `HostAddress6`
  semantics: `network-3.2.8.0` haddock in the nix store,
  `/nix/store/4r34kygm8198qvqqw12d0qmg6fm55z4p-network-3.2.8.0-doc/…/Network-Socket.html`.
  **No normalisation exists**:
  `grep -rn 'hostAddressToTuple\|tupleToHostAddress\|htonl\|ntohl\|byteSwap32'` over
  `$ON/ouroboros-network/{lib,api/lib,framework/lib}`,
  `$ON/cardano-diffusion/{lib,api,ping}` and `$CN/cardano-node/src` returns nothing.
- **Consequence if wrong**: you dial garbage addresses (or, if you normalise IPv4 and real
  nodes do not, you never connect to shared peers). Not fatal to the connection; silently
  degrades peer discovery.
- **Test vector**: `MsgSharePeers [1.2.3.4:3001]` =
  `82 01 9f 83 00 1a 04 03 02 01 19 0b b9 ff`;
  `MsgSharePeers [[::1]:3001]` = `82 01 9f 86 01 00 00 00 01 19 0b b9 ff`.
  *Residual risk:* the only way this could be wrong is a big-endian peer, which is not a
  supported platform. One pcap of a `MsgSharePeers` from any mainnet relay would settle it
  beyond doubt; nothing in the tree normalises, so nothing else can.
- **Existing golden data**: `.../cddl/specs/peer-sharing-v14.cddl:15-16` declares
  `base.word32` and does **not** fix the byte order — the grammar validates a reversed
  address just as happily as a correct one, so CDDL cannot catch this mistake.

### NET-38: LocalStateQuery `MsgAcquire`/`MsgReAcquire` have **three** encodings each; immutable-tip needs NtC ≥ 16

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: CLIENT-CONTRACT — the three acquire encodings are distinct tags rather than a point at origin, and `ImmutableTip` is gated on the negotiated NtC version; getting it wrong breaks clients while Bean stays on the chain.
- **Applies to**: NtC v16+
- **Behaviour**:
  `MsgAcquire (SpecificPoint p) = [0, point]`, `MsgAcquire VolatileTip = [8]`,
  `MsgAcquire ImmutableTip = [10]`;
  `MsgReAcquire (SpecificPoint p) = [6, point]`, `MsgReAcquire VolatileTip = [9]`,
  `MsgReAcquire ImmutableTip = [11]`.
  `MsgAcquired = [1]`, `MsgFailure = [2, failure]`, `MsgQuery = [3, query]`,
  `MsgResult = [4, result]`, `MsgRelease = [5]`, `MsgDone = [7]`.
  `ImmutableTip` is gated on `LocalStateQuery_V2`, which the Cardano wrapper selects for
  `version >= NodeToClientV_16` — note the type's own comment says "`>= NodeToClientV_17`",
  which contradicts the code. Trust the code: **V16 and up**.
  `AcquireFailure` is a bare `word8`: `0 = PointTooOld`, `1 = PointNotOnChain`. Acquiring
  `VolatileTip`/`ImmutableTip` **cannot fail** — confirmed at the LedgerDB level:
  `openStateRefAtTarget` returns `pure` for both tips and throws
  `PointTooOld` / `PointNotOnChain` only for `SpecificPoint`
  (`OC/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/V2.hs:623-633`;
  only V2 exists).
- **Naive-implementation trap**: encoding "acquire the tip" as `[0, []]` (a point at
  origin) instead of `[8]`; or wrapping the failure in an array.
- **Evidence**: `$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/LocalStateQuery/Codec.hs:78-139`
  ```haskell
    encode _ (MsgAcquire VolatileTip) = CBOR.encodeListLen 1 <> CBOR.encodeWord 8
    encode _ (MsgAcquire ImmutableTip) | canAcquireImmutable = CBOR.encodeListLen 1 <> CBOR.encodeWord 10
    encode _ (MsgReAcquire VolatileTip) = CBOR.encodeListLen 1 <> CBOR.encodeWord 9
    encode _ (MsgReAcquire ImmutableTip) | canAcquireImmutable = CBOR.encodeListLen 1 <> CBOR.encodeWord 11
  ```
  failure `:61-71`; gate `$ON/cardano-diffusion/protocols/lib/Cardano/Network/Protocol/LocalStateQuery/Codec.hs:45-49`
  vs the stale comment at `.../LocalStateQuery/Type.hs:282-283`.
- **Consequence if wrong**: client cannot query; `MsgFailure` mis-parsed as a decode error.
- **Test vector**: `81 08` = acquire volatile tip; `81 0a` = acquire immutable tip;
  `82 02 00` = `MsgFailure PointTooOld`; `82 02 01` = `PointNotOnChain`.
- **Existing golden data**: `.../cddl/specs/local-state-query.cddl:15-35`.

### NET-39: LocalStateQuery agency: the **client** holds agency in `StAcquired`

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: CLIENT-CONTRACT — the client holds agency in `StAcquired`, so the acquisition persists across queries and nothing is pushed after `MsgResult`.
- **Applies to**: NtC
- **Behaviour**: `StIdle = ClientAgency`, `StAcquiring = ServerAgency`,
  `StAcquired = ClientAgency`, `StQuerying result = ServerAgency`,
  `StDone = NobodyAgency`. So after `MsgAcquired` the *client* speaks next
  (`MsgQuery` / `MsgReAcquire` / `MsgRelease`), and after `MsgResult` you are back in
  `StAcquired` (client again) — the acquisition persists across queries.
- **Naive-implementation trap**: releasing and re-acquiring for every query (works but is
  slow and re-reads a possibly-moved tip), or expecting the server to push something after
  `MsgResult`.
- **Evidence**: `$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/LocalStateQuery/Type.hs:196-200`
  ```haskell
    type StateAgency StIdle              = ClientAgency
    type StateAgency StAcquired          = ClientAgency
    type StateAgency StAcquiring         = ServerAgency
    type StateAgency (StQuerying result) = ServerAgency
    type StateAgency StDone              = NobodyAgency
  ```
- **Consequence if wrong**: stall.
- **Test vector**: `81 08` → `81 01` → `82 03 <q>` → `82 04 <r>` → `82 03 <q2>` → …
- **Existing golden data**: `.../cddl/specs/local-state-query.cddl`.

### NET-40: The query payload is a doubly-versioned envelope: top-level `Query` tag, then HFC `QueryIfCurrent`, then the era

- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-03 — the either-mismatch wrapper is discriminated by CBOR list length, not by an integer tag
- **Deviation**: CLIENT-CONTRACT — the doubly-versioned envelope and the length-discriminated either-mismatch wrapper are the query codec itself, and a decoder built for the non-existent integer tag breaks every result.
- **Applies to**: NtC v16–v23
- **Behaviour**: `MsgQuery`'s `query` field for `CardanoBlock` is:
  1. top-level `Query blk`, dispatched on `(listLen, word8 tag)`:
     `(2, 0)` = `BlockQuery q` → CBOR `[0, <blockQuery>]`;
     `(1, 1)` = `GetSystemStart` → `[1]`;
     `(1, 2)` = `GetChainBlockNo` → `[2]`;
     `(1, 3)` = `GetChainPoint` → `[3]`;
     `(1, 4)` = `DebugLedgerConfig` → `[4]`.
  2. HFC `BlockQuery (HardForkBlock xs)`, also `(listLen, word8 tag)`:
     `(2, 0)` = `QueryIfCurrent`, payload is `encodeNS` i.e. `[eraIndex, eraQuery]`,
     so the whole thing is `[0, [eraIndex, eraQuery]]`;
     `(3, 1)` = `QueryAnytime` → `[1, <QueryAnytime>, <EraIndex>]`;
     `(2, 2)` = `QueryHardFork` → `[2, [<0|1>]]` where the inner is a 1-element array,
     0 = `GetInterpreter`, 1 = `GetCurrentEra`.
  Query availability is gated by `QueryVersion`: NtC 16–19 → `QueryVersion2`,
  NtC 20–23 → `QueryVersion3`.
  The **result** of a `QueryIfCurrent` is wrapped by `encodeEitherMismatch`, which is
  discriminated by **CBOR list length, not by a tag**:

  ```
  success       [result]                        →  81 <result>
  era mismatch  [[i, "EraI"], [j, "EraJ"]]      →  82 82 <i> <tstr> 82 <j> <tstr>
  ```

  **Dispatch on the array length (1 or 2). There is no leading integer tag.** Each era
  name is `encodeNS` of `singleEraName`, i.e. `[eraIdx, tstr]`. (When the HFC is disabled
  — `HardForkNodeToClientDisabled` — the wrapper is omitted entirely and the result is
  encoded bare; Cardano always runs it enabled.)
- **Naive-implementation trap**: sending the era query naked (no top-level `[2, …]`
  wrapper and no `QueryIfCurrent` wrapper). And, on the result side, writing a decoder
  that reads a leading `1` / `2` **integer** to tell success from mismatch: that tagged
  union does not exist. Such a decoder fails on **every** query result, because a
  successful result is `81 <result>` — a 1-element array — and the first thing after `81`
  is the result itself, not a discriminant.
- **Evidence**: top level
  `OC/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Ledger/Query.hs:483-490`
  ```haskell
      case (size, tag) of
        (2, 0) -> requireVersion QueryVersion1 =<< decodeBlockQuery
        (1, 1) -> requireVersion QueryVersion1 $ SomeSecond GetSystemStart
        (1, 2) -> requireVersion QueryVersion2 $ SomeSecond GetChainBlockNo
        (1, 3) -> requireVersion QueryVersion2 $ SomeSecond GetChainPoint
        (1, 4) -> requireVersion QueryVersion3 $ SomeSecond DebugLedgerConfig
  ```
  HFC level
  `OC/.../HardFork/Combinator/Serialisation/SerialiseNodeToClient.hs:462-479`;
  version map `OC/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Ledger/Query/Version.hs:22-31`.
  **Result wrapper** — `OC/.../HardFork/Combinator/Serialisation/Common.hs:536-556` and
  its decoder at `:570-580`
  ```haskell
      (HardForkNodeToClientEnabled{}, Right a)  -> mconcat [ Enc.encodeListLen 1, enc a ]
      (HardForkNodeToClientEnabled{}, Left (MismatchEraInfo err)) ->
        mconcat [ Enc.encodeListLen 2
                , encodeNS (hpure (fn encodeName)) era1
                , encodeNS (hpure (fn (encodeName . getLedgerEraInfo))) era2 ]
      -- decoder:
      tag <- Dec.decodeListLen
      case tag of
        1 -> Right <$> dec
        2 -> do era1 <- decodeNS ...; era2 <- decodeNS ...
        _ -> fail $ "dispatchDecoderErr: invalid tag " ++ show tag
  ```
  — note the local binding is *named* `tag` but is the value of `decodeListLen`; that
  naming is exactly what the old `[1, result]` reading came from.
- **Consequence if wrong**: query decode failure → the node closes the NtC connection. A
  decoder built for the non-existent tagged union breaks every single query result.
- **Test vector**: `GetSystemStart` = `82 03 81 01` (MsgQuery `[3, …]` + top-level `[1]`).
  `BlockQuery (QueryHardFork GetCurrentEra)` = `82 03 82 00 82 02 81 01`
  (MsgQuery + `[0, …]` + `[2, …]` + `[1]`). Both verified.
  Other HFC query forms, also verified:
  `QueryAnytime GetEraStart` for era 6 = `[1, [0], 6]` = `83 01 81 00 06`
  (`OC/…/HardFork/Combinator/Ledger/Query.hs:538-543`;
  `OC/…/HardFork/Combinator/Abstract/SingleEraBlock.hs:173-174`);
  `QueryHardFork GetInterpreter` = `[2, [0]]` = `82 02 81 00` and
  `GetCurrentEra` = `[2, [1]]` = `82 02 81 01`
  (`OC/…/HardFork/Combinator/Serialisation/SerialiseNodeToClient.hs:398-408`).
  **Result** of a successful `QueryIfCurrent`: `82 04 81 <result>`
  (`MsgResult` + the 1-element success wrapper — the `81` is the wrapper, *not* an integer
  tag `1`). On an era mismatch between eras `i` and `j` the shape is
  `82 04 82 82 <i> <tstr> 82 <j> <tstr>` = `MsgResult [[i, "EraI"], [j, "EraJ"]]`. The
  exact `singleEraName` strings were not pinned to bytes in the review — validate the
  **shape** (outer length 2, then two `[uint, tstr]` pairs) and take the strings from the
  `QueryVersion{2,3}` goldens.
- **Existing golden data**: `.../cddl/specs/local-state-query.cddl:21-22` declares
  `query = any` — the envelope is only in consensus. Per-version goldens:
  `OC/ouroboros-consensus-cardano/golden/cardano/QueryVersion{2,3}/CardanoNodeToClientVersion{12..19}/`;
  drivers under `OC/ouroboros-consensus-cardano/test/cardano-test/Test/Consensus/Cardano/`.

### NET-41: LocalTxSubmission is 4 messages; the rejection reason is an opaque era-dispatched CBOR term, not an int

- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-03 — the reject reason is the same length-discriminated wrapper, not `[1, …]` / `[2, …]`
- **Deviation**: CLIENT-CONTRACT — the rejection reason is that same length-discriminated wrapper rather than the `int` the CDDL claims, and without it a client cannot report why a transaction was refused.
- **Applies to**: NtC
- **Behaviour**: `MsgSubmitTx = [0, tx]`, `MsgAcceptTx = [1]`, `MsgRejectTx = [2, reason]`,
  `MsgDone = [3]`. Agency `StIdle` client, `StBusy` server. The CDDL says
  `rejectReason = int`, which is **confirmed wrong for Cardano**: for `HardForkBlock` the
  reason is `encodeEitherMismatch version (dispatchEncoderErr …)`, the same
  **length-discriminated** wrapper as a query result (NET-40) — *not* a tagged union:

  ```
  same-era error   [[eraIdx, <era ApplyTxErr>]]     →  MsgRejectTx = 82 02 81 82 <eraIdx> …
  era mismatch     [[i, "EraI"], [j, "EraJ"]]       →  MsgRejectTx = 82 02 82 82 <i> <tstr> 82 <j> <tstr>
  ```

  So the whole `MsgRejectTx` for a Conway-era error is `[2, [[6, <conway err>]]]`, and on
  an era mismatch `[2, [[i, tstr], [j, tstr]]]`. Dispatch on the **length** of the array
  that follows the `2`.
- **Naive-implementation trap**: taking the CDDL literally and decoding the rejection as
  an integer; or, when implementing the *server* side, emitting a bare era error without
  the outer `[…]` wrapper. And, as in NET-40, reading the `81` / `82` as an integer tag
  `1` / `2` — it is a CBOR array header, and no integer discriminant is present.
- **Evidence**: `$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/LocalTxSubmission/Codec.hs:110-126, 150-163`
  ```haskell
    encode (MsgSubmitTx tx) = CBOR.encodeListLen 2 <> CBOR.encodeWord 0 <> encodeTx tx
    encode MsgAcceptTx      = CBOR.encodeListLen 1 <> CBOR.encodeWord 1
    encode (MsgRejectTx reject) = CBOR.encodeListLen 2 <> CBOR.encodeWord 2 <> encodeReject reject
    encode MsgDone          = CBOR.encodeListLen 1 <> CBOR.encodeWord 3
  ```
  Cardano reject encoding
  `OC/.../HardFork/Combinator/Serialisation/SerialiseNodeToClient.hs:293-305, 383-388`
  (`dispatchEncoderErr`) + `Common.hs:542-552` (`encodeEitherMismatch`, `encodeListLen 1`
  for the same-era case and `encodeListLen 2` for the mismatch — see the excerpt in
  NET-40). CDDL claim: `.../cddl/specs/local-tx-submission.cddl:20`
  (`rejectReason = int`) — **confirmed wrong for Cardano**.
- **Consequence if wrong**: you cannot report why a transaction was rejected; a strict
  decoder disconnects.
- **Test vector**: `82 00 <tx>` submit; `81 01` accept; `81 03` done. A Conway rejection
  is `82 02 81 82 06 …` = `MsgRejectTx [[6, <conway err>]]` — the `81` is a 1-element
  array, **not** an integer `1`. An era mismatch between eras `i` and `j` is
  `82 02 82 82 <i> <tstr> 82 <j> <tstr>`; validate the shape, and take the exact
  `singleEraName` strings from the consensus goldens rather than guessing them.
- **Existing golden data**: `.../cddl/specs/local-tx-submission.cddl` (rejectReason is
  wrong there — do not use it to validate this field). Use the consensus goldens under
  `OC/ouroboros-consensus-cardano/golden/cardano/QueryVersion{2,3}/…` and the
  `SerialiseNodeToClient` round-trip tests instead.

### NET-42: LocalTxMonitor reuses tag 1 for both `MsgAcquire` and `MsgAwaitAcquire`, and tag 4 is unused

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: CLIENT-CONTRACT — tag 1 is state-dependent, `MsgReplyNextTx` has a variable list length, and the three `word32`s have a fixed order in which a swap is silent.
- **Applies to**: NtC v16+, `MsgGetMeasures`/`MsgReplyGetMeasures` require NtC ≥ 20
- **Behaviour**: `MsgDone = [0]`, `MsgAcquire = [1]` (from `StIdle`),
  `MsgAwaitAcquire = [1]` (from `StAcquired` — **same tag, different state**),
  `MsgAcquired = [2, slot]`, `MsgRelease = [3]`, `MsgNextTx = [5]`,
  `MsgReplyNextTx = [6]` or `[6, tx]` (**variable list length**),
  `MsgHasTx = [7, txid]`, `MsgReplyHasTx = [8, bool]`, `MsgGetSizes = [9]`,
  `MsgReplyGetSizes = [10, [word32, word32, word32]]` (capacity, size, count — in that
  order), `MsgGetMeasures = [11]`, `MsgReplyGetMeasures = [12, word32, {* tstr => [int,int]}]`.
  Tag 4 does not exist. Agency: `StIdle` client, `StAcquiring` server,
  `StAcquired` client, `StBusy _` server.

  **The two size pairs are in opposite orders, and this is not a typo:**

  | Message | Payload order |
  |---|---|
  | `MsgReplyGetSizes` | `[capacity, size, count]` |
  | `MsgReplyGetMeasures` map values | `[size, capacity]` — **reversed** |

  `encodeSizeAndCapacity` writes `size` then `capacity`
  (`.../LocalTxMonitor/Codec.hs:196-200`), while `MsgReplyGetSizes` writes
  `capacityInBytes`, `sizeInBytes`, `numberOfTxs` (`:93-99`).
- **Naive-implementation trap**: dispatching on the tag alone (tag 1 is ambiguous), or
  assuming `MsgReplyNextTx` always has length 2, or getting the capacity/size/count
  ordering wrong (all three are `word32`, so the mistake is silent). Above all: assuming
  the `MsgReplyGetMeasures` pair uses the same order as `MsgReplyGetSizes`. It does not —
  it is `[size, capacity]`, the reverse. Both members are integers, so a swap produces
  plausible-looking, wrong mempool numbers with no error anywhere (see NET-57).
- **Evidence**: `$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/LocalTxMonitor/Codec.hs:62-111, 122-167`
  ```haskell
      MsgAcquire      -> CBOR.encodeListLen 1 <> CBOR.encodeWord 1
      MsgAwaitAcquire -> CBOR.encodeListLen 1 <> CBOR.encodeWord 1
      MsgReplyNextTx Nothing  -> CBOR.encodeListLen 1 <> CBOR.encodeWord 6
      MsgReplyNextTx (Just tx) -> CBOR.encodeListLen 2 <> CBOR.encodeWord 6 <> encodeTx tx
      MsgReplyGetSizes sz -> ... encodeWord32 (capacityInBytes sz) <> encodeWord32 (sizeInBytes sz) <> encodeWord32 (numberOfTxs sz)
  ```
  version gate `$ON/cardano-diffusion/protocols/lib/Cardano/Network/Protocol/LocalTxMonitor/Codec.hs:44-48`.
- **Consequence if wrong**: silently wrong mempool numbers, or a decode failure that closes
  the NtC connection.
- **Test vector**: `81 09` GetSizes → `82 0a 83 1a 00 20 00 00 19 04 d2 05`
  (capacity 2097152, size 1234, count 5).
  `81 0b` GetMeasures → `MsgReplyGetMeasures` with txCount 5 and one measure `"bytes"` of
  size 1234, capacity 2097152:
  `83 0c 05 a1 65 62 79 74 65 73 82 19 04 d2 1a 00 20 00 00` — note `19 04 d2` (size)
  comes **before** `1a 00 20 00 00` (capacity), the opposite of the `GetSizes` triple
  above.
- **Existing golden data**: `.../cddl/specs/local-tx-monitor.cddl:21-35`.

### NET-43: Byte-limit accounting is per *message*, counted over the chunks fed to the decoder

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — how Bean accounts bytes toward its own limits is local enforcement, provided it does not abort a message the reference would have finished decoding: letting the last chunk complete is what separates "too big" from "malformed".
- **Applies to**: all
- **Behaviour**: `runDecoderWithLimit` accumulates the size of every chunk handed to the
  decoder, deliberately allows the **last** chunk to push the total over the limit, and
  then checks `consumed - trailing > limit` when the decoder finishes. So the effective
  limit is on the bytes of a *single message*, and mux SDU boundaries do not matter. On
  violation the driver throws `ExceededSizeLimit tok` — no message is sent to the peer.
  ⚠ *The per-state limits this mechanism enforces are unconfirmed against
  `ouroboros-network` 1.2; the mechanism itself is version-independent.*
- **Naive-implementation trap**: counting bytes per connection or per SDU rather than per
  message; or aborting mid-message the instant the running total crosses the limit
  (the reference implementation lets the last chunk finish so it can distinguish
  "too big" from "malformed").
- **Evidence**: `$ON/ouroboros-network/framework/lib/Ouroboros/Network/Driver/Limits.hs:319-331`
  ```haskell
      go !sz trailing (DecodePartial k)
        | sz > limit = return (Left Nothing)
        | otherwise  = ...
      go !sz !_ (DecodeDone (Identity x) trailing)
        | let sz' = sz - maybe 0 size trailing
        , sz' > limit = return (Left Nothing)
  ```
  throw site `:138-140`
  ```haskell
        Just (Left (Just failure)) -> throwIO (DecoderFailure tok failure)
        Just (Left Nothing)        -> throwIO (ExceededSizeLimit tok)
        Nothing                    -> throwIO (ExceededTimeLimit tok)
  ```
- **Consequence if wrong**: spurious disconnects, or no protection at all.
- **Test vector**: a 65536-byte ChainSync `MsgRollForward` must be rejected; 65535 accepted.
- **Existing golden data**: NONE.

### NET-44: Timeouts are measured from entering the state, and cover receive **and** decode

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — where Bean starts its own timers and what they cover is local policy; starting on first byte rather than on entering the state is the variant that never times a dribbling peer out.
- **Applies to**: all
- **Behaviour**: the driver wraps the whole `runDecodeStep` (channel reads plus CBOR
  decoding) in `timeoutFn timeLimit`. `Nothing` (`waitForever`) is passed to the timeout
  function as `-1`, which disables it. The clock starts when the peer *enters* the state
  awaiting the message, not when the first byte arrives.
- **Naive-implementation trap**: starting the timer on first byte (you then never time out
  a dribbling peer), or applying the timeout only to the socket read and not to your own
  parse time.
- **Evidence**: `$ON/ouroboros-network/framework/lib/Ouroboros/Network/Driver/Limits.hs:125-133`
  ```haskell
      recvMessage !_ trailing = do
        let tok = stateToken
        decoder <- decode tok
        let sizeLimit = sizeLimitForState @st stateToken
            timeLimit = fromMaybe (-1) (timeLimitForState @st stateToken)
        result  <- timeoutFn timeLimit $
                     runDecodeStep sizeLimit channel trailing (nat <$> decoder)
  ```
- **Consequence if wrong**: stall or spurious disconnect.
- **Test vector**: enter ChainSync `StIntersect` and dribble one byte per second for 15 s →
  conforming peer disconnects at ~10 s.
- **Existing golden data**: `$ON/ouroboros-network/framework/tests-lib/Test/Ouroboros/Network/ConnectionManager/Timeouts.hs`.

### NET-45: PeerSharing (message and address), handshake `refuseReason`, and LocalTxMonitor's `MsgReplyGetSizes` inner list ignore a list length; every other decoder matches on `(state, key, len)`

- **Severity**: COSMETIC
- **Verified**: CORRECTED by review 2026-09-03 — LocalStateQuery *is* strict; the lenient decoders are PeerSharing, `refuseReason` and `MsgReplyGetSizes`
- **Deviation**: MAY-HARDEN — the leniency is invisible against any conforming peer, so Bean's decoders may be strict; what the finding forbids is a conformance assertion that these four reject a wrong list length, because the reference does not.
- **Applies to**: all
- **Behaviour**: exactly **four** places in the tree read a list length and throw it away:

  | Where | Line |
  |---|---|
  | `codecPeerSharing`'s message decoder — `_ <- CBOR.decodeListLen`, dispatch on the key alone | `$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/PeerSharing/Codec.hs:62-65` |
  | `decodeRemoteAddress` — the address `[0,…]` / `[1,…]` envelope | `$ON/ouroboros-network/api/lib/Ouroboros/Network/PeerSelection/PeerSharing/Codec.hs:51` |
  | the handshake `decodeRefuseReason` **outer** list | `$ON/ouroboros-network/framework/lib/Ouroboros/Network/Protocol/Handshake/Codec.hs:261` |
  | LocalTxMonitor `MsgReplyGetSizes`'s **inner** 3-element list (`decodeSizeAndCapacity`) | `$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/LocalTxMonitor/Codec.hs:156` |

  **Everything else is strict**, including `LocalStateQuery` — which an earlier version of
  this finding wrongly listed as lenient in the title while listing it as strict in the
  body. `LocalStateQuery`'s decoder matches on the full 4-tuple `(stok, f, len, key)`
  (`.../LocalStateQuery/Codec.hs:146-149`), as do `ChainSync`, `BlockFetch`,
  `TxSubmission2`, `KeepAlive`, `LocalTxSubmission`, `LocalTxMonitor`'s outer message
  dispatch, and `Handshake`'s outer message dispatch.
- **Naive-implementation trap**: assuming uniform strictness in either direction — a
  conformance test that feeds `81 00` (length 1) as a PeerSharing `MsgShareRequest` will
  see the Haskell node accept the length, then fail on the missing `word8`, rather than
  reject it cleanly. Do not build a "must reject wrong list length" assertion for the four
  rows above; **do** build one for every other decoder, LocalStateQuery included.
- **Evidence**: `$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/PeerSharing/Codec.hs:62-70`
  ```haskell
      decodeMsg stok = do
        _ <- CBOR.decodeListLen
        key <- CBOR.decodeWord
        case (stok, key) of
          (SingIdle, 0) -> SomeMessage . MsgShareRequest <$> CBOR.decode
  ```
  contrast `.../ChainSync/Codec.hs:145-146` and, for the corrected claim,
  `.../LocalStateQuery/Codec.hs:146-149`
  ```haskell
      decode stok f = do
        len <- CBOR.decodeListLen
        key <- CBOR.decodeWord
        case (stok, f, len, key) of
          (SingIdle, _, 2, 0) -> ... MsgAcquire (SpecificPoint pt)
  ```
- **Consequence if wrong**: only a test-suite mismatch; no interop impact.
- **Test vector**: n/a — this finding constrains what a test suite may assert, not what a
  node may send. (Related: NET-59 records that the *unknown-key* path in the handshake
  version map is likewise lenient, and NET-60 that PeerSharing's `peerAddresses` list
  accepts both definite and indefinite forms.)
- **Existing golden data**: NONE.

### NET-46: `MsgRollForward` is legal from **both** `StNext` sub-states, `MsgAwaitReply` from only one

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: both roll messages are legal from either `StNext` sub-state and `MsgAwaitReply` from only one, which is the transition a from-scratch client breaks on after hours of apparently working sync.
- **Applies to**: all
- **Behaviour**: *(this is the full statement of the `StNext` sub-state rule; NET-19's
  trap bullet restates it in short form — the two overlap deliberately.)*
  The GADT gives `MsgRollForward :: … (StNext any) StIdle` and
  `MsgRollBackward :: … (StNext any) StIdle`, so both are accepted in `StCanAwait` and
  `StMustReply`. `MsgAwaitReply :: … (StNext StCanAwait) (StNext StMustReply)` is accepted
  only once, from `StCanAwait`.
- **Naive-implementation trap**: writing a client that, after `MsgAwaitReply`, expects a
  *different* message set (e.g. requires another `MsgAwaitReply`), or a server that thinks
  it must send `MsgAwaitReply` before every roll-forward. Both are wrong: a server may
  answer `MsgRequestNext` immediately with `MsgRollForward`, and after `MsgAwaitReply` it
  must eventually send exactly one roll message.
- **Evidence**: `$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/ChainSync/Type.hs:119-136`
  ```haskell
      MsgAwaitReply :: Message (ChainSync header point tip)
                               (StNext StCanAwait) (StNext StMustReply)
      MsgRollForward :: header -> tip
                     -> Message (ChainSync header point tip)
                                (StNext any) StIdle
  ```
  codec `.../ChainSync/Codec.hs:149-160` (`(1,1,SingNext SingCanAwait)` vs
  `(2,3,SingNext tok)` where `tok` is either).
- **Consequence if wrong**: silently disconnected, or a stall on the "am I caught up?"
  transition — the exact place where a from-scratch client tends to break after hours of
  apparently-working sync.
- **Test vector**: `81 00` → `81 01` → (long wait) → `83 02 <header> <tip>`.
- **Existing golden data**: `.../cddl/specs/chain-sync.cddl`.

### NET-47: Connection lifecycle timeouts you must respect: 60 s TIME-WAIT, 5 s protocol-idle (2 s local)

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the connection-manager timers are local resource policy; the half Bean cannot choose is that the *peer* holds its own TIME-WAIT, so an immediate reconnect from the same local port is refused.
- **Applies to**: all
- **Behaviour**: after a connection is demoted to cold the outbound side waits
  `defaultProtocolIdleTimeout = 5` s (local/NtC: `local_PROTOCOL_IDLE_TIMEOUT = 2` s)
  before closing, and then holds the connection in `TerminatingState` for
  `defaultTimeWaitTimeout = 60` s (local: `local_TIME_WAIT_TIMEOUT = 0`). During TIME-WAIT
  a new inbound connection from the same peer is refused. **"Same peer" means the same
  remote `SockAddr` including the port**: the connection-manager state map is keyed on
  `remoteAddress connId` (`.../ConnectionManager/Core.hs:991`), so the refusal only bites
  when the reconnect comes from the *same source port*. A client that reconnects from a
  fresh ephemeral port is a different key and is accepted immediately.
  ⚠ *Constants (60 s, 5 s, 2 s, 0) unconfirmed against `ouroboros-network` 1.2; read from
  the 1.1.0.0 tip. Both are operator-configurable in `cardano-node` via `TimeWaitTimeout`
  / `ProtocolIdleTimeout` (`$CN/cardano-node/src/Cardano/Node/Configuration/POM.hs:368-369,
  751-753`), which default to these values.*
- **Naive-implementation trap**: immediately reconnecting after your own clean shutdown
  **from the same local port** — the peer is in TIME-WAIT and will drop you, which looks
  like a ban. The inverse trap is a conformance test that expects *any* reconnect to be
  refused; one from a new ephemeral port is not.
- **Evidence**: `$ON/ouroboros-network/framework/lib/Ouroboros/Network/ConnectionManager/Core.hs:270-279`
  ```haskell
  defaultTimeWaitTimeout :: DiffTime
  defaultTimeWaitTimeout = 60
  defaultProtocolIdleTimeout :: DiffTime
  defaultProtocolIdleTimeout = 5
  ```
  local overrides `$ON/ouroboros-network/lib/Ouroboros/Network/Diffusion/Configuration.hs:102-108`;
  `$ON/ouroboros-network/lib/Ouroboros/Network/Diffusion.hs:379-380, 507-508` are the
  `dcTimeWaitTimeout` / `dcProtocolIdleTimeout` **configuration fields**, which
  `cardano-node` fills from `TimeWaitTimeout` / `ProtocolIdleTimeout` with these same
  defaults (`$CN/cardano-node/src/Cardano/Node/Configuration/POM.hs:368-369, 751-753`) —
  so an operator can change them and a conformance suite must not hard-code them.
- **Consequence if wrong**: reconnect storms that look like the peer banning you.
- **Test vector**: close cleanly, then reconnect within 60 s **binding the same local
  port** → refused. A reconnect from an ephemeral port is a new key and is accepted; that
  is the case most likely to be mistaken for a broken TIME-WAIT implementation.
- **Existing golden data**: `$ON/ouroboros-network/framework/tests-lib/Test/Ouroboros/Network/ConnectionManager/Timeouts.hs:126-202`.

### NET-48: `MsgReplyVersions` (simultaneous open) makes *both* sides choose, and a refusal there is silent

- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — interoperability: simultaneous open is the normal path on duplex NtN, and only a symmetric selection rule makes both sides reach the same version.
- **Applies to**: NtN (duplex connections only)
- **Behaviour**: when both sides connect to each other at once, both send
  `MsgProposeVersions`; each decodes the peer's as `MsgReplyVersions` in `StConfirm`, and
  each independently runs `acceptOrRefuse`. Because the algorithm (greatest common key,
  then `acceptableVersion`) is symmetric, both reach the same conclusion. If a side
  refuses, it **closes the connection without sending `MsgRefuse`**.
- **Naive-implementation trap**: treating a second `MsgProposeVersions` as a protocol error
  (it is the normal simultaneous-open path on duplex NtN); or implementing an asymmetric
  selection rule (e.g. "prefer my configured default") that makes the two sides disagree.
- **Evidence**: `$ON/ouroboros-network/framework/lib/Ouroboros/Network/Protocol/Handshake/Type.hs:145-153`
  ```
  -- On simultaneous open both sides will send `MsgProposeVersions`, which will be
  -- decoded as `MsgReplyVersions`.  It is a terminal message of the protocol.  It
  -- is important to stress that in this case both sides will make the choice
  -- which version and parameters to pick.  Our algorithm for picking version is
  -- symmetric, which ensures that both sides will end up with the same choice.
  -- If one side decides to refuse the version it will close the connection,
  -- without sending the reason to the other side.
  ```
  client handling `.../Handshake/Client.hs:120-130`.
- **Consequence if wrong**: connection torn down with no diagnostic; or the two sides start
  mini-protocols at different negotiated versions and mis-decode headers.
- **Test vector**: both sides send `82 00 a2 0e … 0f …` at once → both must proceed at 15
  without any further handshake message.
- **Existing golden data**: `$ON/ouroboros-network/protocols/tests-lib/Ouroboros/Network/Protocol/Handshake/Test.hs`.

### NET-49: The peer's keep-alive responder starts on **any** on-demand traffic and then holds a 97 s deadline — open ChainSync and you have 97 s to send `MsgKeepAlive`

- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — interoperability: the peer's keep-alive responder starts on Bean's first ChainSync SDU and then holds a 97 s deadline, so Bean must send `MsgKeepAlive` on the peer's clock rather than its own.
- **Applies to**: NtN (keep-alive is protocol 8)
- **Behaviour**: keep-alive's responder is registered with `StartOnDemandAny`, which the
  mux documents as *"Like `StartOnDemand`, but start a mini-protocol if data is received
  for **any** mini-protocol set to `StartOnDemand`."* So the peer's keep-alive server is
  spun up by the first SDU you send on *any* on-demand protocol — typically your first
  ChainSync `MsgRequestNext`, before you have touched protocol 8 at all. It then sits in
  `StClient` awaiting your `MsgKeepAlive`, and `StClient` carries a **97 s** time limit.

  **A node that opens ChainSync and never sends a keep-alive is therefore dropped 97 s
  later**, with no protocol-level message and nothing wrong with the chain-sync exchange
  itself.

  The reference client does not wait: `keepAliveClient` sends `MsgKeepAlive` with a
  freshly drawn random `Word16` cookie *immediately* on start, and then once per
  `keepAliveInterval` — which consensus wires as `KeepAliveInterval 10`, i.e. every 10 s,
  with a new random cookie each round. Cookie echo rules are NET-35.
  ⚠ *Constants (97 s, 10 s interval) unconfirmed against `ouroboros-network` 1.2 /
  `ouroboros-consensus` 4.1; read from the 1.1.0.0 / 4.0.0.0 tip.*
- **Naive-implementation trap**: treating keep-alive as optional, or as something to start
  "later, once sync is working". Both produce a connection that dies silently about a
  minute and a half into every session — reliably enough to look like network flakiness or
  peer churn rather than a missing message. The mirror trap is implementing keep-alive but
  starting the timer only after *you* first touch protocol 8: the peer's timer started
  earlier, when your first ChainSync SDU arrived.
- **Evidence**: `StartOnDemandAny` semantics —
  `$ON/network-mux/src/Network/Mux/Types.hs:172-175`
  ```haskell
      -- | Like `StartOnDemand`, but start a mini-protocol if data is received for
      -- any mini-protocol set to `StartOnDemand`.
    | StartOnDemandAny
  ```
  keep-alive is the protocol registered that way —
  `$ON/cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:308-313`
  ```haskell
                MiniProtocol {
                  miniProtocolNum    = keepAliveMiniProtocolNum,
                  miniProtocolStart  = StartOnDemandAny,
  ```
  the deadline — `$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/KeepAlive/Codec.hs:104-106`
  ```haskell
      timeLimitForState SingClient = Just 97
      timeLimitForState SingServer = Just 60 -- TODO: #2505 should be 10s.
  ```
  the reference client's immediate first send and 10 s cadence —
  `$ON/ouroboros-network/lib/Ouroboros/Network/KeepAlive.hs:55-59, 94-102`
  ```haskell
  keepAliveClient ... KeepAliveInterval { keepAliveInterval } =
      let (cookie, rng) = random inRng in
      KeepAliveClient $ do
        startTime <- getMonotonicTime
        return $ SendMsgKeepAlive (Cookie cookie) (go rng startTime)
  ...
        Continue -> let (cookie, rng') = random rng in
                    pure (SendMsgKeepAlive (Cookie cookie) $ go rng' now)
  ```
  `KeepAliveInterval 10` and the responder wiring —
  `OC/ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToNode.hs:1112` (client) and `:1123-1129` (`aKeepAliveServer` running
  `timeLimitsKeepAlive`).
- **Consequence if wrong**: silent disconnect roughly 97 s after your first ChainSync
  message, repeatedly, on every peer. Diagnosed as flakiness far more often than as a
  missing keep-alive.
- **Test vector**: after handshake, send only `<ts> 00 02 00 02 81 00` (ChainSync
  `MsgRequestNext`) and nothing else. A conforming peer closes the connection at ~97 s.
  Send `<ts> 00 08 00 03 82 00 01` (`MsgKeepAlive` cookie 1 on protocol 8) within that
  window and the peer replies `<ts> 80 08 00 03 82 01 01` and the deadline resets.
- **Existing golden data**: `.../cddl/specs/keep-alive.cddl:9-11` for the message shapes;
  no golden data for the timing.

### NET-50: The Byron NtN header carries an extra `[[0|1, size], #6.24(…)]` nested-context envelope that no other era has

- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — interoperability, and it is what makes syncing from genesis possible at all: era index 0 carries a nested-context envelope no other era has.
- **Applies to**: NtN v14+ with `CardanoNodeToNodeVersion2`, Byron-era headers only
- **Behaviour**: at era index 0 the HFC payload is **not** a bare `#6.24(bytes)` the way
  every Shelley-based era's is. Byron's header serialisation goes through a *nested
  context* that distinguishes an epoch-boundary block (EBB) from a regular block and
  carries a block-size hint, so the full ChainSync header term is

  ```
  [0, [ [0|1, size:word32], #6.24(bytes) ]]     -- 0 = boundary (EBB), 1 = regular
  ```

  The discriminant is a `word8` written by `encodeDiskDepIx`, and `reconstructNestedCtxt`
  reads exactly the first two bytes of the prefix to recover it: byte 0 is the
  `encodeListLen 2`, byte 1 is the 0-or-1. The `size` is `getSizeInBytes` of the context,
  a block-size hint, not the length of the following byte string.
- **Naive-implementation trap**: writing one loop over the `ns8` era index that treats
  every payload as `#6.24(bytes .cbor era.header)`. That works for indices 1–7 and fails
  at index 0 — which is every header before the Shelley hard fork, i.e. **the first ~4.5 M
  slots of mainnet**. A from-scratch syncer built and tested against recent chain segments
  will pass every test and then be unable to sync from genesis.
- **Evidence**: `OC/ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Node/Serialisation.hs:215-230`
  ```haskell
  instance EncodeDiskDepIx (NestedCtxt Header) ByronBlock where
    encodeDiskDepIx _ccfg (SomeSecond (NestedCtxt ctxt)) =
      mconcat [ CBOR.encodeListLen 2
              , case ctxt of
                  CtxtByronBoundary size -> CBOR.encodeWord8 0 <> CBOR.encodeWord32 (getSizeInBytes size)
                  CtxtByronRegular  size -> CBOR.encodeWord8 1 <> CBOR.encodeWord32 (getSizeInBytes size) ]
  ```
  and the decoder at `:243-248` (`enforceSize "decodeDiskDepIx ByronBlock" 2`, then
  `decodeWord8 >>= \case 0 -> … CtxtByronBoundary; 1 -> … CtxtByronRegular`), plus
  `reconstructNestedCtxt` at `:205-213` (`reconstructPrefixLen _ = PrefixLen 2`).
  Grammar: `OC/ouroboros-consensus-cardano/cddl/node-to-node/chainsync/header.cddl:11-15`
  ```
  byronHeader = [byronRegularIdx, #6.24(bytes .cbor byron.blockhead)]
              / [byronBoundaryIdx, #6.24(bytes .cbor byron.ebbhead)]
  byronBoundaryIdx = [0, base.word32]
  byronRegularIdx = [1, base.word32]
  ```
- **Consequence if wrong**: you cannot sync the Byron portion of the chain at all — the
  header decode fails on the very first block after genesis, and the connection is torn
  down as a `DecoderFailure`.
- **Test vector**: EBB header, from the golden `Header_Byron_EBB`:
  `82 00 82 82 00 18 5e d8 18 58 50 <80 bytes>` = `[0, [[0, 94], #6.24(80 bytes)]]`.
  Regular header, from `Header_Byron_regular`:
  `82 00 82 82 01 19 03 65 d8 18 59 02 5e <606 bytes>` = `[0, [[1, 869], #6.24(606 bytes)]]`.
  Note the second element of the inner pair is a `word32`-valued size, so it may be
  encoded `18 xx`, `19 xxxx` or `1a xxxxxxxx` depending on magnitude.
- **Existing golden data**:
  `OC/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/{Header,SerialisedHeader}_Byron_{EBB,regular}`;
  grammar in `cddl/node-to-node/chainsync/header.cddl:11-15`.

### NET-51: TxSubmission2 payloads carry the HFC era envelope — txid is `[eraIdx, hash]` and tx is `[eraIdx, #6.24(bytes)]`, with Byron special-cased

- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — interoperability: transactions and their ids travel in the `ns8` era envelope, which is a different table from the block era tag space.
- **Applies to**: NtN v14+ with `CardanoNodeToNodeVersion2`
- **Behaviour**: both `GenTx` and `GenTxId` for `HardForkBlock` are encoded through
  `dispatchEncoder`, i.e. the same `ns8` envelope as headers (NET-22):

  ```
  txId  = [eraIdx, <era transaction_id>]        Conway: 82 06 58 20 <32 bytes>
  tx    = [eraIdx, #6.24(bytes .cbor era.tx)]   Conway: 82 06 d8 18 <len> <bytes>
  ```

  **Byron (index 0) is special in both cases** and does *not* use CBOR-in-CBOR. A Byron
  transaction is `[0, <byron.transaction>]` where `byron.transaction` is itself a tagged
  4-way union `[0, [byron.tx, [+ byron.twit]]] / [1, any] / [2, any] / [3, any]`
  (tx / certificate / update / vote), so the full term is `[0, [0..3, …]]` — two nested
  discriminants, neither of them a tag-24 wrapper. Byron txids are shaped the same way:
  `[0, [0..3, <hash>]]`.
- **Naive-implementation trap**: sending or expecting a bare 32-byte hash as a txid on
  TxSubmission2 — see NET-30, where this also corrupts the announced size. And, for the
  transaction body, reusing the *block* era tag table (Byron EBB 0, Byron regular 1,
  Shelley 2, …) instead of the `ns8` index table (Byron 0, Shelley 1, …): transactions use
  `ns8`, like headers, not the block tag space.
- **Evidence**: `OC/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Serialisation/SerialiseNodeToNode.hs:154-166`
  ```haskell
  instance SerialiseHFC xs => SerialiseNodeToNode (HardForkBlock xs) (GenTx (HardForkBlock xs)) where
    encodeNodeToNode = dispatchEncoder `after` (getOneEraGenTx   . getHardForkGenTx)
  instance SerialiseHFC xs => SerialiseNodeToNode (HardForkBlock xs) (GenTxId (HardForkBlock xs)) where
    encodeNodeToNode = dispatchEncoder `after` (getOneEraGenTxId . getHardForkGenTxId)
  ```
  Byron shapes:
  `OC/ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Node/Serialisation.hs:141-149`.
  Grammars: `OC/ouroboros-consensus-cardano/cddl/node-to-node/txsubmission2/tx.cddl` and
  `txId.cddl` (the latter with the harmless era-order slip noted in *Source provenance* —
  it lists babbage last; the code uses era-list order).
- **Consequence if wrong**: every transaction exchange fails to decode; tx diffusion in
  both directions stops and the peer disconnects with a `DecoderFailure`.
- **Test vector**: `GenTxId_Conway` = `82 06 58 20 <32 bytes>` (36 bytes total);
  `GenTx_Conway` = `82 06 d8 18 4e <14 bytes>` (19 bytes total);
  `GenTxId_Byron` = `82 00 82 00 58 20 <32 bytes>` (38 bytes total — note the *two*
  nested discriminants).
- **Existing golden data**:
  `OC/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/{GenTx,GenTxId}_{Byron,Shelley,…,Dijkstra}`;
  grammars `cddl/node-to-node/txsubmission2/{tx,txId}.cddl`.

### NET-52: The announced transaction size is computed and re-checked with the *same* consensus function on both sides

- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — interoperability: both ends call consensus' `txWireSize`, so Bean must announce and check the same quantity; the ±32 tolerance hides small errors, not the tag-24 and era envelopes.
- **Applies to**: all NtN
- **Behaviour**: NET-30 gives the wire shape and the ±32 tolerance; this finding records
  the accounting rule that makes it work. The size in `MsgReplyTxIds` is not a
  transport-level byte count computed by the network layer: **both** ends call consensus'
  `txWireSize`.

  - The **outbound** side announces `txWireSize` of the transaction it is offering
    (`NodeKernel.hs:921-927`).
  - The **inbound** side is handed `txWireSize` as its `txSize` callback
    (`Network/NodeToNode.hs:360`) and applies it to the *decoded* transaction, then
    compares fuzzily.

  So the two numbers agree by construction between two reference nodes, and the ±32
  tolerance exists to absorb small disagreements — including the HFC `+2`
  (`+3` for an era index > 23) that `txWireSize` adds on top of the per-era
  `wrapCBORinCBOROverhead (tx ^. wireSizeTxF)`.
  ⚠ *Constants (`±32`, the `<= 23` era-index threshold) unconfirmed against
  `ouroboros-network` 1.2 / `ouroboros-consensus` 4.1.*
- **Naive-implementation trap**: computing the size from a different quantity at each end
  — e.g. announcing the ledger body size while validating against the wire length. Being
  off by "a few" bytes is fine; being off by the tag-24 wrapper *plus* the era envelope is
  more than 32 and is a disconnect. Also: assuming the check is a validity rule you can
  relax. It is enforced by the peer, not by you.
- **Evidence**: outbound —
  `OC/ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:921-927`;
  inbound wiring —
  `OC/ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToNode.hs:360`
  ```haskell
                  (txDecisionPolicy miniProtocolParameters)
                  (getMempoolWriter getMempool)
                  txWireSize
  ```
  the HFC overhead —
  `OC/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Mempool.hs:312-324`;
  the comparison — `$ON/ouroboros-network/lib/Ouroboros/Network/TxSubmission/Inbound/V2.hs:410-429`.
- **Consequence if wrong**: `ProtocolErrorTxSizeError` and a disconnect once the error
  exceeds 32 bytes; below that, nothing at all, which makes partial mistakes hard to spot
  until a transaction of an unusual size crosses the threshold.
- **Test vector**: see NET-30's boundary vector (`18 ee` accepted, `18 ef` rejected for a
  206-byte Conway transaction).
- **Existing golden data**:
  `OC/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/GenTx_*` —
  each file's byte length **is** its `txWireSize`, so the goldens double as size fixtures.

### NET-53: The node-to-client handshake has **no protocol-level time limit** at all

- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: CLIENT-CONTRACT — the reference leaves the NtC handshake untimed, and a 10 s cutoff added "to be safe" trips real `cardano-cli` on a loaded machine; no conformance assertion may require the NtN timeout here either.
- **Applies to**: NtC (all versions)
- **Behaviour**: on NtC, both the client and the server pass `noTimeLimitsHandshake` to
  the handshake driver. Nothing at the mini-protocol layer bounds how long either side may
  sit in `StPropose` or `StConfirm`. The only two things that bound an NtC handshake are:

  1. the **5760-byte** limit per state, which *is* applied on NtC (NET-14); and
  2. the bearer-level `sduHandshakeTimeout = 10` s, which only starts once a header byte
     has arrived (NET-04) — a peer that sends nothing at all is not timed out by it either.

  This is a deliberate asymmetry with NtN, where `timeLimitsHandshake` (10 s per state) is
  wired in. NtC runs over a trusted local socket, so the strictness is not needed.
- **Naive-implementation trap**: writing one handshake implementation and one conformance
  assertion for both suites. A suite that asserts *"the peer closes the connection after
  10 s of silence in `StPropose`"* is **correct for NtN and wrong for NtC** — it will fail
  a conforming NtC server. The converse trap is an NtC client that assumes it may take
  arbitrarily long *after* starting to write: once its first header byte lands, the 10 s
  SDU timeout applies.
- **Evidence**: NtC client — `$ON/cardano-diffusion/lib/Cardano/Network/NodeToClient.hs:244`
  and `:293`
  ```haskell
      ConnectToArgs {
        ctaHandshakeCodec      = nodeToClientHandshakeCodec,
        ctaHandshakeTimeLimits = noTimeLimitsHandshake,
  ```
  NtC server — `$ON/cardano-diffusion/lib/Cardano/Network/Diffusion.hs:92-101`
  ```haskell
        daNtcHandshakeArguments =
          HandshakeArguments {
              haHandshakeCodec   = NodeToClient.nodeToClientHandshakeCodec,
              ...
              haTimeLimits = noTimeLimitsHandshake
            }
  ```
  contrast the NtN paths at `Diffusion.hs:82-91` (`haTimeLimits = timeLimitsHandshake`)
  and `NodeToNode.hs:516` (`ctaHandshakeTimeLimits = timeLimitsHandshake`).
- **Consequence if wrong**: a conformance suite rejects a correct implementation; or, in
  the other direction, an NtC server implementation adds a 10 s cutoff that real
  `cardano-cli` / client tooling occasionally trips over on a loaded machine.
- **Test vector**: open an NtC connection, send nothing, wait 60 s → the server must
  **not** close on a handshake time limit. Repeat on NtN → the server closes at ~10 s.
- **Existing golden data**: NONE (this is an absence; it can only be tested by observation).

### NET-54: `MsgQueryReply` requires a successful negotiation first — a version or magic mismatch yields `MsgRefuse` even with `query = true`

- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — interoperability: `query` does not short-circuit negotiation, so a stale proposal or a wrong network magic is refused before the query branch is reached, and that refusal carries the version list a prober wanted.
- **Applies to**: NtN v14+, NtC v16+
- **Behaviour**: the `query` flag does not short-circuit negotiation. The server runs
  `acceptOrRefuse` **first**, and only reaches the `MsgQueryReply` branch on the
  `Right (_, _, agreedData) | query agreedData` case — that is, only when a common version
  was found *and* its version data decoded *and* `acceptableVersion` accepted it (which,
  for Cardano, requires the network magic to match). Any failure lands in the `Left
  vReason` branch and produces `MsgRefuse`, with `query = true` making no difference.
- **Naive-implementation trap**: building a query/probing tool that proposes one stale or
  future version with `query = true`, receives `82 02 …`, and reports it as "the peer does
  not support handshake queries" or as a transport error. It is an ordinary refusal, and
  it carries useful information: `VersionMismatch` lists the versions the peer *does*
  support (NET-16), which is very often the answer the tool wanted anyway. The same trap
  bites a probe pointed at the wrong network — wrong magic refuses before the query branch
  is ever considered.
- **Evidence**: `$ON/ouroboros-network/framework/lib/Ouroboros/Network/Protocol/Handshake/Server.hs:36-48`
  ```haskell
        MsgProposeVersions vMap  ->
          case acceptOrRefuse codec acceptVersion versions vMap of
            Right (_, _, agreedData) | query agreedData ->
              Yield (MsgQueryReply $ encodeVersions encodeData versions) ...
            Right (r, vNumber, agreedData) ->
              Yield (MsgAcceptVersion vNumber $ encodeData vNumber agreedData) ...
            Left vReason ->
              Yield (MsgRefuse vReason) ...
  ```
  — the `query` guard sits *inside* the `Right` branch, after `acceptOrRefuse` has already
  succeeded.
- **Consequence if wrong**: probing tools misreport peers as unqueryable or unreachable;
  worse, an operator concludes a relay is down when it merely refused a stale proposal.
- **Test vector**: propose `{14: [764824073, false, 0, true]}` to a node that supports 14
  on mainnet → `82 03 a2 …` (`MsgQueryReply`). Propose the same with magic `1` (wrong
  network) → `82 02 83 02 0e …` (`MsgRefuse (Refused 14 …)`). Propose `{13: […]}` with
  `query = true` → `82 02 82 00 82 0e 0f` (`MsgRefuse (VersionMismatch [14,15] [])`).
- **Existing golden data**: `.../cddl/specs/handshake-node-to-node-v14.cddl:14` (query
  reply shape), `:27-34` (refuse reasons).

### NET-55: `MsgAcceptVersion` naming a version the client cannot decode is a decoder `fail` — a bare close, not a `MsgRefuse`

- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — interoperability: the accepted version must be one of the proposed keys echoed byte-exact, because the client's failure here is a bare close with nothing on the wire to diagnose.
- **Applies to**: NtN + NtC
- **Behaviour**: when the client decodes `MsgAcceptVersion` in `StConfirm`, it runs the
  version-number codec on the term the server sent. Unlike the *proposal* path — where an
  unrecognised key is silently skipped (NET-13) — an unrecognised version here is a hard
  `fail` inside the CBOR decoder:
  `"codecHandshake.MsgAcceptVersion: not recognized version: …"`. A `fail` in a codec
  produces a `DecoderFailure` and a bare connection close; **no `MsgRefuse` is sent**, so
  the server learns nothing.

  This is distinct from, and happens earlier than, the client-side `NotRecognisedVersion`
  check of NET-11: that one rejects a version the client *can* decode but did not propose.
  Here the byte sequence itself is not a version number the client's codec admits.
- **Naive-implementation trap**: implementing the **server** side and echoing a version in
  some normalised or re-derived form rather than the exact key the client proposed — for
  example emitting `TInt 16` on an NtC connection where the client proposed `TInt 32784`
  (NET-08), or emitting a version the client never offered. The client dies in its decoder
  with no diagnostic on the wire, which is close to undebuggable from the server side.
  **Echo one of the proposed keys, byte-exact.**
- **Evidence**: `$ON/ouroboros-network/framework/lib/Ouroboros/Network/Protocol/Handshake/Codec.hs:165-171`
  ```haskell
            (SingConfirm, 1, 3) -> do
              v <- decodeTerm versionNumberCodec <$> CBOR.decodeTerm
              case v of
                -- at this stage we can throw exception when decoding
                -- version number: 'MsgAcceptVersion' must send us back
                -- version which we know how to decode
                Left e -> fail ("codecHandshake.MsgAcceptVersion: not recognized version: " ++ show e)
                Right vNumber -> SomeMessage . MsgAcceptVersion vNumber <$> CBOR.decodeTerm
  ```
  contrast the lenient proposal path at `:225-234` (NET-13, NET-59).
- **Consequence if wrong**: the client closes with no message; from the server's side the
  connection simply vanishes immediately after it sent an apparently valid acceptance.
- **Test vector**: as a server, answer a proposal of `{14: …, 15: …}` with
  `83 01 18 63 84 …` (accepting version 99) → the client closes without sending anything.
  Answer with `83 01 0f 84 …` (version 15) → the client proceeds.
- **Existing golden data**: `$ON/ouroboros-network/protocols/tests-lib/Ouroboros/Network/Protocol/Handshake/Test.hs`.

### NET-56: The ChainSync `StIdle` timeout is enforced by the **server** against an idle client, and is operator-configurable

- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MAY-HARDEN — the server-side idle timeout is an operator knob Bean may set as it likes; what is not free is Bean's *client* keeping a request outstanding at the tip, since a real peer drops an idle client after ≈56 minutes.
- **Applies to**: NtN (consensus wiring)
- **Behaviour**: NET-24 lists the `StIdle` limit; this finding records **which side
  enforces it and against whom**. `StIdle` is the state in which the *client* holds
  agency, so its timeout is run by the **chain-sync server** against a client that has
  stopped asking for anything. A client that reaches the tip and stops sending
  `MsgRequestNext` — rather than keeping one outstanding — is dropped after
  `defaultChainSyncIdleTimeout = 3373` s (≈56 min).

  The value is operator-configurable in `cardano-node` through `ChainSyncIdleTimeout`, and
  the value **`0` disables the timeout entirely** (it maps to `ChainSyncNoIdleTimeout`,
  which makes `stateToLimit SingIdle` return `Nothing`). So a conformance suite must treat
  both "closes at 3373 s" and "never closes" as valid server behaviour, depending on
  configuration.
  ⚠ *Constant (3373 s) unconfirmed against `cardano-diffusion` 1.1.1; read from the
  1.0.0.0 tip, and operator-overridable in any case.*
- **Naive-implementation trap**: assuming the ChainSync timeouts are all client-side
  protections against a slow server. Three of the four are; `StIdle` runs the other way.
  A follower that deliberately idles at the tip (a common design for a light indexer that
  polls) is disconnected roughly hourly and usually blames the peer.
- **Evidence**: `$ON/cardano-diffusion/protocols/lib/Cardano/Network/Protocol/ChainSync/Codec/TimeLimits.hs:59-62`
  ```haskell
      stateToLimit SingIdle rnd | ChainSyncIdleTimeout timeout <- idleTimeout = (Just timeout, rnd)
                                | otherwise                                   = (Nothing, rnd)
  ```
  the server side always constructs its limits with `IsNotTrustable` —
  `OC/ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToNode.hs:885`
  ```haskell
            (chainSyncTimeouts IsNotTrustable)
            channel
            $ chainSyncServerPeer
  ```
  (the client side at `:845` passes the peer's actual flag). Default —
  `$ON/cardano-diffusion/lib/Cardano/Network/Diffusion/Configuration.hs:76-77`. Node
  override, including the `0` case —
  `$CN/cardano-node/src/Cardano/Node/Run.hs:513-517`
  ```haskell
    customizeChainSyncTimeout = case ncChainSyncIdleTimeout nc of
      NoTimeoutOverride -> Configuration.defaultChainSyncIdleTimeout
      TimeoutOverride t | t == 0    -> ChainSyncNoIdleTimeout
                        | otherwise -> ChainSyncIdleTimeout t
  ```
- **Consequence if wrong**: long-idle followers are disconnected about every 56 minutes,
  looking like peer churn; or, implementing the server side, you never drop a client that
  has stopped participating and leak connection slots.
- **Test vector**: as a chain-sync client, complete an intersection, then send nothing for
  3373 s → a stock server closes with `ExceededTimeLimit StIdle`. With
  `ChainSyncIdleTimeout: 0` in the server's configuration, it must not close.
- **Existing golden data**: `$ON/cardano-diffusion/protocols/tests-lib/Cardano/Network/Protocol/ChainSync/Codec/TimeLimits/Test.hs`.

### NET-57: `MsgReplyGetMeasures` pairs are `[size, capacity]` — the reverse of `MsgReplyGetSizes`

- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: CLIENT-CONTRACT — the pair order is reversed relative to `MsgReplyGetSizes` and both members are integers, so a swap silently hands operators and submission tooling wrong mempool numbers.
- **Applies to**: NtC ≥ 20 (`MsgGetMeasures` / `MsgReplyGetMeasures`)
- **Behaviour**: LocalTxMonitor reports mempool occupancy through two messages that use
  **opposite field orders**, with no type-level difference to catch a swap:

  | Message | Encoder | Order |
  |---|---|---|
  | `MsgReplyGetSizes` | `encodeWord32 (capacityInBytes sz)`, `encodeWord32 (sizeInBytes sz)`, `encodeWord32 (numberOfTxs sz)` | **capacity, size, count** |
  | `MsgReplyGetMeasures` map values | `encodeInteger (size sc)`, `encodeInteger (capacity sc)` | **size, capacity** |

  Every field is a non-negative integer, so a transposition is accepted by both the codec
  and any CDDL validation, and surfaces only as implausible numbers much later.
- **Naive-implementation trap**: writing one `SizeAndCapacity` record and one
  encode/decode pair, then reusing it for both messages. The names line up; the wire order
  does not.
- **Evidence**: `$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/LocalTxMonitor/Codec.hs:93-99`
  ```haskell
        MsgReplyGetSizes sz ->
             CBOR.encodeListLen 2 <> CBOR.encodeWord 10
          <> CBOR.encodeListLen 3
          <> CBOR.encodeWord32 (capacityInBytes sz)
          <> CBOR.encodeWord32 (sizeInBytes sz)
          <> CBOR.encodeWord32 (numberOfTxs sz)
  ```
  and `:196-200`
  ```haskell
  encodeSizeAndCapacity sc =
    CBOR.encodeListLen 2 <>
    CBOR.encodeInteger (size sc) <>
    CBOR.encodeInteger (capacity sc)
  ```
  Note also that the `decodeSizeAndCapacity` counterpart discards its list length
  (`:156`, see NET-45), so a wrong-length inner pair will not be rejected cleanly either.
- **Consequence if wrong**: silently wrong mempool numbers reported to operators and to
  submission tooling — e.g. a wallet that believes the mempool is 2 MB full when it holds
  1234 bytes, and backs off submitting.
- **Test vector**: `81 0b` (`MsgGetMeasures`) → txCount 5 with one measure `"bytes"`,
  size 1234, capacity 2097152:
  `83 0c 05 a1 65 62 79 74 65 73 82 19 04 d2 1a 00 20 00 00`.
  Compare `81 09` (`MsgGetSizes`) → `82 0a 83 1a 00 20 00 00 19 04 d2 05`, where the same
  two numbers appear in the opposite order.
- **Existing golden data**: `.../cddl/specs/local-tx-monitor.cddl:21-35`.

### NET-58: The mux direction-bit haddock is inverted — the spec and the code agree with each other, not with the comment

- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the direction bit is framing every peer depends on, and the defect is in the haddock rather than the code: follow the specification and the implementation, and report the comment upstream.
- **Applies to**: all NtN and NtC versions (framing is unversioned)
- **Behaviour**: this is a documentation defect with a protocol-breaking consequence, so
  it is recorded as a finding rather than left as a note on NET-01.

  The haddock block immediately above `encodeSDU` states the direction bit backwards:

  ```
  -- * @d@: mini-protocol direction (`MiniProtocolDir`):
  --     * 1 - initiator direction
  --     * 0 - responder direction
  ```

  The code four lines below it does the opposite — `InitiatorDir` is `n`, `ResponderDir`
  is `n .|. 0x8000` — and the network specification agrees with the *code*:
  `mux.tex:97-99` reads *"The mode is set to $0$ in segments from the initiator, i.e. the
  side that initially has agency and $1$ in segments from the responder."*

  **Normative order of authority for this bit: `mux.tex` and the implementation; the
  haddock is wrong and should be ignored.**
- **Naive-implementation trap**: reading the haddock — the nearest and most natural
  documentation for anyone implementing `encodeSDU` — and setting the bit accordingly.
  Every SDU is then routed to the wrong mini-protocol instance (NET-01), and the failure
  is a decode error inside an unrelated protocol, which points the investigation at the
  wrong place. The second-order trap is worse: an implementer who gets the bit right by
  copying real traffic may later "fix" it to match the comment.
- **Evidence**: the comment —
  `$ON/network-mux/src/Network/Mux/Codec.hs:29-32`; the code —
  `:47-49`
  ```haskell
    putNumAndMode :: MiniProtocolNum -> MiniProtocolDir -> Word16
    putNumAndMode (MiniProtocolNum n) InitiatorDir = n
    putNumAndMode (MiniProtocolNum n) ResponderDir = n .|. 0x8000
  ```
  the specification — `$ON/docs/network-spec/mux.tex:97-99`.
- **Consequence if wrong**: every SDU misrouted; the connection dies during or immediately
  after the first mini-protocol exchange. See NET-01 for the full framing rule.
- **Test vector**: as initiator, ChainSync `MsgRequestNext` is
  `<ts> 00 02 00 02 81 00` — mini-protocol word `0x0002`, **bit 15 clear**. The
  responder's reply carries `0x8002`. If your encoder produces `80 02` as the initiator,
  you have implemented the comment.
- **Existing golden data**: `$ON/docs/network-spec/mux.tex:97-99` is the normative text.

### NET-59: Unrecognised handshake version keys bypass the ordering check entirely

- **Severity**: COSMETIC
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MAY-HARDEN — no conforming peer sends an out-of-order key, so a stricter decoder is invisible on the wire; the finding only rules out a conformance assertion that the reference rejects one.
- **Applies to**: NtN + NtC
- **Behaviour**: NET-13 states that `decodeVersions` requires strictly ascending
  *recognised* keys and that `prev` is not advanced across a skipped key. The consequence
  worth stating separately is that an unrecognised key is not order-checked **at all** —
  the `Left _ -> go (pred l) prev vs` branch returns before `next > prev` is ever
  evaluated. So a proposal map whose keys are `{14, 99, 15}` in that wire order is
  **accepted** (99 is unknown and skipped; 14 then 15 are ascending), while `{15, 14}` is
  rejected.

  This makes the ordering rule "strictly ascending across the *recognised* subsequence",
  not "strictly ascending across the map".
- **Naive-implementation trap**: none on the sending side — emitting a properly sorted
  definite-length map (NET-13) satisfies both readings. This matters only for a
  conformance suite: a test asserting *"any out-of-order key is rejected"* will fail
  against the reference implementation whenever the out-of-order key is one the peer does
  not recognise.
- **Evidence**: `$ON/ouroboros-network/framework/lib/Ouroboros/Network/Protocol/Handshake/Codec.hs:225-234`
  ```haskell
      go !l !prev !vs = do
        vNumberTerm <- CBOR.decodeTerm
        vParams <- CBOR.decodeTerm
        case decodeTerm versionNumberCodec vNumberTerm of
          -- error when decoding un-recognized version; skip the version
          Left _        -> go (pred l) prev vs        -- <-- returns before any ordering check
          Right vNumber -> do
            let next = Just vNumber
            unless (next > prev) $ fail "codecHandshake.Propose: unordered version"
  ```
- **Consequence if wrong**: a strictness assertion in a test suite fails against a
  conforming peer. No interop risk in either direction.
- **Test vector**: NtN propose a definite map with keys in wire order `14, 99, 15` →
  accepted, negotiating 15. Propose `15, 14` → `fail "codecHandshake.Propose: unordered
  version"` and a bare close.
- **Existing golden data**: `.../cddl/specs/handshake-node-to-client.cddl:16-18` (states
  the sorting and definite-length rules, but not the unknown-key exemption).

### NET-60: PeerSharing's `peerAddresses` list is `80` when empty and indefinite otherwise, and the decoder accepts both forms

- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — interoperability: the decoder must accept both the `80` empty form and the indefinite non-empty form, which is the opposite convention from TxSubmission2.
- **Applies to**: NtN v14+ peer sharing (protocol 10)
- **Behaviour**: PeerSharing uses the **same** list convention as ChainSync's
  `MsgFindIntersect` (NET-20) and the **opposite** of TxSubmission2 (NET-29):

  - the encoder writes `encodeListLen 0` (`80`) for an empty list and
    `encodeListLenIndef … encodeBreak` (`9f … ff`) for a non-empty one;
  - the decoder uses `decodeListLenOrIndef` and therefore accepts **either** form,
    including a definite-length non-empty list that the reference encoder would never
    produce.

  NET-29 mentions PeerSharing only as "the opposite convention" without stating the rule;
  this finding states it.
- **Naive-implementation trap**: writing a strict definite-only decoder for
  `MsgSharePeers` — it rejects every non-empty reply a real node sends. The mirror trap is
  writing a strict *indefinite-only* decoder by analogy with TxSubmission2, which then
  rejects the empty reply `82 01 80`.
- **Evidence**: `$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/PeerSharing/Codec.hs:81-93`
  ```haskell
      encodeListWith _   [] = CBOR.encodeListLen 0
      encodeListWith enc xs = CBOR.encodeListLenIndef
                           <> foldr (\x r -> enc x <> r) CBOR.encodeBreak xs
      decodeListWith dec = do
          mn <- CBOR.decodeListLenOrIndef
          case mn of
            Nothing -> CBOR.decodeSequenceLenIndef (flip (:)) [] reverse   dec
            Just n  -> CBOR.decodeSequenceLenN     (flip (:)) [] reverse n dec
  ```
  (the comment in the source notes it is "as in `Codec.Serialise.defaultEncodeList` but
  indexed by an external encoder" — the same definition ChainSync uses).
- **Consequence if wrong**: peer sharing yields nothing, silently degrading peer discovery
  in the same way as NET-37 — the connection stays up and the deficiency is invisible.
- **Test vector**: `MsgSharePeers []` = `82 01 80`;
  `MsgSharePeers [1.2.3.4:3001]` = `82 01 9f 83 00 1a 04 03 02 01 19 0b b9 ff` (the
  reference form). A definite-length non-empty encoding
  `82 01 81 83 00 1a 04 03 02 01 19 0b b9` is also accepted by the reference decoder, but
  must not be emitted.
- **Existing golden data**: `.../cddl/specs/peer-sharing-v14.cddl:9-18`.

### NET-61: `ProtocolErrorRequestedTooManyTxids` is computed on the **pre-ack** outstanding count

- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — interoperability: the peer computes the bound on the pre-ack outstanding count and throws, so Bean's request arithmetic must match it exactly.
- **Applies to**: all NtN
- **Behaviour**: NET-31 gives the formula; this finding pins the boundary, because the
  arithmetic mixes a pre-ack quantity with a post-ack intent and is easy to implement one
  off. The check is

  ```
  unackedNo - ackNo + reqNo > maxUnacked   →   ProtocolErrorRequestedTooManyTxids
  ```

  where `unackedNo` is `Seq.length unackedSeq` **before** the ack is applied
  (`unackedSeq` is only dropped on the following line). Equivalently: **the outstanding
  window after this message may be at most `maxUnacked` (default 10)**, counting the ids
  you are about to request. The check runs *after* `ProtocolErrorAckedTooManyTxids`
  (`ackNo > length unackedSeq`), so `ackNo` is already known to be in range.
  ⚠ *Constant (`maxUnacked = 10`) unconfirmed against `ouroboros-network` 1.2; read from
  the 1.1.0.0 tip.*
- **Naive-implementation trap**: applying the ack first and then checking
  `unackedNo' + reqNo > maxUnacked` gives the same answer — but checking against the
  *pre-ack* count without subtracting `ackNo`, or requesting up to `maxUnacked` fresh ids
  while ids are still outstanding, is off by exactly the outstanding count and throws on
  the first busy peer.
- **Evidence**: `$ON/ouroboros-network/lib/Ouroboros/Network/TxSubmission/Outbound.hs:100-112`
  ```haskell
          when (getNumTxIdsToAck ackNo > fromIntegral (Seq.length unackedSeq)) $
            throwIO ProtocolErrorAckedTooManyTxids

          let unackedNo = fromIntegral (Seq.length unackedSeq)
          when (  unackedNo
                - getNumTxIdsToAck ackNo
                + getNumTxIdsToReq reqNo
                > getNumTxIdsToAck maxUnacked) $
            throwIO (ProtocolErrorRequestedTooManyTxids reqNo unackedNo maxUnacked)

          -- Update our tracking state to remove the number of txids that the
          -- peer has acknowledged.
          let !unackedSeq' = Seq.drop (fromIntegral ackNo) unackedSeq
  ```
- **Consequence if wrong**: the peer throws and disconnects, and your transaction
  diffusion from that peer stops.
- **Test vector**: with 10 ids outstanding, `MsgRequestTxIds` non-blocking with `ack = 3`,
  `req = 3` gives `10 − 3 + 3 = 10 ≤ 10` → **accepted**:
  `84 00 f4 03 03`. The same with `req = 4` gives `10 − 3 + 4 = 11 > 10` →
  `ProtocolErrorRequestedTooManyTxids`: `84 00 f4 03 04`.
- **Existing golden data**: `$ON/ouroboros-network/tests/lib/Test/Ouroboros/Network/TxSubmission/TxLogic.hs`.

### NET-62: An empty blocking `MsgReplyTxIds` fails in the **codec**, so it is a `DecoderFailure`, not a `ProtocolError`

- **Severity**: COSMETIC
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MAY-HARDEN — which exception class Bean raises internally is its own taxonomy; the trap is a peer-scoring policy keyed only on the `ProtocolError*` family, which then ignores this violation entirely.
- **Applies to**: all NtN
- **Behaviour**: NET-34 records that an empty list is rejected in `StTxIds StBlocking`.
  The class of the resulting error matters for anyone writing tests or error handling:
  the rejection is a `fail` inside the CBOR decoder, so the driver raises
  **`DecoderFailure tok`** (`Driver/Limits.hs:138-140`). Every other TxSubmission2
  invariant in NET-31 and NET-32 raises a `ProtocolError*` exception from the
  inbound/outbound *logic*, one layer up.

  Both close the connection, and neither sends anything to the peer — but they are
  different exception types, appear under different tracer constructors, and are caught by
  different handlers.
- **Naive-implementation trap**: writing a conformance assertion of the form "expect
  `ProtocolErrorTxIdsNotRequested`" for the empty-blocking-reply case, or building a
  peer-scoring / demotion policy that keys on the `ProtocolError` family and therefore
  silently ignores this violation.
- **Evidence**: `$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/TxSubmission2/Codec.hs:421-422`
  ```haskell
          (SingBlocking, []) ->
            fail "codecTxSubmission: MsgReplyTxIds: empty list not permitted"
  ```
  error classification —
  `$ON/ouroboros-network/framework/lib/Ouroboros/Network/Driver/Limits.hs:138-140`
  ```haskell
        Just (Left (Just failure)) -> throwIO (DecoderFailure tok failure)
        Just (Left Nothing)        -> throwIO (ExceededSizeLimit tok)
        Nothing                    -> throwIO (ExceededTimeLimit tok)
  ```
  contrast the `ProtocolError*` throws in
  `$ON/ouroboros-network/lib/Ouroboros/Network/TxSubmission/{Outbound.hs:100-108,Inbound/V2.hs:376-392}`.
- **Consequence if wrong**: a test expects the wrong exception type and reports a false
  pass or a false failure; or a scoring policy under-counts a real protocol violation.
- **Test vector**: answer a blocking `MsgRequestTxIds` (`84 00 f5 00 06`) with
  `82 01 9f ff` → `DecoderFailure` and connection close. Answer a **non-blocking**
  request with the same bytes → accepted (an empty non-blocking reply is legal, NET-29).
- **Existing golden data**: `.../cddl/specs/tx-submission2.cddl:24, 28-33`.

---

## Appendix: tables

### (a) Version numbers

> Re-derived line by line in the review of 2026-09-03 and **agrees**. These are wire
> values, not tuning constants, and are independently corroborated by the
> `ouroboros-consensus` checkout that targets `^>= 1.2` — so the version gap described in
> *Source provenance* does **not** put this table at risk.

**NodeToNode** — wire value is the bare integer.

| Version | Wire int | Enables | file:line |
|---|---|---|---|
| `NodeToNodeV_14` | 14 | Plomin HF; mandatory on mainnet since 2025-01-29; VersionData = 4 fields | `$ON/cardano-diffusion/api/lib/Cardano/Network/NodeToNode/Version.hs:86-87, 100, 104` |
| `NodeToNodeV_15` | 15 | SRV record support; VersionData = 4 fields; **highest released** | `.../NodeToNode/Version.hs:88-89, 101, 105`; `OC/…/Cardano/Node.hs:460` |
| `NodeToNodeV_16` | 16 | Peras mini-protocols (16/17) when `PerasFlag` set; VersionData = 5 fields; experimental, only offered with `ExperimentalProtocolsEnabled` | `.../NodeToNode/Version.hs:90-93, 102, 106`; `cardano-node/src/Cardano/Node/Run.hs:560-565` |

All three map to `CardanoNodeToNodeVersion2` (= HFC enabled, `ByronNodeToNodeVersion2` +
`ShelleyNodeToNodeVersion1` per Shelley era):
`OC/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:284-297, 441-446`.

Historical (removed, listed in the source comment
`.../NodeToNode/Version.hs:44-83`): 7 (KeepAlive v2 codec), 8 (diffusion pipelining),
9 (Babbage), 10 (full duplex), 11 (PeerSharing + `query`), 12 (no change), 13
(PeerSharing fixes).

**NodeToClient** — wire value is `n | 0x8000`.

| Version | Wire int | Enables | file:line |
|---|---|---|---|
| `NodeToClientV_16` | 32784 | Conway; `ImmutableTip` acquire; `GetStakeDelegDeposits` | `$ON/cardano-diffusion/api/lib/Cardano/Network/NodeToClient/Version.hs:51-53, 88, 102` |
| `NodeToClientV_17` | 32785 | `GetProposals`, `GetRatifyState` | `.../NodeToClient/Version.hs:54-55, 89, 103` |
| `NodeToClientV_18` | 32786 | `GetFuturePParams` | `.../NodeToClient/Version.hs:56-57, 90, 104` |
| `NodeToClientV_19` | 32787 | `GetBigLedgerPeerSnapshot` | `.../NodeToClient/Version.hs:58-59, 91, 105` |
| `NodeToClientV_20` | 32788 | `QueryStakePoolDefaultVote`; LocalTxMonitor `MsgGetMeasures`/`MsgReplyGetMeasures`; `QueryVersion3` | `.../NodeToClient/Version.hs:60-62, 92, 106`; `$ON/cardano-diffusion/protocols/lib/Cardano/Network/Protocol/LocalTxMonitor/Codec.hs:44-48` |
| `NodeToClientV_21` | 32789 | new `PParams` / `CompactGenesis` codecs | `.../NodeToClient/Version.hs:63-64, 93, 107` |
| `NodeToClientV_22` | 32790 | SRV records in `GetBigLedgerPeerSnapshot` | `.../NodeToClient/Version.hs:65-67, 94, 108` |
| `NodeToClientV_23` | 32791 | `QueryDRepsDelegations`; LedgerPeerSnapshot carries block hash + NetworkMagic; **highest released** | `.../NodeToClient/Version.hs:71-73, 95, 109`; `OC/…/Cardano/Node.hs:460` |

Cardano block-version map: `OC/…/Cardano/Node.hs:448-458` (V16→`CardanoNodeToClientVersion12`
… V23→`CardanoNodeToClientVersion19`).
QueryVersion map: `OC/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Ledger/Query/Version.hs:24-31`
(16–19 → `QueryVersion2`, 20–23 → `QueryVersion3`).

**VersionData CBOR**

| Protocol | Versions | Term | file:line |
|---|---|---|---|
| NtN | 14, 15 | `[networkMagic:uint32, initiatorOnly:bool, peerSharing:0..1, query:bool]` | `.../NodeToNode/Version.hs:177-186`; CDDL `node-to-node-version-data-v14.cddl:5` |
| NtN | 16+ | same + `perasSupport:bool` | `.../NodeToNode/Version.hs:187-189`; CDDL `node-to-node-version-data-v16.cddl:5` |
| NtC | 16–23 | `[networkMagic:uint, query:bool]` | `.../NodeToClient/Version.hs:154-156`; CDDL `handshake-node-to-client.cddl:26` |

### (b) Mini-protocol IDs

> Re-derived in the review of 2026-09-03 and **agrees**. Protocol numbers are wire values,
> not tuning constants, and are not at risk from the version gap.

| Num | Protocol | Suite | file:line |
|---|---|---|---|
| 0 | Handshake | NtN + NtC | `$ON/ouroboros-network/framework/lib/Ouroboros/Network/Protocol/Handshake.hs:58-59` |
| 2 | ChainSync (headers) | NtN | `$ON/cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:476` |
| 3 | BlockFetch | NtN | `.../NodeToNode.hs:479` |
| 4 | TxSubmission2 | NtN | `.../NodeToNode.hs:482` |
| 5 | LocalChainSync (blocks) | NtC | `$ON/cardano-diffusion/lib/Cardano/Network/NodeToClient.hs:123` |
| 6 | LocalTxSubmission | NtC | `.../NodeToClient.hs:126` |
| 7 | LocalStateQuery | NtC | `.../NodeToClient.hs:129` |
| 8 | KeepAlive | NtN | `.../NodeToNode.hs:485` |
| 9 | LocalTxMonitor | NtC | `.../NodeToClient.hs:132` |
| 10 | PeerSharing | NtN (only if negotiated enabled) | `.../NodeToNode.hs:488` |
| 16 | PerasCertDiffusion (ObjectDiffusion) | NtN v16 + PerasSupported | `.../NodeToNode.hs:491` |
| 17 | PerasVoteDiffusion (ObjectDiffusion) | NtN v16 + PerasSupported | `.../NodeToNode.hs:494` |

(1, 11–15 unassigned. The wireshark dissector sanity-checks the range 1..15 —
`$ON/network-mux/wireshark-plugin/mux.lua:18-20` — which means it **skips handshake SDUs
(number 0) and drops the Peras protocols 16/17**. Do not use `mux.lua` as an oracle for
either; see NET-01.)

### (c) Per-state timeouts and byte limits

> ⚠ **Every numeric value in this section is unconfirmed against the versions
> `cardano-node` builds** (`ouroboros-network` 1.2, `cardano-diffusion` 1.1.1,
> `network-mux` 0.11). All were read from the 1.1.0.0 / 1.0.0.0 / 0.10.1.0 development
> tip; no 1.2 tarball is on disk. No unreleased changelog fragment mentions a change to
> any of them, so they are almost certainly current — but re-check against the 1.2 tarball
> before freezing them into a conformance suite. The *structure* of the tables (which
> states exist, which side enforces which limit, which are `waitForever`) is corroborated
> by the consensus checkout and is not at risk.

Named constants: `smallByteLimit = 0xffff (65535)`, `largeByteLimit = 2_500_000`,
`shortWait = Just 10`, `longWait = Just 60`, `waitForever = Nothing` —
`$ON/ouroboros-network/api/lib/Ouroboros/Network/Protocol/Limits.hs:128-141`.

| Protocol | State | Byte limit | Time limit | file:line |
|---|---|---|---|---|
| Handshake | `StPropose` | 5760 (NtN **and** NtC) | **10 s (NtN); none (NtC)** | `.../Handshake/Codec.hs:61, 83`; wiring `$ON/cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:516`, `.../Diffusion.hs:90` vs `.../NodeToClient.hs:244, 293`, `.../Diffusion.hs:100` |
| Handshake | `StConfirm` | 5760 (NtN **and** NtC) | **10 s (NtN); none (NtC)** | `.../Handshake/Codec.hs:63, 84`; wiring as above |
| ChainSync | `StIdle` | 65535 | 3373 s (configurable; `0` = none) — **enforced by the server against an idle client** (NET-56) | `.../ChainSync/Codec.hs:44`; `.../ChainSync/Codec/TimeLimits.hs:59-62`; `$ON/cardano-diffusion/lib/Cardano/Network/Diffusion/Configuration.hs:76-77`; `$CN/cardano-node/src/Cardano/Node/Run.hs:513-517` |
| ChainSync | `StNext StCanAwait` | 65535 | 10 s | `.../ChainSync/Codec.hs:45`; `.../TimeLimits.hs:64` |
| ChainSync | `StNext StMustReply` | 65535 | **uniform random [601, 911] s**; none if peer `IsTrustable` — client side gets the peer's flag, server side always passes `IsNotTrustable` | `.../ChainSync/Codec.hs:46, 53-60`; `.../TimeLimits.hs:65-86`; `OC/…/Network/NodeToNode.hs:845` (client), `:885` (server) |
| ChainSync | `StIntersect` | 65535 | 10 s | `.../ChainSync/Codec.hs:47`; `.../TimeLimits.hs:63` |
| BlockFetch | `BFIdle` | 65535 | none | `.../BlockFetch/Codec.hs:39, 62` |
| BlockFetch | `BFBusy` | 65535 | 60 s | `.../BlockFetch/Codec.hs:40, 63` |
| BlockFetch | `BFStreaming` | 2 500 000 | 60 s | `.../BlockFetch/Codec.hs:41, 64` |
| TxSubmission2 | `StInit` | 65535 | none | `.../TxSubmission2/Codec.hs:51, 80` |
| TxSubmission2 | `StIdle` | 65535 | none | `.../TxSubmission2/Codec.hs:55, 84` |
| TxSubmission2 | `StTxIds StBlocking` | 2 500 000 | none | `.../TxSubmission2/Codec.hs:52, 81` |
| TxSubmission2 | `StTxIds StNonBlocking` | 2 500 000 | 10 s | `.../TxSubmission2/Codec.hs:53, 82` |
| TxSubmission2 | `StTxs` | 2 500 000 | 10 s | `.../TxSubmission2/Codec.hs:54, 83` |
| KeepAlive | `StClient` | 65535 | 97 s — **live as soon as any on-demand protocol receives data** (NET-49) | `.../KeepAlive/Codec.hs:84, 105`; `$ON/cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:308-313` |
| KeepAlive | `StServer` | 65535 | 60 s (in-source TODO #2505 says it should be 10) | `.../KeepAlive/Codec.hs:85, 106` |
| PeerSharing | `StIdle` | 5760 | none | `.../PeerSharing/Codec.hs:137, 158` |
| PeerSharing | `StBusy` | 5760 | 60 s | `.../PeerSharing/Codec.hs:138, 159` |
| LocalStateQuery / LocalTxSubmission / LocalTxMonitor / LocalChainSync | all | none applied | none applied | NtC uses `maximumMiniProtocolLimits` only (below); the NtC apps use plain `runPeer` (`OC/…/Network/NodeToClient.hs:448, 461, 474, 487`) and no `byteLimitsLocal*` / `timeLimitsLocal*` exist under `$ON/ouroboros-network/protocols/lib` |

**Mux ingress queue caps** (per mini-protocol, per direction; overflow =
`IngressQueueOverRun` = connection death). ``addSafetyMargin x = x + x `div` 10``
(`$ON/cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:328`) — *integer* division; all
the values below are exact, re-derived arithmetic. ⚠ *All unconfirmed against
`cardano-diffusion` 1.1.1.*

| Protocol | Formula | Default value | file:line |
|---|---|---|---|
| ChainSync | `margin(chainSyncPipeliningHighMark * 1400)`, high mark 300 | 462 000 | `.../NodeToNode.hs:344-345, 211` |
| BlockFetch | `margin(max(10*2 097 154, blockFetchPipeliningMax*90 112))`, max 100 | 23 068 694 | `.../NodeToNode.hs:366-367, 212` |
| TxSubmission2 | `margin(maxUnacknowledgedTxIds * (44 + max_TX_SIZE))`, 10 and 65 540 | 721 424 | `.../NodeToNode.hs:434-435`; `$ON/ouroboros-network/lib/Ouroboros/Network/TxSubmission/Inbound/V2/Policy.hs:27, 94` |
| KeepAlive | `margin(1280)` | 1408 | `.../NodeToNode.hs:441` |
| PeerSharing | `4 * 1440` (no margin) | 5760 | `.../NodeToNode.hs:452` |
| PerasCertDiffusion | `margin(10 * 20 000)` | 220 000 | `.../NodeToNode.hs:462-463, 216` |
| PerasVoteDiffusion | `margin(50 * 1 000)` | 55 000 | `.../NodeToNode.hs:471-472, 219` |
| all NtC protocols | `0xffffffff` (`0x7fffffff` on wasm32) | 4 294 967 295 | `$ON/cardano-diffusion/lib/Cardano/Network/NodeToClient.hs:192-200` |

**Bearer / connection-level** ⚠ *All values unconfirmed against `network-mux` 0.11 /
`ouroboros-network` 1.2; read from the 0.10.1.0 / 1.1.0.0 tip.*

| Constant | Value | file:line |
|---|---|---|
| SDU header length | 8 bytes | `$ON/network-mux/src/Network/Mux/Types.hs:259-260` |
| Max SDU payload (TCP + unix socket) | 12 288 | `$ON/network-mux/src/Network/Mux/Bearer.hs:86` |
| Max SDU payload (Windows named pipe) | 24 576 | `$ON/network-mux/src/Network/Mux/Bearer.hs:120-121` |
| SDU read/write timeout | 30 s | `$ON/ouroboros-network/framework/lib/Ouroboros/Network/ConnectionHandler.hs:94-95`; also applied on the write path, `$ON/network-mux/src/Network/Mux/Bearer/Socket.hs:189` |
| SDU timeout during handshake | 10 s (**the only time bound on an NtC handshake** — NET-53) | `.../ConnectionHandler.hs:101-102` |
| Egress batch cap | 100 SDUs / 131 072 bytes | `$ON/network-mux/src/Network/Mux/Egress.hs:164-165`; `$ON/network-mux/src/Network/Mux/Bearer.hs:87` |
| TIME-WAIT | 60 s (NtC: 0) — **operator-configurable**; keyed on the remote `SockAddr` *including port* (NET-47) | `$ON/ouroboros-network/framework/lib/Ouroboros/Network/ConnectionManager/Core.hs:272-273, 991`; `$ON/ouroboros-network/lib/Ouroboros/Network/Diffusion/Configuration.hs:107-108`; `$CN/cardano-node/src/Cardano/Node/Configuration/POM.hs:368-369, 751-753` |
| Protocol idle timeout | 5 s (NtC: 2 s) — **operator-configurable** | `.../ConnectionManager/Core.hs:278-279`; `.../Diffusion/Configuration.hs:102-103`; `$CN/…/POM.hs:368-369, 751-753`. Note `$ON/ouroboros-network/lib/Ouroboros/Network/Diffusion.hs:507-508` are the `dcTimeWaitTimeout` / `dcProtocolIdleTimeout` *configuration fields*, not the defaults. |
| Handshake query shutdown delay | 20 s | `$ON/ouroboros-network/framework/lib/Ouroboros/Network/Protocol/Handshake.hs:282-283` |
| Accepted connections | soft 384, hard 512, delay 5 s | `$ON/ouroboros-network/lib/Ouroboros/Network/Diffusion/Configuration.hs:79-81` |
