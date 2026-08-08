---
type: Research
title: "Node-to-client (N2C)"
---

# Node-to-client (N2C)

The protocols local clients (`cardano-cli`, `cardano-db-sync`, wallets) speak to a node
over its **Unix-domain socket** (`CARDANO_NODE_SOCKET_PATH`). Same mux/SDU framing as N2N
([mux-wire-format.md](mux-wire-format.md)) and the same CBOR codec; **different transport
(AF_UNIX, not TCP), handshake version table, and mini-protocol ids**. This is cardano-bean
milestone **M4** ([ADR-0007](../../decisions/0007-node-to-client-interface.md)).

> **Status: Handshake + LocalTxSubmission IMPLEMENTED and wire-verified** (the M4.2 submit
> path — a local client gets a tx accepted into the mempool, forged and diffused).
> LocalStateQuery / LocalChainSync / LocalTxMonitor remain research scaffold for a later pass.
> Verified against: the N2C CDDL in foliage's cabal cache —
> `foliage/_cache/ouroboros-network/0.1.0.0/test-cddl/specs/{handshake-node-to-client,
> local-tx-submission}.cddl` (the structure); the **current** ouroboros-network
> `cardano-diffusion/api/lib/Cardano/Network/NodeToClient/Version.hs` on `main` (the V16..V23
> table + `versionData` shape — the cached 0.1.0.0 copy only reaches V14 with bare-uint
> versionData, the modern form differs, see Handshake below); and local ouroboros-consensus
> `…/HardFork/Combinator/Serialisation/Common.hs:409` (`encodeNS`, the GenTx era wrap).
>
> **M4.5 gate PASSED (confirmed live):** a stock **cardano-cli 10.15.1** (cardano-node 11.0.1,
> native aarch64-darwin) submitted a Conway tx through cardano-bean's socket and got
> `SubmitSuccess`, and we computed the byte-identical txid. Reproduce: `make verify-n2c-cli`
> (`scripts/n2c-cli-crosscheck.sh`). The inverse of the M3.5 block-adoption gate.

## Transport

Unix-domain stream socket. Java: `ServerSocketChannel.open(StandardProtocolFamily.UNIX)`
bound to a `UnixDomainSocketAddress` (JDK ≥16); the accepted channel's streams feed the
existing `Mux`. The 8-byte SDU header framing is **identical** to N2N — only the
mini-protocol ids carried in it differ. So `Mux`/`MuxChannel`/`SduHeader` are reused
unchanged; M4.1 is mostly a new *bearer* + a new handshake.

## N2C mini-protocol numbers  *(CONFIRMED)*

`Handshake=0`, **`LocalChainSync=5`, `LocalTxSubmission=6`, `LocalStateQuery=7`,
`LocalTxMonitor=9`** — distinct from N2N's `0/2/3/4/8`. Rather than mix these into the N2N
`MiniProtocolId` enum, `Mux.channel(int)` / `responderChannel(int)` address a protocol by raw
number; the N2C server uses `0` and `6` directly.

## Handshake (0)  *(CONFIRMED — `NodeToClientHandshake`)*

Same `propose=[0,{vn=>data}]` / `accept=[1,vn,data]` / `refuse=[2,reason]` structure as
the N2N handshake ([handshake.md](handshake.md)), with two N2C specifics:

- **The 15th bit is set on every version number** — `versionNumber = 0x8000 | v`
  (`nodeToClientVersionBit = 15`). The handshake CDDL even spells it out (its example table is
  `32777…32782` = `0x8000|9 … 0x8000|14`); the *current* `Version.hs` defines
  **`NodeToClientV_16` (Conway) through `NodeToClientV_23`** → `32784..32791`. We negotiate
  `[16, 23]`.
