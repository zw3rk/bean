# Review of catalogue 13 — Node-to-node / node-to-client mini-protocols

Reviewed: `conformance/catalogue/13-network-mini-protocols.md` (NET-01 … NET-48 + appendix).
Method: every cited `file:line` was opened and the snippet compared; every integer was
re-read from source; the appendix tables were re-derived; on-wire vectors were checked
against the encoders and, where they exist, against consensus golden files.

Abbreviations (same as the catalogue):

```
ON = /nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76
OC = /Users/angerman/Projects/iohk/ouroboros-consensus
CN = /Users/angerman/Projects/iohk/cardano-node
```

## Verdict summary

| Verdict | Count | IDs |
|---|---|---|
| CONFIRMED | 42 | NET-01, 02, 03, 04, 05, 06, 07, 08, 09, 10, 11, 12, 13, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 31, 32, 33, 34, 35, 36, 38, 39, 42, 43, 44, 46, 47, 48 |
| CORRECTED | 6 | NET-14 (NtC has no handshake time limit), NET-30 (size check is fuzzy ±32; txid/size vector wrong), NET-37 (resolved: IPv4 claim holds, IPv6 claim is wrong), NET-40 (mismatch wrapper shape), NET-41 (reject-reason shape), NET-45 (LocalStateQuery *does* check list length) |
| REFUTED | 0 whole findings | sub-claims refuted inside NET-30, NET-37, NET-40, NET-41, NET-45 — see *Refutations* |
| UNVERIFIABLE | 0 whole findings | tuning constants vs the `1.2` release (see *Source provenance*); `sop-extras` source not on disk (era index confirmed by other means) |
| DUPLICATE | 0 removed, 2 overlap groups | NET-19/NET-46, NET-27/NET-31 |

Three most important corrections, in order:

1. **NET-40 / NET-41** — the HFC "either-mismatch" wrapper is discriminated by CBOR **list
   length**, not by a tag. Success is `[result]` (`81 …`), mismatch is `[eraA, eraB]`
   (`82 …`). The catalogue's `[1, result]` / `[2, [1, [6, …]]]` notation is wrong (its
   hex bytes are right). A decoder that looks for a leading `1`/`2` integer will fail on
   every query result and every tx rejection.
2. **NET-30** — the announced tx size is compared **fuzzily (±32 bytes)** against the
   receiver's own `txWireSize` of the decoded tx, not "exactly against the wire bytes";
   the HFC `txWireSize` includes the `[eraIdx, …]` envelope (+2); and the txid on
   TxSubmission2 is `[eraIdx, hash]` (`82 06 58 20 …` for Conway), which the catalogue's
   vector omits.
3. **NET-14** — the 10 s handshake time limit applies to **NtN only**. NtC uses
   `noTimeLimitsHandshake` on both client and server. Only the 5760-byte limit and the
   bearer-level 10 s SDU timeout apply to NtC.

## Source provenance

| Area | Tree / revision read | Notes |
|---|---|---|
| mux framing, bearers, ingress/egress | `$ON/network-mux` = **network-mux 0.10.1.0** (`network-mux.cabal`) | |
| handshake, driver limits, connection manager | `$ON/ouroboros-network/{framework,api}` = **ouroboros-network 1.1.0.0** | `CHANGELOG.md` top entry `1.1.0.0 -- 2026-03-12`; `changelog.d/` has 24 unreleased fragments up to `20260626_194958_…flaky_sockets.md` |
| mini-protocol codecs, tx-submission logic, peer sharing | `$ON/ouroboros-network/{protocols,lib}` = 1.1.0.0 dev tip | |
| Cardano version tables, protocol numbers, ingress caps, chain-sync time limits | `$ON/cardano-diffusion` = **cardano-diffusion 1.0.0.0** dev tip | |
| HFC envelopes, query/tx-err encoding, size formulas, golden bytes | `$OC` = **ouroboros-consensus 4.0.0.0** (`ouroboros-consensus.cabal:3`), git `0ce94ef21` 2026-09-01 | pins `ouroboros-network ^>=1.2` (`.cabal:389,1137`), `network-mux ^>=0.11` (`.cabal:1135`) |
| node gating / config | `$CN` master `a38eac60b` | pins `ouroboros-network ^>= 1.2`, `cardano-diffusion ^>= 1.1.1`, `network-mux >= 0.8`, `ouroboros-consensus ^>= 4.1` (`cardano-node/cardano-node.cabal:174-182`) |

**Version gap (important).** The nix-store tree is *older* than what both cardano-node and
the consensus checkout build against: 1.1.0.0 / 1.0.0.0 / 0.10.1.0 versus 1.2 / 1.1.1 /
0.11. Both checkouts' `dist-newstyle/cache/plan.json` files are stale (Feb 2026,
`ouroboros-network 0.22.x`) and were **not** used. No 1.2 tarball or CHaP checkout is on
disk (`ls -d /nix/store/*CHaP*` is empty), so I could not diff against the released 1.2.

What I *can* say about the gap:

- I read every `changelog.d` fragment in `ouroboros-network`, `network-mux` and
  `cardano-diffusion` (these become the 1.2 / 0.11 / 1.1 release notes if the release was
  cut at or after this tip). **None** of them mentions a change to a timeout, byte limit,
  ingress-queue size, protocol number, message tag, version number or CBOR layout. The
  only protocol-adjacent items are the Peras additions (`NodeToNodeV_16`, mini-protocols
  16/17, `perasSupport` field) and "Remove central decision from tx-submission v2"
  (`20260519_133402_karl.fb.knutsson_tx_undecision_main.md`), which changes the V2
  scheduling internals, not the protocol invariants in NET-31/32.