- **versionData = `[networkMagic, query]`** — a 2-element array (`query` a bool we always send
  `false`), **not** the bare `networkMagic` uint the *old* cached 0.1.0.0 CDDL shows. The
  current encoder is `CBOR.TList [TInt networkMagic, TBool query]` **unconditionally** for all
  V16..V23 (no version boundary) — this is the subtlety the stale local cache hides, and why we
  trust the `main`-branch `Version.hs` over the cached spec here. Magic: Preview=2, Preprod=1,
  Mainnet=764824073.

We respond as the node (`respond`): accept the highest mutually-supported version whose magic
matches, else refuse with `VersionMismatch = [0, [versionNumber…]]`. Golden bytes
(`NodeToClientCodecTest`): propose V16/magic 2 = `82 00 a1 19 80 10 82 02 f4`; accept =
`83 01 19 80 10 82 02 f4`.

## LocalTxSubmission (6) — the M4.2 submit path  *(CONFIRMED — `localtxsubmission/*`)*

Submit one tx, get accept/reject. Encodings verified against `local-tx-submission.cddl`:

- `[0, tx]` **SubmitTx** — `tx` is the era-wrapped `GenTx` (see below).
- `[1]` **AcceptTx**
- `[2, rejectReason]` **RejectTx** — the era-wrapped `ApplyTxErr`. We currently carry a
  placeholder CBOR reason; modelling the Conway tx-application error byte-for-byte is the one
  remaining reject-reason refinement (the *accept* path — a valid tx — is unaffected).
- `[3]` **Done**

Agency: the client (`cardano-cli`) holds agency at *Idle* → SubmitTx → server replies
Accept/Reject → *Idle*; the client may then send Done. Our `LocalTxSubmissionServer` hands the
submitted `tx` to a `LocalTxSubmitHandler`; the node wires that to `Mempool.admit`
(`NodeToClientServer`) → AcceptTx on success, RejectTx otherwise.

**`cardano-cli transaction submit` drives only Handshake + this protocol** — verified from
cardano-api `submitTxToNodeLocal` (`IPC.hs:577`): it reads the era from the tx file's
TextEnvelope (no node query), then `connectToLocalNode` with
`LocalNodeClientProtocols { localChainSyncClient = NoLocalChainSyncClient, localTxSubmissionClient
= Just (… SendMsgSubmitTx tx … SendMsgDone), localStateQueryClient = Nothing,
localTxMonitoringClient = Nothing }`. So **LocalStateQuery is not on the submit path** — it is
needed only for `cardano-cli query` / `build` (the M4.3 work below), which is why submit works
without it.

### The submitted `tx`: a HardFork `GenTx`  *(CONFIRMED — `encodeNS`, Common.hs:409)*

`tx` is **not** the bare transaction — it is the era-tagged `GenTx`. ouroboros-consensus encodes
a HardFork `GenTx` with `encodeNS`:

```
[ encodeListLen 2, encodeWord8 <eraIndex>, <inner era GenTx> ]   -- i.e. [eraIndex, innerTx]
```

Conway's `eraIndex` is **6** (Byron 0 … Conway 6). The inner Shelley-era GenTx is the
transaction itself — the standalone `[body, witness_set, is_valid, auxiliary_data/null]` —
**CBOR-in-CBOR (tag 24) wrapped**: the Shelley `GenTx` `ToCBOR` is `wrapCBORinCBOR toCBOR tx`
(ouroboros-consensus-cardano `Shelley/Ledger/Mempool.hs:253`), so a real client sends
`[6, #6.24(bstr .cbor conway-tx)]`. `node.localclient.GenTx.extractStandaloneTx` unwraps the
2-element envelope and the tag-24 (and tolerates a bare inner) down to the standalone tx
`Mempool.admit` takes; `wrapConway` is the inverse used by tests.

### Verified end-to-end

- `NodeToClientLoopbackTest` — handshake then submit → accept/reject; magic mismatch refuses.
- `NodeToClientServerTest` — over a **real Unix socket**: connect, handshake, submit a Conway
  `GenTx` → accepted into the mempool (the exact path `cardano-cli transaction submit
  --socket-path` drives).