- All wire-format claims (tags, version ints, envelopes, era indices) are additionally
  corroborated by the consensus checkout, which targets `^>=1.2`: its `cddl/node-to-node/`
  specs and `golden/cardano/CardanoNodeToNodeVersion2/*` bytes (see *Missing golden data*),
  and its imports of `Cardano.Network.Protocol.ChainSync.Codec.TimeLimits`,
  `Cardano.Network.PeerSelection (PeerTrustable)` etc. match the nix tree's module layout.

**Constants I could not confirm against the version cardano-node builds against** (all
read from the 1.1.0.0 / 1.0.0.0 / 0.10.1.0 tip; treat as "almost certainly unchanged, but
re-check against the 1.2 tarball before freezing"): `sduTimeout 30`,
`sduHandshakeTimeout 10`, `SDUSize 12_288` / `24_576`, `batch 131_072`,
`maxSDUsPerBatch 100`, `maxTransmissionUnit 5760`, `smallByteLimit 0xffff`,
`largeByteLimit 2_500_000`, `shortWait 10`, `longWait 60`, `minChainSyncTimeout 601`,
`maxChainSyncTimeout 911`, `defaultChainSyncIdleTimeout 3373`, keep-alive `97`/`60`,
`KeepAliveInterval 10` (OC), `ps_POLICY_PEER_SHARE_STICKY_TIME 823`,
`ps_POLICY_PEER_SHARE_MAX_PEERS 10`, `defaultTimeWaitTimeout 60`,
`defaultProtocolIdleTimeout 5`, `local_PROTOCOL_IDLE_TIMEOUT 2`, `local_TIME_WAIT_TIMEOUT 0`,
`handshake_QUERY_SHUTDOWN_DELAY 20`, accepted-connections `384/512/5`,
`chainSyncPipeliningHighMark 300`, `blockFetchPipeliningMax 100`,
`maxUnacknowledgedTxIds 10`, `maxNumTxIdsToRequest 6`, `max_TX_SIZE 65_540`,
`const_MAX_TX_SIZE_DISCREPANCY 32`, all `maximumIngressQueue` values.

**`sop-extras`** (`Data/SOP/Index.hs`) is not on disk in source form (only built
`sop-extras-lib-*-0.4.1.{0,1}` outputs). The 0-based `Word8` era index is instead
confirmed by: `$OC/ouroboros-consensus-cardano/cddl/base.cddl:11-19` (`ns8` = `[0, byron]`
… `[7, dijkstra]`), `Serialise (EraIndex xs)` = `encode . nsToIndex`
(`$OC/…/HardFork/Combinator/Abstract/SingleEraBlock.hs:173-174`), the `nsToIndex tx' <= 23`
one-byte-uint optimisation (`$OC/…/HardFork/Combinator/Mempool.hs:319`), and the golden
bytes below.

## Table verification

### (a) Version numbers — re-derived, **agrees**

NtN: `encodeTerm NodeToNodeV_14/15/16 = TInt 14/15/16`
(`$ON/cardano-diffusion/api/lib/Cardano/Network/NodeToNode/Version.hs:100-106`), comments
at `:86-93` say exactly "Plomin HF, mandatory on mainnet as of 2025.01.29" / "SRV support" /
"Experimental … Peras". All three → `CardanoNodeToNodeVersion2`
(`$OC/…/Cardano/Node.hs:441-446`); `latestReleasedNodeVersion = (Just NodeToNodeV_15, Just
NodeToClientV_23)` (`:460`). cardano-node applies `limitToLatestReleasedVersion` to *both*
maps (`$CN/cardano-node/src/Cardano/Node/Run.hs:337-341`, definition `:555-563`).
Historical list 7–13 at `Version.hs:44-83` agrees.

NtC: `enc n = TInt (n `setBit` 15)`, `dec` requires bit 15
(`$ON/cardano-diffusion/api/lib/Cardano/Network/NodeToClient/Version.hs:97-98, 113-116,
124-125`); 16..23 at `:88-95` / `:102-109`; feature comments at `:51-73` agree row by row.
Block-version map V16→`CardanoNodeToClientVersion12` … V23→`19` (`$OC/…/Cardano/Node.hs:448-458`).
QueryVersion map 16–19→`QueryVersion2`, 20–23→`QueryVersion3`
(`$OC/…/Ledger/Query/Version.hs:23-31`). VersionData rows agree (`NodeToNode/Version.hs:177-189`,
`NodeToClient/Version.hs:155-156`, CDDL `node-to-node-version-data-v14.cddl:5`, `…-v16.cddl:5`,
`handshake-node-to-client.cddl:26`).

### (b) Mini-protocol IDs — re-derived, **agrees**

`handshakeProtocolNum = MiniProtocolNum 0` (`$ON/ouroboros-network/framework/lib/Ouroboros/Network/Protocol/Handshake.hs:58-59`);
2/3/4/8/10/16/17 at `$ON/cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:476, 479, 482,
485, 488, 491, 494`; 5/6/7/9 at `$ON/cardano-diffusion/lib/Cardano/Network/NodeToClient.hs:123,
126, 129, 132`. PeerSharing conditional on `PeerSharingEnabled` (`NodeToNode.hs:314-324`),
Peras on `PerasSupported` (`:281-283`). Wireshark range 1..15 at `mux.lua:18-19`.

### (c) Per-state timeouts and byte limits — re-derived, **one disagreement**

Named constants `$ON/ouroboros-network/api/lib/Ouroboros/Network/Protocol/Limits.hs:128-141`
agree. Rows:

| Protocol / state | Catalogue | Source | Verdict |
|---|---|---|---|
| Handshake `StPropose`/`StConfirm` bytes | 5760 | `Handshake/Codec.hs:51-52, 61-64` | agrees |
| Handshake `StPropose`/`StConfirm` time | 10 s | `Handshake/Codec.hs:83-84` = `shortWait`; **but** wired only for NtN (`$ON/cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:516`, `$ON/cardano-diffusion/lib/Cardano/Network/Diffusion.hs:90`); NtC uses `noTimeLimitsHandshake` (`NodeToClient.hs:244, 293`; `Diffusion.hs:100`) | **DISAGREES** — row must read "10 s (NtN); none (NtC)" |
| ChainSync all states bytes | 65535 | `ChainSync/Codec.hs:44-47` | agrees |
| ChainSync `StIdle` time | 3373 s default, `0` = none | `TimeLimits.hs:59-62`; `$ON/cardano-diffusion/lib/Cardano/Network/Diffusion/Configuration.hs:76-77`; `$CN/…/Run.hs:513-517`; wired at `$OC/…/Consensus/Node.hs:696` | agrees |
| ChainSync `StNext CanAwait` / `StIntersect` | 10 s | `TimeLimits.hs:63-64` | agrees |
| ChainSync `StNext MustReply` | U[601, 911]; none if `IsTrustable` | `TimeLimits.hs:65-86`; `ChainSync/Codec.hs:53-60`; client side gets the peer's flag (`$OC/…/Network/NodeToNode.hs:845`), server side always `IsNotTrustable` (`:885`) | agrees |
| BlockFetch bytes 65535/65535/2 500 000, time none/60/60 | | `BlockFetch/Codec.hs:39-42, 62-65` | agrees |
| TxSubmission2 bytes 65535/2.5M/2.5M/2.5M/65535 (Init/Blocking/NonBlocking/Txs/Idle) | | `TxSubmission2/Codec.hs:51-55` | agrees |
| TxSubmission2 time none/none/10/10/none | | `TxSubmission2/Codec.hs:80-84` | agrees |
| KeepAlive bytes 65535/65535, time 97/60 (+TODO) | | `KeepAlive/Codec.hs:84-85, 105-106` | agrees |
| PeerSharing bytes 5760/5760, time none/60 | | `PeerSharing/Codec.hs:127-128, 137-138, 159-160` | agrees |
| NtC protocols: no limits applied | | `$OC/…/Network/NodeToClient.hs:448, 461, 474, 487` use plain `runPeer`; no `byteLimitsLocal*`/`timeLimitsLocal*` exist under `$ON/ouroboros-network/protocols/lib` | agrees |

Mux ingress caps — all arithmetic re-done: ChainSync `300·1400 = 420 000 → 462 000`;
BlockFetch `max(20 971 540, 9 011 200) = 20 971 540 → 23 068 694`; TxSubmission2
`10·(44+65 540) = 655 840 → 721 424` (`max_TX_SIZE = 65_540` `Policy.hs:26-27`,
`maxUnacknowledgedTxIds = 10` `:94`); KeepAlive `1280 → 1408`; PeerSharing `5760` (no
margin, `NodeToNode.hs:452`); Peras cert `10·20 000 → 220 000`, vote `50·1 000 → 55 000`
(`:216, 219, 462-463, 471-472`); NtC `0xffffffff` / `0x7fffffff` on wasm32
(`NodeToClient.hs:194-199`). **All agree.** Note `addSafetyMargin x = x + x `div` 10`
(`:328`) is integer division; all listed values are exact.

Bearer/connection table — `msHeaderLength = 8` (`Types.hs:259-260`), `SDUSize 12_288`
(`Bearer.hs:86`), `24_576` (`:121`), `sduTimeout 30` / `sduHandshakeTimeout 10`
(`ConnectionHandler.hs:94-95, 101-102`; also applied on the *write* path
`Bearer/Socket.hs:189`), `maxSDUsPerBatch = 100` (`Egress.hs:165`), `batch = 131_072`
(`Bearer.hs:87`), TIME-WAIT/idle (`Core.hs:272-273, 278-279`; `Configuration.hs:102-108`),
query shutdown delay (`Handshake.hs:282-283`, used at `ConnectionHandler.hs:457`),
accepted connections 512/384/5 (`$ON/ouroboros-network/lib/Ouroboros/Network/Diffusion/Configuration.hs:76-81`).
**All agree.** Note `Diffusion.hs:507-508` (cited for the NtN use) are the
`dcTimeWaitTimeout`/`dcProtocolIdleTimeout` *configuration* fields; cardano-node fills them
from `TimeWaitTimeout`/`ProtocolIdleTimeout` in the node config with the same defaults
(`$CN/cardano-node/src/Cardano/Node/Configuration/POM.hs:368-369, 751-753`) — operators can
change them.

## Corrections

### NET-14 — handshake time limit is NtN-only

- **Catalogue claim**: "time limit 10 s per state … Applies to: NtN + NtC".
- **Actual**: `timeLimitsHandshake` is wired only for NtN
  (`$ON/cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:516`;
  `$ON/cardano-diffusion/lib/Cardano/Network/Diffusion.hs:82-91`). NtC uses
  `noTimeLimitsHandshake` on the client (`$ON/cardano-diffusion/lib/Cardano/Network/NodeToClient.hs:244, 293`)
  and on the server (`Diffusion.hs:92-101`). The 5760-byte limit is applied unconditionally
  inside `runHandshakeClient`/`runHandshakeServer`
  (`$ON/ouroboros-network/framework/lib/Ouroboros/Network/Protocol/Handshake.hs:173, 220, 273`).
  The bearer-level `sduHandshakeTimeout = 10` (`ConnectionHandler.hs:101-102`) still applies
  to NtC once a header byte has arrived (NET-04).
- **Replacement text**: "`byteLimitsHandshake` = 5760 for both `StPropose` and `StConfirm`
  on NtN and NtC. `timeLimitsHandshake` (`shortWait` = 10 s per state) is applied on NtN
  only; NtC uses `noTimeLimitsHandshake`, so a slow NtC client is bounded only by the 10 s
  SDU timeout after its first header byte."

### NET-30 — size check is fuzzy, size formula and txid vector are wrong

- **Catalogue claim**: "the size must be exact … throws `ProtocolErrorTxSizeError` on
  mismatch"; formula `wrapCBORinCBOROverhead (tx ^. wireSizeTxF)`; vector
  `82 58 20 <32 bytes> 18 c8`.
- **Actual**:
  1. The comparison is `checkTxSize received advertised` = `|received − advertised| <=
     const_MAX_TX_SIZE_DISCREPANCY` with `const_MAX_TX_SIZE_DISCREPANCY = 32`
     (`$ON/ouroboros-network/lib/Ouroboros/Network/TxSubmission/Inbound/V2.hs:421-429`;
     `…/Inbound/V2/Types.hs:100-103`).
  2. `received` is **not** the wire byte count; it is `txSize tx` applied to the *decoded*
     tx (`V2.hs:410-419`), and consensus passes `txWireSize`
     (`$OC/ouroboros-consensus-diffusion/src/…/Network/NodeToNode.hs:360`). The outbound
     side announces the same `txWireSize` (`$OC/…/NodeKernel.hs:921-927`).
  3. For `HardForkBlock`, `txWireSize = eraTxWireSize + 2` (3 if era index > 23)
     (`$OC/ouroboros-consensus/src/…/HardFork/Combinator/Mempool.hs:312-324`); the per-era
     value is `wrapCBORinCBOROverhead (tx ^. wireSizeTxF)` = `2 + {1,2,3,5} + size`
     (`$OC/…/Shelley/Ledger/Mempool.hs:507-525`). The catalogue omits the HFC +2.
  4. The txid on TxSubmission2 is the HFC `GenTxId` = `[eraIdx, hash]`
     (`$OC/…/HardFork/Combinator/Serialisation/SerialiseNodeToNode.hs:161-166`;
     `$OC/ouroboros-consensus-cardano/cddl/node-to-node/txsubmission2/txId.cddl:2-10`;
     golden `$OC/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/GenTxId_Conway`
     starts `82 06 58 20`).
- **Replacement text**: "Each `MsgReplyTxIds` element is `[txId, uint32]` where, for
  Cardano, `txId = [eraIdx, bstr32]`. The announced size is consensus' `txWireSize`: the
  exact length of the tx as it will appear inside `MsgReplyTxs`, *including* the HFC
  `[eraIdx, …]` envelope and the tag-24 wrapper (`2 + 2 + lenHdr + n`). The receiver
  recomputes `txWireSize` on the decoded tx and throws `ProtocolErrorTxSizeError` only if
  the two differ by **more than 32 bytes**."
- **Replacement vector**: Conway tx whose ledger encoding is 200 bytes → wire element in
  `MsgReplyTxs` is `82 06 d8 18 58 c8 <200 bytes>` (206 bytes) → `MsgReplyTxIds` element
  `82 82 06 58 20 <32-byte hash> 18 ce`. Announcing `18 ee` (238, +32) is still accepted;
  `18 ef` (+33) → `ProtocolErrorTxSizeError`. Golden shape: `GenTx_Conway` =
  `82 06 d8 18 4e …` (19 bytes) with `txWireSize` = 2 + 2 + 1 + 14 = 19.

### NET-37 — resolved; IPv4 claim holds, IPv6 claim does not

- **Catalogue claim**: UNVERIFIED byte order; "The IPv6 case has the same issue per 32-bit
  word".
- **Actual**: the `network` package (3.2.8.0 haddock in the nix store,
  `/nix/store/4r34kygm8198qvqqw12d0qmg6fm55z4p-network-3.2.8.0-doc/…/Network-Socket.html`,
  entry `HostAddress`) states: *"The raw network byte order number is read using host byte
  order. Therefore on little-endian architectures the byte order is swapped. For example
  127.0.0.1 is represented as 0x0100007f on little-endian hosts and as 0x7f000001 on
  big-endian hosts."* The codec writes that word verbatim with `CBOR.encodeWord32`
  (`$ON/ouroboros-network/api/lib/Ouroboros/Network/PeerSelection/PeerSharing/Codec.hs:31-34`)
  and reads it back verbatim (`:54-57`). `grep -rn 'hostAddressToTuple\|tupleToHostAddress\|htonl\|ntohl\|byteSwap32'`
  over `$ON/ouroboros-network/{lib,api/lib,framework/lib}`, `$ON/cardano-diffusion/{lib,api,ping}`
  and `$CN/cardano-node/src` returns nothing. So every little-endian node (all supported
  platforms) puts the dotted quad **reversed** on the wire: `1.2.3.4` → `1a 04 03 02 01`.
  For IPv6 the same haddock says `HostAddress6 = (Word32, Word32, Word32, Word32)` is
  *"Independent of endianness. For example ::1 is stored as (0, 0, 0, 1)"*, so the four
  IPv6 words are plain big-endian 32-bit groups — the catalogue's IPv6 sentence is wrong.
- **What would settle it beyond doubt**: one pcap of a `MsgSharePeers` from any mainnet
  relay (they are all x86-64/aarch64). Nothing in the tree normalises, so the only
  residual risk is a big-endian peer, which is not a supported platform.
- **Replacement text**: "IPv4 `word32` is the raw `HostAddress` in host byte order; on
  every little-endian node the wire value is the dotted quad reversed
  (`a.b.c.d` → `(d<<24)|(c<<16)|(b<<8)|a`). IPv6 words are endianness-independent
  big-endian groups (`::1` → `[1, 0, 0, 0, 1, port]`)."
- **Replacement vector** (also fixes NET-36's vector): `MsgSharePeers [1.2.3.4:3001]` =
  `82 01 9f 83 00 1a 04 03 02 01 19 0b b9 ff`. `MsgSharePeers [[::1]:3001]` =
  `82 01 9f 86 01 00 00 00 01 19 0b b9 ff`.

### NET-40 — `QueryIfCurrent` result wrapper is length-discriminated

- **Catalogue claim**: "`[1, result]` on success and `[2, <NS era name>, <NS era name>]`
  on an era mismatch".
- **Actual**: `encodeEitherMismatch` emits `encodeListLen 1 <> enc a` on success and
  `encodeListLen 2 <> encodeNS … era1 <> encodeNS … era2` on mismatch
  (`$OC/ouroboros-consensus/src/…/HardFork/Combinator/Serialisation/Common.hs:536-556`); the
  decoder switches on `decodeListLen` = 1 or 2 (`:570-580`). There is no integer tag.
  Era names are `encodeNS` of `singleEraName` = `[eraIdx, tstr]`.
- **Replacement text**: "the result of a `QueryIfCurrent` is `[result]` (CBOR `81 …`)
  on success and `[[i, "EraI"], [j, "EraJ"]]` (CBOR `82 82 <i> <tstr> 82 <j> <tstr>`) on an
  era mismatch; dispatch on the array length."
- **Additional bytes** for the other two HFC query forms (both verified):
  `QueryAnytime GetEraStart` for era 6 = `[1, [0], 6]` = `83 01 81 00 06`
  (`$OC/…/HardFork/Combinator/Ledger/Query.hs:538-543`; `SingleEraBlock.hs:173-174`);
  `QueryHardFork GetInterpreter` = `[2, [0]]` = `82 02 81 00`, `GetCurrentEra` =
  `82 02 81 01` (`SerialiseNodeToClient.hs:398-408`). The catalogue's two vectors
  `82 03 81 01` and `82 03 82 00 82 02 81 01` are correct.

### NET-41 — reject reason shape

- **Catalogue claim**: reason is "`[1, [eraIndex, <era ApplyTxErr>]]` for a same-era error
  and `[2, <era name NS>, <era name NS>]` for an era mismatch"; vector text
  "`(`[2, [1, [6, <conway err>]]]`)`".
- **Actual**: same `encodeEitherMismatch` (`Common.hs:542-552`) via `dispatchEncoderErr`
  (`SerialiseNodeToClient.hs:293-305, 383-388`): same-era = `[[eraIdx, err]]`, mismatch =
  `[[i, "EraI"], [j, "EraJ"]]`. The catalogue's hex `82 02 81 82 06 …` is right; its bracket
  notation is wrong.
- **Replacement text**: "`MsgRejectTx` for Cardano is `[2, [[eraIdx, <era ApplyTxErr>]]]`
  (`82 02 81 82 06 …` for Conway) or, on era mismatch, `[2, [[i, tstr], [j, tstr]]]`
  (`82 02 82 82 …`)." CDDL `local-tx-submission.cddl:20` (`rejectReason = int`) is
  confirmed wrong for Cardano.

### NET-45 — which decoders ignore the outer list length

- **Catalogue claim** (title): "PeerSharing and LocalStateQuery decoders ignore the outer
  list length". The body then lists `LocalStateQuery` among the strict ones — the finding
  contradicts itself.
- **Actual**: LocalStateQuery matches on `(stok, f, len, key)`
  (`$ON/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/LocalStateQuery/Codec.hs:146-149`)
  — it is strict. The decoders that *do* discard a length are: the PeerSharing message
  decoder (`…/PeerSharing/Codec.hs:62-65`), `decodeRemoteAddress`
  (`$ON/ouroboros-network/api/lib/Ouroboros/Network/PeerSelection/PeerSharing/Codec.hs:51`),
  the handshake `decodeRefuseReason` outer list (`…/Handshake/Codec.hs:261`), and the
  LocalTxMonitor `MsgReplyGetSizes` *inner* 3-list (`…/LocalTxMonitor/Codec.hs:156`).
- **Replacement title**: "PeerSharing (message and address), handshake `refuseReason`, and
  LocalTxMonitor's `MsgReplyGetSizes` inner list ignore a list length; every other decoder
  matches on `(state, key, len)`."

### Precision notes on otherwise-CONFIRMED findings

- **NET-01**: the in-source header comment `$ON/network-mux/src/Network/Mux/Codec.hs:29-32`
  says "1 - initiator direction / 0 - responder direction" — the **opposite** of the code
  at `:47-49` and of the spec (`$ON/docs/network-spec/mux.tex:97-99`: "set to 0 in segments
  from the initiator … 1 in segments from the responder"). Add "trust the code and
  `mux.tex`, not the comment above `encodeSDU`".
- **NET-16**: "using a definite list length for refuseReason tag 1/2 of 2 instead of 3" is
  not itself rejected — `decodeRefuseReason` discards the outer length (`Codec.hs:261`); the
  failure comes from the missing `tstr`. Also confirmed: the `[Int]` is rebuilt from
  undecodable terms (`:264-270`).
- **NET-22**: extend the header table with Dijkstra = 7 and the block table with
  Dijkstra = 8 (already there) — both confirmed by `Cardano/Node.hs:168-176, 189-201`,
  `$OC/ouroboros-consensus-cardano/cddl/base.cddl:11-19`, `cddl/node-to-node/chainsync/header.cddl:1-9`,
  `cddl/node-to-node/blockfetch/block.cddl:3-10`, and golden bytes `Header_Dijkstra` =
  `82 07 d8 18 59 03 51 …`, `Block_Dijkstra` = `d8 18 59 03 58 82 08 …`. Byron header
  envelope (the part the author stopped short of): `[0, [[0|1, size:word32], #6.24(bytes)]]`
  with 0 = boundary, 1 = regular (`$OC/…/Byron/Node/Serialisation.hs:215-230, 243-248`;
  `header.cddl:11-15`; golden `Header_Byron_EBB` = `82 00 82 82 00 18 5e d8 18 58 50 …`).
- **NET-24**: the `StIdle` limit is enforced by the *server* against an idle client; the
  `StNext`/`StIntersect` limits by the client against the server. The catalogue's vector
  only exercises the latter (see *Vector quality*). Stale comment confirmed at
  `TimeLimits.hs:78`.
- **NET-36**: server cap is `take (min maxPeers amount)` (`PeerSharing.hs:230-234`), so a
  request for 255 yields ≤ 10 — confirmed. Vector bytes need the NET-37 fix.
- **NET-38**: "acquiring `VolatileTip`/`ImmutableTip` cannot fail" confirmed at the LedgerDB
  level: `openStateRefAtTarget` returns `pure` for both tips and throws
  `PointTooOld`/`PointNotOnChain` only for `SpecificPoint`
  (`$OC/ouroboros-consensus/src/…/Storage/LedgerDB/V2.hs:623-633`; only V2 exists).
- **NET-42**: `MsgReplyGetMeasures` map values are `[size, capacity]` in that order
  (`LocalTxMonitor/Codec.hs:196-200`) — the *reverse* of `MsgReplyGetSizes`'s
  `[capacity, size, count]`. Worth adding to the trap list.
- **NET-47**: the state map is keyed by the remote `SockAddr` including port
  (`Core.hs:991` acts on `remoteAddress connId`), so TIME-WAIT refusal only bites when the
  reconnect comes from the *same source port*; a client using an ephemeral port is a new key.

## Refutations

No finding is wrong as a whole. Refuted sub-claims, with proof:

| ID | Refuted sentence | Proof |
|---|---|---|
| NET-30 | "the size must be exact" | `checkTxSize` tolerates ±32 (`V2.hs:421-429`, `Types.hs:102-103`) |
| NET-30 | vector `82 58 20 <32> 18 c8` | txid is `[eraIdx, hash]` (`SerialiseNodeToNode.hs:161-166`; golden `GenTxId_Conway` = `82 06 58 20 …`) |
| NET-37 | "The IPv6 case has the same issue per 32-bit word" | `HostAddress6` is "Independent of endianness" (network-3.2.8.0 haddock) |
| NET-40 | "`[1, result]` … `[2, …]`" | `encodeListLen 1 <> enc a` / `encodeListLen 2 <> …` (`Common.hs:542-552`) |
| NET-41 | "`[1, [eraIndex, …]]`" / "`[2, [1, [6, …]]]`" | same |
| NET-45 | "LocalStateQuery decoders ignore the outer list length" | `case (stok, f, len, key)` (`LocalStateQuery/Codec.hs:149`) |
| NET-14 | "Applies to: NtN + NtC" (time limit) | `noTimeLimitsHandshake` for NtC (`NodeToClient.hs:244, 293`; `Diffusion.hs:100`) |

## Severity re-grades

| ID | Current | Correct | Why |
|---|---|---|---|
| NET-30 | VALIDITY | INTEROP | The failure mode is a protocol error → disconnect (`V2.hs:389-392`), not a validity judgement; and with the ±32 tolerance an implementation that uses the plain wire length is already conformant. |
| NET-37 | INTEROP (UNVERIFIED) | INTEROP (VERIFIED) | Resolved above; keep INTEROP — wrong byte order silently poisons peer discovery. |
| NET-01, 17, 19, 25, 27 | CONSENSUS-CRITICAL | (consistency) | Their failure mode is an immediate, loud disconnect — the same class as NET-05/12/28 which are INTEROP. Only NET-21/22/23 can *silently* mis-decode. Either grade is defensible; pick one rule and apply it to all eight. |

## Duplicates

| Group | Overlap | Recommendation |
|---|---|---|
| NET-19 / NET-46 | NET-19's trap ("sending `MsgAwaitReply` twice … after `MsgAwaitReply` you may only send Roll*") is restated as NET-46's whole finding. | Keep both; move the sub-state trap out of NET-19 into NET-46 and cross-reference. |
| NET-27 / NET-31 | "the first request must be blocking" appears in both traps. | Keep both; state it once, in NET-31 (where the enforcement is cited). |
| NET-05 / NET-17 | both say "unknown number → `UnknownMiniProtocol`". | Fine as is (NET-17 is the table, NET-05 the behaviour). |

## Vector quality

Vectors that are not discriminating or not precisely checkable, each with a replacement:

| ID | Problem | Improved vector |
|---|---|---|
| NET-01 | "Ground truth: `mux.lua`" is a weak oracle: `min_mini_protocol_num = 1` (`mux.lua:18`) makes the dissector *skip* handshake SDUs (num 0), and `max = 15` drops Peras 16/17. | Keep the byte vector; drop `mux.lua` as ground truth, cite `mux.tex:97-99` + `Codec.hs:47-49`. |
| NET-06 | "send 1409 bytes … without the peer reading" is racy — the responder is started on demand and drains the queue. | Send **one** SDU `<ts> 00 08 05 81 <1409 bytes>` (header len field `05 81`). A single SDU is appended atomically (`Ingress.hs:122-134`), so `1409 > 1408` → `IngressQueueOverRun` deterministically; a 1408-byte SDU is accepted. |
| NET-15 | `{14: [764824073, false, 0, true]}` only produces `MsgQueryReply` if 14 is in the peer's map *and* the data decodes and is acceptable (`Server.hs:37-40`); wrong magic → `MsgRefuse`. | Add: "the version proposed must be one the peer supports and the magic must match; otherwise you get `82 02 …` (NET-16), never `82 03`." |
| NET-21 | `41 aa` is not a Cardano hash; consensus hashes are 32-byte `OneEraHash`. | Tip at slot 1000, blockNo 7: `82 82 19 03 e8 58 20 <32 bytes> 07`. |
| NET-22 | `d8 18 58 xx` implies a header < 256 bytes; real Praos headers are ~850–1100 bytes. | Conway header golden: `83 02 82 06 d8 18 59 03 51 <849 bytes> <tip>` (`golden/cardano/CardanoNodeToNodeVersion2/Header_Conway`). |
| NET-25 | `82 04 d8 18 58 xx <block>` — same length-prefix problem; mainnet blocks need `59` (< 64 KiB) or `5a`. | `82 04 d8 18 59 1e 7a 82 07 …` (`Block_Conway` golden, 7802 bytes). |
| NET-27 | "req 6" is policy-dependent. | "`84 00 f5 00 <n>`, `1 ≤ n ≤ 10`; the reference uses `maxNumTxIdsToRequest = 6` (`Policy.hs:93`)". |
| NET-30 | wrong bytes | see *Corrections*. |
| NET-36 / NET-37 | IPv4 word bytes | `82 01 9f 83 00 1a 04 03 02 01 19 0b b9 ff` (see NET-37). |
| NET-40 / NET-41 | bracket notation misleads | see *Corrections*; hex is fine. |
| NET-24 | only the client-side limit is exercised. | Add: "as a client, after `MsgIntersectFound` send nothing for 3373 s → the server closes (`ExceededTimeLimit StIdle`); with `ChainSyncIdleTimeout: 0` in the server's config it never does." |
| NET-18 | vector does not state the consequence of never sending keep-alive. | Add: "after `<ts> 00 02 00 02 81 00`, if no `MsgKeepAlive` (e.g. cookie 1: `<ts> 00 08 00 03 82 00 01`) arrives within 97 s the peer closes (`KeepAlive/Codec.hs:105`, `StartOnDemandAny` `NodeToNode.hs:310`)." |
| NET-42 | measures pair order not stated. | `MsgReplyGetMeasures` with one measure `"bytes"` size 1234 capacity 2097152: `83 0c 05 a1 65 62 79 74 65 73 82 19 04 d2 1a 00 20 00 00`. |
| NET-47 | "from the same address:port" is right but easy to miss. | Say explicitly: "reconnect **binding the same local port**; a reconnect from an ephemeral port is a new key and is accepted." |

## Missing golden data

All CDDL paths cited by the catalogue exist under `$ON/cardano-diffusion/protocols/cddl/specs/`
(15 files + `obsolete/` with 8), and every cited line number was checked and is right.
The tests referenced also exist (`Handshake/Test.hs`, `ChainSync/Codec/TimeLimits/Test.hs`,
`TxSubmission/TxLogic.hs`, `ConnectionManager/Timeouts.hs`, `ping/Cardano/Network/Ping.hs`).

**Missed, directly usable** (fills every `any` hole in `network.base.cddl`):

| Path | Covers |
|---|---|
| `$OC/ouroboros-consensus-cardano/cddl/base.cddl:11-19` | `ns8` — the 0-based era index table (Byron 0 … Dijkstra 7) |
| `$OC/ouroboros-consensus-cardano/cddl/node-to-node/chainsync/header.cddl` | ChainSync `header` = `ns8<byronHeader, #6.24(bytes .cbor era.header) …>`; Byron header = `[[0\|1, word32], #6.24(...)]` |
| `$OC/ouroboros-consensus-cardano/cddl/node-to-node/blockfetch/block.cddl` | `#6.24(bytes .cbor cardanoBlock)`, `cardanoBlock = byron.block / [2, shelley.block] … [8, dijkstra.block]` |
| `$OC/ouroboros-consensus-cardano/cddl/node-to-node/txsubmission2/tx.cddl` | `tx = ns8<byron.transaction, #6.24(bytes .cbor era.transaction) …>` |
| `$OC/ouroboros-consensus-cardano/cddl/node-to-node/txsubmission2/txId.cddl` | `txId = ns8<byronTxId, era.transaction_id …>`. **Caveat**: the argument order lists `conway, dijkstra, babbage` at positions 5–7 (own `TODO(geo2a)` comment at `:1`); the code (`dispatchEncoder`) uses era-list order (babbage 5, conway 6, dijkstra 7). Harmless for validation because all three ids are `bstr .size 32`, but do not copy the ordering. |
| `$OC/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/{Header,Block,SerialisedHeader,SerialisedBlock,GenTx,GenTxId}_{Byron_EBB,Byron_regular,Shelley,…,Dijkstra}` | Exact NtN bytes for every era. Hex checked: `Header_Shelley` `82 01 …`, `Header_Babbage` `82 05 …`, `Header_Conway` `82 06 d8 18 59 03 51 …`, `Header_Dijkstra` `82 07 …`, `Block_Byron_EBB` `d8 18 58 57 82 00 …`, `Block_Conway` `d8 18 59 1e 7a 82 07 …`, `Block_Dijkstra` `… 82 08 …`, `GenTxId_Byron` `82 00 82 00 58 20 …`, `GenTx_Conway` `82 06 d8 18 4e …`. |
| `$OC/ouroboros-consensus-cardano/golden/cardano/QueryVersion{2,3}/CardanoNodeToClientVersion{12..19}/` | NtC query / result goldens per version (NET-40) |
| `$OC/ouroboros-consensus-cardano/golden/cardano/disk/` and `cddl/disk/` | on-disk formats (out of this catalogue's scope; note for the storage catalogue) |
| `$OC/ouroboros-consensus-cardano/test/cardano-test/Test/Consensus/Cardano/{GenCDDLs,Golden,Serialisation}.hs` | the drivers that validate the above |

**Not on disk**: `sop-extras` source (`Data/SOP/Index.hs`); a 1.2 `ouroboros-network`
tarball; a CHaP checkout. See *Source provenance* for how the era index was confirmed
without it.

## Gaps

| # | Missing behaviour | Evidence | Risk |
|---|---|---|---|
| G1 | **Keep-alive responder deadline.** The peer's keep-alive server starts as soon as *any* on-demand protocol receives data (`StartOnDemandAny`) and then waits in `StClient` with a 97 s limit; a node that opens ChainSync but never sends `MsgKeepAlive` is dropped after 97 s. The reference client sends immediately and then every 10 s with a fresh random `Word16` cookie. | `$ON/network-mux/src/Network/Mux/Types.hs:172-175`; `$ON/cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:308-313`; `KeepAlive/Codec.hs:105`; `$OC/…/Network/NodeToNode.hs:1112, 1129`; `$ON/ouroboros-network/lib/Ouroboros/Network/KeepAlive.hs:55-59, 94-102` | Silent disconnect ~97 s after the first ChainSync message; looks like flakiness. NET-18/35 hint at it but no finding states it. |
| G2 | **Byron header NtN envelope** (`[0, [[0\|1, size], #6.24(bytes)]]`, boundary = 0, regular = 1, `size` = block size hint) — the catalogue explicitly stopped short. | `$OC/…/Byron/Node/Serialisation.hs:215-230, 243-248`; `header.cddl:11-15`; golden `Header_Byron_EBB` | Cannot sync the first ~4.5 M slots of mainnet. |
| G3 | **HFC envelope on TxSubmission2**: txid = `[eraIdx, hash]`, tx = `[eraIdx, #6.24(bytes)]` (Byron tx: `[0, [0..3, …]]` no CBOR-in-CBOR). | `SerialiseNodeToNode.hs:154-166`; `Byron/Node/Serialisation.hs:141-149`; `txId.cddl`, `tx.cddl`; goldens | Every tx exchange fails to decode. |
| G4 | **Size accounting for TxSubmission2** is consensus' `txWireSize` on both sides, with ±32 tolerance (see NET-30). | `NodeKernel.hs:921-927`; `$OC/…/Network/NodeToNode.hs:360`; `HardFork/Combinator/Mempool.hs:312-324` | Off-by-a-few is fine; off by the envelope + wrapper (>32) is a disconnect. |
| G5 | **NtC handshake has no protocol time limit** (byte limit and SDU timeout only). | `NodeToClient.hs:244, 293`; `Diffusion.hs:100` | A conformance suite that asserts "NtC closes after 10 s in `StPropose`" is wrong. |
| G6 | **Handshake query needs a common version first**: `MsgQueryReply` is only produced on the `Right … | query agreedData` branch; a version/magic mismatch yields `MsgRefuse` even with `query = true`. | `Handshake/Server.hs:36-48` | Query tooling that proposes a stale version gets `MsgRefuse` and misreads it. |
| G7 | **`MsgAcceptVersion` naming an undecodable version** makes the client `fail` in the decoder (bare close, no `MsgRefuse`). | `Handshake/Codec.hs:165-171` | Server-side reimplementations must echo one of the *proposed* keys, byte-exact. |
| G8 | **ChainSync `StIdle` timeout is server-enforced** (3373 s default, configurable, `0` disables) — a client that pipelines nothing and idles is dropped. | `TimeLimits.hs:59-62`; `$OC/…/Network/NodeToNode.hs:885`; `$CN/…/Run.hs:513-517` | Long-idle followers (e.g. a client that stops requesting at tip) get disconnected ~56 min later. |
| G9 | **LocalTxMonitor measure pair order** `[size, capacity]` vs GetSizes `[capacity, size, count]`. | `LocalTxMonitor/Codec.hs:93-99, 196-200` | Silent wrong numbers. |
| G10 | **Stale in-source comment** on the mux direction bit. | `$ON/network-mux/src/Network/Mux/Codec.hs:29-32` vs `:47-49`, `mux.tex:97-99` | An implementer reading haddocks inverts the bit → every SDU misrouted (NET-01). |
| G11 | **Unknown handshake keys bypass the ordering check entirely** (they are skipped before `prev` is compared), so `{14, 99, 15}` is accepted while `{15, 14}` is not. NET-13 says `prev` is not advanced, but not that unknown keys are unordered. | `Handshake/Codec.hs:225-234` | Only affects a strictness test; no interop risk. |
| G12 | **PeerSharing decoder accepts both definite and indefinite `peerAddresses`**, encoder emits `80` for empty and `9f … ff` otherwise (same rule as ChainSync's `encodeList`). NET-29 mentions PeerSharing as "opposite" of TxSubmission2 without stating the rule. | `…/PeerSharing/Codec.hs:81-93` | Minor; a strict definite-only decoder would reject real replies. |
| G13 | **`ProtocolErrorRequestedTooManyTxids` uses the *pre-ack* outstanding count**: `unackedNo − ackNo + reqNo > 10` — i.e. the post-ack window may not exceed 10. NET-31 states the formula correctly; the vector should include one: unacked 10, `ack 3 req 3` (10 − 3 + 3 = 10) ok; `ack 3 req 4` (= 11) → error. | `Outbound.hs:103-108` | Off-by-window bug → disconnect. |
| G14 | **`MsgReplyTxIds` blocking reply with an empty list** is rejected by the *decoder* (`fail`, i.e. `DecoderFailure`, not a `ProtocolError`) — NET-34 says so; worth noting the error class differs from the NET-31 list because it surfaces as a codec failure, not an inbound-logic exception. | `TxSubmission2/Codec.hs:421-422` | Test expectation on the exception type. |