- `NodeToClientCodecTest` — golden bytes pin the handshake + LocalTxSubmission encodings.
- `MempoolDiffusionTest` — a submitted tx then diffuses to a peer over N2N TxSubmission2, so the
  N2C and N2N sides share one `Mempool`.
- **`make verify-n2c-cli` (M4.5 gate)** — a *stock* `cardano-cli 10.15.1` builds, signs and
  submits a Conway tx through cardano-bean (`LocalNodeMain` serving the socket) and gets
  `SubmitSuccess`; the script asserts the reported txhash equals the id our node logged admitting.

## LocalStateQuery (7) — M4.3  *(protocol + `query tip` CONFIRMED live)*

Acquire a state, run queries, release — protocol codec/state machine in
`localstatequery/*`. Message tags Acquire `[0,point]`/`[8]` · Acquired `[1]` · Failure
`[2,f]` · Query `[3,q]` · Result `[4,r]` · Release `[5]` · ReAcquire `[6,point]`/`[9]` · Done
`[7]`. We acquire the current tip immediately, so Acquire always succeeds.

**Query envelopes (source-verified — consensus `Ledger/Query.hs`, `HardFork/.../
SerialiseNodeToClient.hs`, `.../Common.hs`; cross-checked on the wire):**

- top-level `Query`: `[0, blockQuery]` BlockQuery · `[1]` GetSystemStart · `[2]`
  GetChainBlockNo · `[3]` GetChainPoint.
- HardFork block query: `[2, hfq]` **QueryHardFork** (`[0]` GetInterpreter, `[1]` GetCurrentEra)
  · `[0, [2, eraIdx, inner]]` **QueryIfCurrent** (era-specific; Conway `eraIdx = 6`).
- results: GetSystemStart `[year, dayOfYear, picos]`; GetChainBlockNo `WithOrigin` (`[0]`
  origin); GetChainPoint `[]`/`[slot, hash]`; GetCurrentEra bare era-index uint; GetInterpreter
  the era-history `Summary`. **QueryHardFork + top-level results are bare; QueryIfCurrent results
  carry the `[1, …]` current-era (Right) envelope** (era mismatch = `[2, …]`).

`LocalStateQueryDispatcher` decodes this tree and answers what a fresh node serves from genesis +
tip. **Confirmed live:** `cardano-cli query tip --testnet-magic 2` against cardano-bean returns
`{"era":"Conway","epoch":0,"slotInEpoch":0,"slotsToEpochEnd":86400,...}` — GetCurrentEra,
GetInterpreter (era history), GetChainBlockNo/Point and GetSystemStart all round-trip.

| `cardano-cli` | queries | status |
|---|---|---|
| `query tip` | era · interpreter · chain block-no · chain point · system-start | ✅ live |
| `query protocol-parameters` | `GetCurrentPParams` (QueryIfCurrent, Conway) | ✅ live (full 31-field deployed-Conway pparams) |
| `query utxo --address`/`--tx-in` | `GetUTxOByAddress` `[2,6,…]` / `GetUTxOByTxIn` `[2,15,…]` | ✅ live (empty — no ledger loaded) |
| `transaction build` | era · system-start · pparams · UTxO · stake (a sequence) | needs a funded UTxO (owner-gated) |

QueryIfCurrent results carry the current-era envelope `[1, result]`; an unfunded node answers the
UTxO queries with an empty map (`[1, a0]`). `GetCurrentPParams` (`[1,3]`) returns a full Conway
pparams (`[1, <31-field array>]`) — **the layout was nailed against the live cli**: deployed Conway
is **31 fields** (poolVotingThresholds = 5 incl. `ppSecurityGroup`, plus a trailing
`minFeeRefScriptCostPerByte`), differing from the current cardano-ledger HEAD's 30-field
`ConwayPParams`. The only remaining `cardano-cli` driver is **`transaction build`**, which selects
and resolves inputs against the UTxO — it needs a **funded** UTxO, so it (and the M4.5
pool-registration gate) is owner-gated on faucet ADA + a synced/snapshot-loaded ledger (see the
Preview SPO work). The values we serve are plausible defaults, not a specific network's — a loaded
snapshot would supply real pparams + UTxO.

Implement **on demand**, not the whole query GADT.

### `kes-period-info` fix (mainnet KES rotation, 2026-08) — the wire protocol bug, then two version-skew bugs

**The report:** `cardano-cli query kes-period-info --mainnet --op-cert-file …` against bean's live
mainnet socket failed with `DecoderFailure … ServerHasAgency (SingQuerying) (DeserialiseFailure 2
"codecLocalStateQuery (SingQuerying) unexpected key (2, 2)")`.

**Root cause 1 (the actual defect, general): a wire-protocol violation, not a missing query.**
`LocalStateQueryServer` answered a query it couldn't serve with `MsgFailure` (`[2, code]`) — but
`MsgFailure` is only a legal reply to `MsgAcquire`/`MsgReAcquire` in the pinned
`Ouroboros.Network.Protocol.LocalStateQuery` state machine; after `MsgQuery` the peer is in
`SingQuerying`, where the only legal reply is `MsgResult`. `[2, 2]` there is exactly the
`unexpected key (2, 2)` cardano-cli hit. This mechanism (added for I0, "an unserved query must not
hang the client") was reused for every unimplemented query, so *any* query bean doesn't yet serve
corrupted the wire the same way — and, separately, it could hang the client anyway once fixed
naively: a real N2C connection shares one mux across all its mini-protocols with no per-protocol
"I'm done" signal, so ending only the failing responder's loop leaves siblings the client never
drives (the common case) unanswered forever. Fixed: an unserved query now closes the **whole**
connection (`MuxChannel#mux()`), matching how a genuine decode failure would behave upstream — see
`LocalStateQueryServer`'s class javadoc.

**What was actually missing:** `kes-period-info` needs `GetGenesisConfig` (`[1,11]`, for
`slotsPerKESPeriod`/`maxKESEvolutions`/`systemStart` — genesis-only, never on-chain-updatable) and
`GetCBOR(DebugChainDepState)` (`[2,9,[13]]`, for the per-pool op-cert-counter chain state), neither
served before. Both are now implemented in `LocalStateQueryDispatcher` (`genesisConfig` /
`protocolState`), live-verified against a real `cardano-cli 10.15.1` (see below) — plus
`GetEpochNo` (`[1,1]`) and `GetUTxOWhole` (`[1,7]`), two more gaps found while mapping
`leadership-schedule` / bare `query utxo`.

**Two version-skew bugs the live test caught that reasoning-from-source alone did not:**

1. `sgProtocolParams` is **not** the current era's PParams. `ShelleyGenesis.sgProtocolParams ::
   PParams (ShelleyEra c)` is hard-typed to the *original* Shelley pparams record regardless of the
   chain's current era — it is the genesis file's frozen snapshot, not a live value. Embedding
   bean's live Conway pparams there decodes fine standalone (proven separately by `query
   protocol-parameters` working) but throws `Expected tag`/`expected list len or indef` once
   nested, because Shelley's own `a0`/`rho`/`tau`/`d` are **unconditionally** CBOR tag-30
   (`BoundedRatio`'s own `EncCBOR`, no ambient-version check) and its `protocolVersion` is a nested
   `[major, minor]` pair (the *flat*, two-term form only backs the pre-node-10.5
   `LegacyShelleyGenesis`/`LegacyPParams` shim, which this query doesn't reach at bean's negotiated
   `ShelleyNodeToClientVersion >= 13`) — a different shape from Conway's own version-gated
   encoding. See `LocalStateQueryDispatcher#shelleyGenesisPParams`.
2. `GetCBOR`'s wrapped result is real CBOR-in-CBOR (tag 24) — `Ouroboros.Network.Block`'s `instance
   Serialise (Serialised a)` is `[encodeTag 24, encodeBytes bs]`. Bean's existing `GetPoolState`/
   `GetStakeSnapshots` handlers wrap bare (no tag) and are independently live-verified correct that
   way, so the two GetCBOR-wrapped queries are **not** byte-identical in their outer framing —
   `DebugChainDepState` needed the tag added, `GetPoolState`/`GetStakeSnapshots` were left as-is.

**Verification:** live-reproduced the original failure against node-1's real mainnet socket
(`ssh node`, read-only), then iteratively fixed and re-verified against a **locally-run** bean
instance (network magic pinned to mainnet, so `GetGenesisConfig` answers mainnet's real genesis
constants) reached from node-1 over an SSH reverse tunnel, driven by the **same real `cardano-cli
10.15.1`** node-1 uses — never deployed to node-1 itself. Each of the two version-skew bugs above
surfaced as a *different* live decoder error at a different byte offset, confirming they were
real, distinct defects, not one bug manifesting twice. The final live run's failure moved entirely
into `ChainSync` (`getLocalChainTip`, a separate, already-production-proven mechanism the verify
harness stubbed too simply) — i.e. every `LocalStateQuery` step `kes-period-info` needs decoded
successfully. Byte-exact golden tests pin all four new queries in
`LocalStateQueryDispatcherTest` (mainnet/preprod/preview genesis constants verified against the
networks' real, public `shelley-genesis.json`).

**Follow-up (2026-08-05, `fix/n2c-ocert-counters-exposure`): the residual gap below was wrong —
it was an exposure gap, not a tracking gap.** `PeerHeaderValidator`/`HeaderMonitor` already
maintain the real per-issuer op-cert counters for CONS-5, seeded from the snapshot's own
`PraosState.ocertCounters` (`SnapshotLoader.loadOcertCounters`) and advanced by every subsequent
header; the multi-peer follow's `SettledNonceCheckpointer` folds exactly this map for the SETTLED
chain. `LocalStateQueryDispatcher#protocolState` was simply never wired to read it. Fixed: a new
`NodeQueryState#ocertCountersCbor` seam, bound in `FullNodeMain#followMultiPeer` from
`SettledNonceCheckpointer::opcertCountersSnapshot` (both `SnapshotNodeQueryState` and
`ChainNodeQueryState`, whichever is live). The key-identity question (does bean's per-peer
`issuerHex` — `Blake2b-224(issuer cold vkey)`, `BlockHeader#issuerVkeyHash` — match upstream's
`KeyHash 'BlockIssuer`?) is source-verified: `ADDRHASH StandardCrypto = Blake2b_224`
(cardano-ledger-core `Crypto.hs`) and `hashKey (VKey vk) = KeyHash $ hashVerKeyDSIGN vk` where
`hashVerKeyDSIGN = hashWith rawSerialiseVerKeyDSIGN` (cardano-crypto-class `DSIGN/Class.hs`) — the
same Blake2b-224 of the same raw cold-vkey bytes, byte-for-byte; cardano-cli's own consumer
(`opCertOnDiskAndStateCounters`, `EraBased/Query/Run.hs`) confirms it by looking the op-cert's
`stakePoolVKey` up in `Consensus.getOpCertCounters`'s map the same way. Live-verified: a real
`cardano-cli 10.15.1` decoding `query protocol-state` against a locally-run bean instance reported
a freshly-generated throwaway pool's real counter in `oCertCounters`, not the empty map (see
`KesPeriodInfoLiveCliIT`). A genuinely unsynced node (no counter source bound — the single-peer
`HeaderMonitor` path is not yet wired) still correctly answers the empty map, so `kes-period-info`
still reads "No blocks minted so far" there — that remains the true state for that node, not a
misreport. The KES interval/expiry — the command's primary, safety-relevant output — comes
entirely from `GetGenesisConfig` + the chain tip and was never affected either way.

**Map of other `cardano-cli query` commands against bean (live, mainnet, read-only):**

| command | status |
|---|---|
| `tip`, `protocol-parameters`, `stake-pools` | ✅ already worked |
| `stake-snapshot`, `pool-params`, `pool-state` | ✅ already worked (unaffected by this fix) |
| `utxo --address` / `--tx-in` | ✅ already worked |
| `utxo` (bare / `--whole-utxo`, `GetUTxOWhole`) | ❌ hit the same wire-corruption bug → ✅ fixed (`NodeQueryState.utxoWholeCbor`, defaults empty) |
| `kes-period-info` | ❌ the reported bug → ✅ fixed |
| `leadership-schedule` | ❌ **still incomplete**: needs `GetEpochNo` (now served) + `GetProtocolState` (now served) + `GetCBOR(GetPoolDistr)` (`--current`) or `GetCBOR(DebugEpochState)` (`--next`, a full `NewEpochState` snapshot) — neither of the last two is implemented; out of scope for this pass |

## LocalChainSync (5) / LocalTxMonitor (9) — M4.4

**LocalTxMonitor (9) done + live** (`localtxmonitor/*`, served by `NodeToClientServer` via
`MempoolTxMonitor`): Acquire `[1]` → Acquired `[2,slot]`, NextTx `[5]`→`[6]`/`[6,tx]`, HasTx
`[7,id]`→`[8,bool]`, GetSizes `[9]`→`[10,[cap,size,n]]`, Release `[3]`, Done `[0]` — backed by the
node's `Mempool`. **Confirmed live:** after a `transaction submit`, `cardano-cli query tx-mempool
info` reports `{"capacityInBytes":4194304,"numberOfTxs":1,"sizeInBytes":197,"slot":0}` — submit and
monitor share one mempool. NextTx serves the wire-faithful GenTx `[6, #6.24(tx)]`
(`GenTx.wrapConwayInCbor`); HasTx's GenTxId byte-match is loopback-tested (live `tx-exists` wire-form
to confirm). LocalChainSync = chain-sync over full **blocks** for db-sync-style clients; not yet
implemented and not needed for SPO registration.

## `cardano-cli` → N2C mapping (the M4 goal)

`transaction submit` → **LocalTxSubmission (6)**. `transaction build` + `query *` →
**LocalStateQuery (7)** (+ a little LocalChainSync for the tip). So the staged plan:
**M4.2 makes `submit` work** (build the tx via the runbook's `build-raw`/Blockfrost path);
**M4.3 makes `build`/`query` work natively**, fully self-hosting the SPO runbook (Path C).

## Sources

- **N2C CDDL** (structure — message tags, versionTable, refuseReason, the 15th-bit note):
  `foliage/_cache/ouroboros-network/0.1.0.0/test-cddl/specs/{handshake-node-to-client,
  local-tx-submission}.cddl`. Note the cached package is **0.1.0.0** — old enough that its
  `NodeToClientVersionData` is a bare `networkMagic` uint at V9..V14; trust the current source
  (next bullet) for the modern V16+ `[networkMagic, query]` form.
- **Current version table + versionData encoder:** ouroboros-network `main`,
  `cardano-diffusion/api/lib/Cardano/Network/NodeToClient/Version.hs` (V16..V23;
  `nodeToClientVersionBit = 15`; `encodeTerm = TList [TInt networkMagic, TBool query]`).
- **GenTx era wrap:** local ouroboros-consensus
  `…/HardFork/Combinator/Serialisation/Common.hs:409` (`encodeNS`) +
  `SerialiseNodeToClient.hs` (per-era enable/disable).
- Cardano Blueprint network section — [../specs/cardano-blueprint.md](../specs/cardano-blueprint.md).
- **Live cross-check (rules 3/8) — done for submit:** `make verify-n2c-cli`
  (`scripts/n2c-cli-crosscheck.sh`) pulls a stock cardano-cli (the `cardano-tools` bundle from
  `github:input-output-hk/haskell-nix-example/with-kupo`, cached on cache.zw3rk.com) and round-trips
  a real `transaction submit` through cardano-bean. The same is still owed for the LocalStateQuery /
  LocalTxMonitor encodings when those land.
