# Review of `11-storage-chaindb.md` (STO-01 .. STO-40)

Reviewed against `ouroboros-consensus` at `0ce94ef215312633d44d049ea1a7e30eb4b3deb6`
(branch `angerman/fix-darwin-codesign`, committer date 2026-09-01) and `cardano-node`
`master` at `a38eac60b`. All paths below are relative to
`/Users/angerman/Projects/iohk/ouroboros-consensus/` unless prefixed with `cardano-node/`,
`cardano-base/`, or `fs-api/` (the latter extracted from
`~/.cache/cabal/packages/hackage.haskell.org/fs-api/0.4.0.0/fs-api-0.4.0.0.tar.gz`).

Method: every cited `file:line` was opened and the snippet compared; every claim was
re-derived from the code, not from comments. Numbers were recomputed. The on-disk
specifications under `ouroboros-consensus-cardano/cddl/disk/**` and the three NtN CDDL files
were read and used as the reference for the byte layouts.

Important context the catalogue misses: the checkout is **136 commits past** the
`release-ouroboros-consensus-4.0.0.0` tag (`710fc31ca`, 2026-07-30). The cabal `version:
4.0.0.0` line (`ouroboros-consensus.cabal:3`) is the *last released* number, not evidence
that HEAD equals the release. `cardano-node/cardano-node.cabal:179` pins
`ouroboros-consensus ^>= 4.1`, i.e. cardano-node master already targets a newer consensus
than this checkout. This matters for STO-27.

---

## Verdict summary

| Bucket | Count | IDs |
|---|---|---|
| CONFIRMED | 29 | STO-01, 02, 03, 05, 06, 07, 08, 09, 10, 14, 15, 16, 17, 18, 19, 20, 21, 22, 25, 26, 28, 29, 30, 32, 33, 34, 36, 37, 38 |
| CORRECTED | 10 | STO-04, 11, 12, 13, 23, 24, 27, 31, 35, 40 |
| REFUTED | 1 | STO-39 (headline claim; the byte-range half survives, see Corrections) |
| UNVERIFIABLE | 0 whole findings (3 sub-claims, listed at the end of Corrections) | — |
| DUPLICATE | 0 exact (5 overlapping groups, see Duplicates) | — |

Compatibility classes judged wrong: **18** (16 findings whose class should be INTERNAL, plus
STO-24 and STO-39 whose class is right for one half of the finding and wrong for the other).

The CRC-32 variant for STO-25 is **settled**: standard zlib CRC-32.

---

## Compatibility-class audit

Rule applied (the brief's own definition): BYTE-FORMAT = bytes or names on disk a second
implementation must read or write; OBSERVABLE-BEHAVIOUR = visible from outside the process
(peers over NtN/NtC, Mithril, or any consumer of the DB directory); INTERNAL = a local policy a
second implementation is free to change. "Visible in a trace, in disk usage, or through the
in-process ChainDB API" is not observable under that rule.

| ID | Catalogue class | Correct class | Why |
|---|---|---|---|
| STO-06 | OBSERVABLE-BEHAVIOUR | INTERNAL | Whether a header-only read is CRC-checked is a local verification depth. A stricter implementation is conformant. `ImmutableDB/Impl/Iterator.hs:683-703`. |
| STO-07 | OBSERVABLE-BEHAVIOUR | INTERNAL | Startup validation depth is local recovery policy (`Validation.hs:167-169`, `ouroboros-consensus-diffusion/.../Node.hs:514-520`). Validating more is conformant. |
| STO-08 | OBSERVABLE-BEHAVIOUR | INTERNAL (rewrite policy) + BYTE-FORMAT note | The rewrite policy is local. The format-level fact that matters for interop is: `.primary`/`.secondary` are derivable from `.chunk` and may lag it after a crash, so a reader must treat the chunk file as authoritative (`Validation.hs:324-327`). |
| STO-09 | OBSERVABLE-BEHAVIOUR | INTERNAL (truncation policy) + BYTE-FORMAT note | Reading requirement that survives: a `.chunk` file written by a crashed node may end with a partial CBOR item; a reader must tolerate it (`Validation.hs:436-442`). |
| STO-17 | OBSERVABLE-BEHAVIOUR | INTERNAL | File-granular GC is local (`VolatileDB/Impl/FileInfo.hs:93-97`). No peer or on-disk consumer depends on it. |
| STO-18 | OBSERVABLE-BEHAVIOUR | INTERNAL | Same (`VolatileDB/Impl.hs:505-507`). |
| STO-19 | OBSERVABLE-BEHAVIOUR | INTERNAL | `maxBlocksPerFile` is a tunable (`VolatileDB/Impl.hs:186`, default 1000); rollover cadence is local. |
| STO-20 | OBSERVABLE-BEHAVIOUR | INTERNAL | Duplicate-resolution on recovery is local (`VolatileDB/Impl/State.hs:413-424, 453-505`). |
| STO-21 | OBSERVABLE-BEHAVIOUR | INTERNAL | GC delay/batching is timing of a local cache; not configurable from cardano-node (no hits for `GcDelay`/`GcInterval` in `cardano-node/src`) and invisible to peers. |
| STO-22 | OBSERVABLE-BEHAVIOUR | INTERNAL | Pruning of `cdbInvalid` is local; the peer-visible outcome (a resent invalid block gets the sender disconnected) is identical whether the hash is cached or re-validated. |
| STO-26 | OBSERVABLE-BEHAVIOUR | INTERNAL | Snapshot admission at startup is local policy (`LedgerDB/API.hs:571-575, 599-604`). |
| STO-29 | OBSERVABLE-BEHAVIOUR | INTERNAL | Retention count is an operator-configurable local knob (`cardano-node/src/Cardano/Node/Configuration/POM.hs:499, 510`). |
| STO-32 | OBSERVABLE-BEHAVIOUR | INTERNAL (except the punishment branch) | `AddBlockPromise`/`deliverWrittenToDisk` are in-process. Only `InvalidBlockPunishment.enact ... BlockItself` (`ChainSel.hs:430-434`) is peer-visible, and it belongs with the ChainSync-client findings. |
| STO-33 | OBSERVABLE-BEHAVIOUR | INTERNAL | `olderThanImmTip` decides what is stored locally (`ChainSel.hs:553-580`); peers cannot observe it. |
| STO-34 | OBSERVABLE-BEHAVIOUR | INTERNAL | Shape of the invalid-block cache is local (`ChainSel.hs:1223-1243, 1359-1365`). |
| STO-38 | OBSERVABLE-BEHAVIOUR | INTERNAL | The "made progress" anti-livelock rule is an implementation strategy (`ChainDB/Impl/Iterator.hs:120-131`). The external contract is only "blocks on the selected chain stay retrievable; fork blocks may vanish after GC". |
| STO-24 | BYTE-FORMAT | BYTE-FORMAT for `[1, extLedgerState]`; INTERNAL (dead code) for the 3-tuple branch | See Corrections: the legacy branch is unreachable for any node-written snapshot. |
| STO-39 | BYTE-FORMAT (on disk) | BYTE-FORMAT for the byte-range fields; the envelope is NtN WIRE format and out of this catalogue's scope | See Refutations. |

Classes that are right but over-broad: STO-04 and STO-11 say "BYTE-FORMAT and
OBSERVABLE-BEHAVIOUR"; both are purely BYTE-FORMAT (index layout, chunk boundaries). STO-30 is
INTERNAL for the retention rule, but the directory-name grammar it relies on is BYTE-FORMAT
and deserves its own statement (see Gaps).

Classes confirmed correct: STO-01, 02, 03, 05, 10, 13, 14, 15, 16, 23, 25, 31 (BYTE-FORMAT);
STO-27, 28 (OBSERVABLE-BEHAVIOUR via Mithril: `docs/website/contents/references/consensus_configuration.md:239`
states that nodes with the same interval/offset snapshot the same slots and that Mithril
compares snapshots across nodes); STO-35, 36, 37 (OBSERVABLE-BEHAVIOUR: rollback bound,
future-block rejection, and ChainSync-server rollback points are protocol-visible); STO-40
(mixed, as stated).

---

## Byte layouts

All integers big-endian. Confirmed from the Haskell encoders/decoders and, where noted, from
the Kaitai/CDDL specifications in `ouroboros-consensus-cardano/cddl/disk/`.

### `immutable/NNNNN.primary` (`primary.ksy`; `ImmutableDB/Impl/Index/Primary.hs:84-88, 144-156, 298-347`)

| Offset | Width | Field |
|---|---|---|
| 0 | 1 | version, must be `0x01` (`currentVersionNumber`, `load` fails on anything else) |
| 1 + 4·i | 4 | `SecondaryOffset` for index i, u32 BE, non-decreasing, offset 0 is always `0` |

Count of offsets = (number of relative slots written or backfilled) + 1. A **finalised** chunk
has every relative slot present: `maxRelativeIndex = numRegularBlocks` when the chunk can hold
an EBB (`Chunks/Internal.hs:199-203`), so slots 0..21600 = 21601 slots → 21602 offsets →
file size = 1 + 4·21602 = **86 409 bytes** for every finalised chunk on a 21 600-slot network.
Relative slot i is empty iff `offset[i+1] == offset[i]` (`Primary.hs:180-215`). `readOffsets`
reads at absolute position `1 + 4·slot` (`Primary.hs:200-203`).

### `immutable/NNNNN.secondary` (`secondary.ksy`; `Secondary.hs:60-89, 111-150`)

Fixed 56-byte entries, no header, no version byte:

| Offset | Width | Field | Type |
|---|---|---|---|
| 0 | 8 | `blockOffset` | u64 BE, byte offset of the block in `.chunk` |
| 8 | 2 | `headerOffset` | u16 BE |
| 10 | 2 | `headerSize` | u16 BE |
| 12 | 4 | `checksum` | u32 BE, zlib CRC-32 of the whole block bytes |
| 16 | 32 | `headerHash` | raw hash bytes, no length prefix, no era tag |
| 48 | 8 | `blockOrEBB` | u64 BE; `SlotNo`, or `EpochNo` iff this is entry 0 **and** the primary index marks relative slot 0 filled **and** the chunk can contain an EBB |

The 32 is fixed for every Cardano era: `HashSize ByronBlock = 32`
(`ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Ledger/Block.hs:84`),
`HashSize (ShelleyBlock proto era) = Crypto.HashSize HASH` = 32
(`.../Shelley/Ledger/Block.hs:146-151`), and the HFC uses the head era's size with all eras
constrained equal (`HardFork/Combinator/Block.hs:174-180`). There is no EBB flag in the entry;
see STO-12 correction.

### `immutable/NNNNN.chunk` and `volatile/blocks-N.dat` (`chunkFile.cddl`, `blocksDatFile.cddl`, `node-to-node/blockfetch/block.cddl`)

Bare concatenation of CBOR items (`bytes .cborseq cardanoBlock`). Each item, for the Cardano
block (`ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:155-176, 261-265`):

| Byte | Value | Meaning |
|---|---|---|
| 0 | `0x82` | list of length 2 |
| 1 | `0x00` / `0x01` | Byron EBB / Byron regular block (Byron's own envelope, passed through unchanged, `Byron/Ledger/Serialisation.hs:172-181`) |
| 1 | `0x02` .. `0x08` | Shelley, Allegra, Mary, Alonzo, Babbage, Conway, Dijkstra (`prependTag`) |
| 2.. | | era block |

Consequences confirmed from the code: `headerOffset` is **3 for every Cardano era** (Byron:
1 + 1 + 1 with no HFC shift, `Byron/Ledger/Serialisation.hs:280-291` and `Cardano/Node.hs:220-222`;
Shelley-family: 1 + 2, `Shelley/Ledger/Block.hs:331-340` and `Cardano/Node.hs:225-236`). The
nested context needed to decode a stored header is reconstructed from the first **2 bytes** of
the block, dispatching on byte 1 (`Cardano/Node.hs:205-218`; read path
`ImmutableDB/Impl/Iterator.hs:706-716`).

### `ledger/<slot>[_<suffix>]/` (directory)

Name grammar: `show dsNumber <> maybe "" ("_" <>) dsSuffix`; parse = decimal prefix up to the
first `_`, remainder after the `_` is the suffix (`LedgerDB/Snapshots.hs:299-308, 432-437`).

| File | Content |
|---|---|
| `state` | CBOR `[1, [ledgerState, headerState]]` (`stateFile.cddl`; `Snapshots.hs:461-463`, `Util/Versioned.hs:97-104`). `withOrigin<v> = [] / [v]` (`base.cddl`), which is `encodeMaybe` (`cardano-base/cardano-binary/src/Cardano/Binary/ToCBOR.hs:718-721`). |
| `tables` | (in-memory backend) one file, CBOR from `valuesMKEncoder` (`V2/InMemory.hs:163-167`). No CDDL in tree. |
| `meta` | Aeson JSON object `{"backend":"utxohd-mem"\|"utxohd-lmdb"\|"utxohd-lsm","checksum":<u32 as JSON number>,"tablesCodecVersion":1}` (`Snapshots.hs:212-262`). Key order is not significant. |

`meta.checksum` = `crc32( ascii_decimal(crc_state) ++ ascii_decimal(crc_tables) )`
(`Util/CRC.hs:20-26`, `V2/InMemory.hs:223, 269`), where `crc32` is zlib CRC-32 (see STO-25).

### ChainDB root (`<db>/`)

| Path | Content | Source |
|---|---|---|
| `protocolMagicId` | ASCII decimal of the network magic (mainnet `764824073`) | `ouroboros-consensus-diffusion/.../Node/DbMarker.hs:161-162, 171-173` |
| `clean` | empty file; present ⇒ last shutdown was clean ⇒ `ValidateMostRecentChunk` / `NoValidation` | `.../Node/Recovery.hs:28-29, 76-100` |
| `lock` | empty lock file | `.../Node/DbLock.hs:37-38` |
| `immutable/`, `volatile/`, `ledger/`, `gsm/` | sub-databases | `ChainDB/Impl/Args.hs:206-237` |
| `gsm/CaughtUpMarker` | GSM caught-up marker | `.../Node/GSM.hs:549-550` |

---

## CDDL coverage

The catalogue did not use the specifications. These files pin findings directly:

| Spec | Pins | Notes |
|---|---|---|
| `disk/immutable/primary.ksy` | STO-02 (version byte `0x01`, u4 BE offsets, `repeat: eos`) | Does not pin the repeat-offset-means-empty rule (STO-10) or the offset count; those stay derived. |
| `disk/immutable/secondary.ksy` | STO-03 (field order and widths), STO-05 (`crc` u4 in the entry), STO-13 (`header_hash size: 32`), STO-14 (`header_offset`/`header_size` are `u2`) | Confirms there is no EBB flag byte, which supports the STO-12 correction. |
| `disk/immutable/chunkFile.cddl` + `node-to-node/blockfetch/block.cddl` | STO-05 and STO-16 (pure `.cborseq`, no framing), STO-39 (era tag at byte 1: `byron.block / [2, shelley.block] / … / [8, dijkstra.block]`) | Turns the "no per-block framing" claims from derived into specified. |
| `disk/volatile/blocksDatFile.cddl` | STO-16 | Same rule as the chunk file, by specification. |
| `disk/ledger/stateFile.cddl` | STO-24 (only the version-1 envelope `[1, extLedgerState]`) | The legacy 3-tuple is **absent** from the spec, consistent with the correction that it is dead for node-written data. |
| `cddl/base.cddl` (`withOrigin<v> = [] / [v]`, `maybe<x> = [] / [x]`) | STO-40 | Resolves the UNVERIFIED `encodeMaybe` shape by specification. |
| `disk/ledger/ledgerstate.cddl`, `headerstate.cddl` | STO-40 (live uses of `withOrigin`) | `shelleyLedgerState = [withOrigin<shelleyTip>, …]`, `headerState = [withOrigin<headerStateTip>, …]`. |
| `node-to-node/chainsync/header.cddl` | STO-39's envelope claim, negatively | Shows the `[idx, …]`/`#6.24` shapes are the ChainSync header wire format, not disk. |

Not covered by any in-tree spec: `meta` JSON, the `tables` file, the snapshot directory name
grammar, the primary-index offset-count rule, index/chunk file naming, and the ChainDB root
marker files.

---

## Corrections

### STO-02 (vector precision)
- Claim: vector `01 || 0 || S || 2S || 2S` for "slots 0,1 filled, slot 2 empty".
- Truth: an offset for slot 2 exists only if a later slot is written or the chunk is finalised
  (`Primary.hs:625-655`); and in an EBB-capable chunk relative slot 0 is the EBB slot, not a
  regular block (`Chunks/Layout.hs:74-80, 193-204`).
- Replacement vector: `ChunkSize True 2` (three relative slots), EBB at relative 0, regular
  block at relative 1, relative 2 empty, chunk finalised: bytes
  `01 00000000 00000038 00000070 00000070` (17 bytes; 0x38 = 56 = one entry, 0x70 = 112).

### STO-04 (applies-to is wrong; class over-broad)
- Claim: "only chunks that can contain an EBB (in practice: chunk 0 …) are affected".
- Truth: `simpleChunkInfo` sets `chunkCanContainEBB = True` (`Chunks/Internal.hs:75-76`) and
  `getChunkSize` ignores the chunk number (`Chunks/Internal.hs:167-170`), so **every chunk**
  reserves relative slot 0 and shifts regular blocks by +1, including all post-Byron chunks
  where slot 0 is simply always empty. Every finalised primary index therefore has 21602
  offsets (86 409 bytes) on mainnet; the first regular block of any chunk is at relative slot 1.
- Replacement text for "Applies to": "all node versions; the +1 shift applies to **every**
  chunk of a Cardano ImmutableDB because `simpleChunkInfo` marks all chunks EBB-capable. Byron
  chunks (mainnet 0..207) have an actual EBB at relative slot 0; later chunks leave it empty."
- Class: BYTE-FORMAT only.

### STO-11 (mechanism imprecise; vector off by one)
- Claim: chunk size "hard-wired to … 21,600 slots".
- Truth: the HFC takes the chunk info of its **first era** (`HardFork/Combinator/Node/InitStorage.hs:21-27`);
  Byron derives it from the network's Byron genesis: `simpleChunkInfo . kEpochSlots . Genesis.gdK`
  = `10·k` slots (`ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Node.hs:276-285`).
  Mainnet Byron genesis has `k = 2160` (`cardano-node/configuration/cardano/mainnet-byron-genesis.json:14534`),
  hence 21 600. A network whose Byron genesis has a different `k` has a different chunk size.
- Vector fix: `SlotNo 4492800` → `ChunkNo 208`, **relative slot 1**, not 0 (STO-04 shift).
  Whether a block exists exactly at slot 4492800 on mainnet is not verifiable in-tree.
- Replacement text: "chunk size = 10·k from the network's Byron genesis, fixed for the whole
  DB regardless of later eras' epoch length (mainnet/any k=2160 network: 21 600 slots, 20 chunks
  per Shelley epoch)."

### STO-12 (mechanism misdescribed; vector non-discriminating)
- Claim: a second "EBB-shaped entry" would be "mis-decoded".
- Truth: entries carry no EBB flag (`secondary.ksy`, `Secondary.hs:111-122`). EBB-ness of entry
  0 is decided by the **primary index**: filled relative slot 0 in an EBB-capable chunk
  (`ImmutableDB/Impl/Index/Cache.hs:519-527`). Validation reads entry 0 speculatively as EBB
  and `fixupEBB` flips it back to `Block (SlotNo n)` iff the decoded epoch ≠ chunk number
  (`Validation.hs:401, 547-553`). `readAllEntries` decodes every later entry as a block
  (`Secondary.hs:301-304`).
- Replacement vector: the same 56 bytes with `blockOrEBB = 0x…0000` are interpreted as
  `EpochNo n` when they sit at entry 0 of chunk n with primary offset[1] > offset[0], and as
  `SlotNo` at any other position; a regular block at slot 0 of chunk 0 is the one input the
  `fixupEBB` heuristic cannot distinguish (epoch 0 == chunk 0), which validation resolves by
  rewriting the index from the chunk file.

### STO-13 (wrong description of the HFC hash; width now verified)
- Claim: "OneEraHash wrapper (era tag + inner hash bytes)".
- Truth: `OneEraHash` is a bare `ShortByteString` with a phantom era list; the doc comment says
  explicitly that the hash must not identify the era because the size would have to grow
  (`HardFork/Combinator/AcrossEras.hs:431-437`). Width = 32 for every Cardano era (see Byte
  layouts). Entry stride = 56 bytes, pinned by `secondary.ksy`.
- Replacement vector: "Cardano HFC block: `headerHash` is 32 raw bytes; entry stride 56 bytes.
  VERIFIED against `secondary.ksy` and the three `ConvertRawHash` instances."

### STO-23 (line numbers wrong; deletion guard imprecise)
- Cited `V2/InMemory.hs:158-159` is `implTakeHandleSnapshot`; the legacy check is at
  `V2/InMemory.hs:244-245`. The generic-failure branch is `LedgerDB/API.hs:614-616`; the
  non-deleting branches are `API.hs:606-616` (missing metadata, backend mismatch, legacy).
- Precision: `snapshotTooRecent` runs before `initFromSnapshot` (`API.hs:599-604`), so a legacy
  flat file that is also "too recent" hits `deleteSnapshotIfTemporary`; it survives only
  because that function deletes via `doesDirectoryExist`/`removeDirectoryRecursive`
  (`Snapshots.hs:324-329`) and a flat file is not a directory. The `DeletedSnapshot` trace is
  still emitted in that case. State the protection as "flat files are never removed by any
  path" rather than "the legacy branch skips deletion".

### STO-24 (legacy branch unreachable; severity too high)
- Claim: needed to read "snapshots taken by very old node versions".
- Truth: `decodeLBackwardsCompatible` (`Snapshots.hs:480-507`) is only reached via
  `readExtLedgerState` on `<dir>/state` (`Snapshots.hs:377-392`, `V2/InMemory.hs:258`). Every
  pre-directory snapshot is a flat file and is rejected by `InMemory.hs:244-245` before that
  read. No node ever wrote a directory snapshot with the pre-versioning 3-tuple. The branch is
  dead for real data; `stateFile.cddl` does not include it.
- Replacement: keep the `[1, extLedgerState]` envelope (BYTE-FORMAT, pinned by CDDL); mark the
  3-tuple decoder as "unreachable for node-written snapshots; a reimplementation need not
  implement it". Severity COSMETIC for that half.

### STO-27 (release attribution misleading; vector imprecise; path wrong)
- Claim: "This checkout is ouroboros-consensus 4.0.0.0" with the new policy.
- Truth: commit `4c27a8a4f` (author 2026-08-07, committed 2026-08-14) is an ancestor of HEAD
  but is **not** contained in any release tag (`git tag --contains` empty;
  `git merge-base --is-ancestor 4c27a8a4f release-ouroboros-consensus-4.0.0.0` exits 1). The
  4.0.0.0 tag's `Snapshots.hs:645-646` still reads `sfaInterval = unsafeNonZero 432_000`,
  `sfaOffset = 388_800`. So **every released consensus ≤ 4.0.0.0 has the old policy**; the new
  policy is unreleased at this commit. Which release first ships it cannot be verified offline
  (cardano-node master pins `^>= 4.1`, `cardano-node/cardano-node.cabal:179`).
- Path: the changelog fragment is `changelog.d/20260807_165141_javier.sagredo_mithril_snapshot_policy_40k.md`
  at the repo root, not under `ouroboros-consensus/`.
- Vector: the selector snapshots the last immutable slot **strictly before** each grid point
  (`candidateSlot < offset + n·interval <= nextSlot`, `Snapshots.hs:724-735`), so the snapshot
  directory is named after that block's slot, not after `86400·n`. Replacement: "new policy: for
  each n, the directory is `<s>` where s is the greatest immutable slot with s < 86400·n; old
  policy: s < 388800 + 432000·n". Operators may override interval/offset/count/rate limit via
  `LedgerDB.{SnapshotInterval,SlotOffset,NumOfDiskSnapshots,RateLimit}` and the deprecated
  top-level `SnapshotInterval` (`cardano-node/src/Cardano/Node/Configuration/POM.hs:489-527`).

### STO-31 (line numbers)
- `V2/InMemory.hs:163-166` → `249-253`. Everything else confirmed; JSON keys and enum strings
  match `Snapshots.hs:212-262`.

### STO-35 (wrong doc citation)
- `consensus_configuration.md:315-323` is the Genesis table (`gcfEnableLoP`, `gcfEnableCSJ`,
  …), not Peras. The only Peras mention is `rnFeatureFlags` at line 56. Replace the citation.

### STO-40 (UNVERIFIED resolved; scope claim too narrow)
- `encodeMaybe`: `Nothing → encodeListLen 0` (`0x80`), `Just x → encodeListLen 1 <> x`
  (`0x81 …`); `decodeMaybe` accepts exactly lengths 0 and 1
  (`cardano-base/cardano-binary/src/Cardano/Binary/ToCBOR.hs:718-721`, `FromCBOR.hs:421-429`);
  `Util/CBOR.hs:344-348` wraps these. Pinned by `base.cddl` `withOrigin<v> = [] / [v]`.
- The claim that the only on-disk `WithOrigin` encoding is the dead legacy field is wrong:
  the **live** `state` file encodes `withOrigin<shelleyTip>` and `withOrigin<headerStateTip>`
  (`ledgerstate.cddl`, `headerstate.cddl`). Promote from "Partially UNVERIFIED" to VERIFIED and
  reword the scope sentence.

### Sub-claims that remain UNVERIFIABLE offline
- STO-11: Byron `k` (and thus chunk size) of preview/preprod; only the mainnet genesis is in
  the cardano-node tree.
- STO-27: the first released consensus/cardano-node version carrying the new policy.
- STO-36: the content of `HandlingBlocksFromTheFuture.md` (confirmed absent from the checkout).

---

## Refutations

### STO-39 — "CBOR-in-CBOR envelope for multi-era (HFC) blocks vs bare bytes, a different CBOR on disk"
- Proof that nothing of the envelope is on disk: both DBs store only `encodeDisk ccfg blk`
  (`ImmutableDB/Impl.hs:567-570`, VolatileDB `putBlock` via `Parser.hs:53-72`), and
  `GetRawHeader` is a `pread` of `headerSize` bytes at `blockOffset + headerOffset`
  (`VolatileDB/Impl.hs:303-306`, `ImmutableDB/Impl/Iterator.hs:694-703`). The `SerialisedHeader`
  value is assembled in memory from `GetNestedCtxt` + `GetRawHeader`
  (`ChainDB/API.hs:670-674`).
- Proof that the axis is wrong: the `[depIx, #6.24(bytes)]` form is Byron's NtN encoding
  (`ByronNodeToNodeVersion2 -> encodeDisk ccfg`, `Byron/Node/Serialisation.hs:112-130`;
  `encodeDiskDepIx` = `[[0|1, size], …]` at `:215-227`); the bare `#6.24(bytes)` form is the
  Shelley-family NtN encoding (`Shelley/Node/Serialisation.hs:172-173`). The HFC adds
  `[eraIdx, …]` on top (`HardFork/Combinator/Serialisation/SerialiseNodeToNode.hs:145-148`).
  This is exactly `node-to-node/chainsync/header.cddl` (`byronHeader = [[0|1, word32],
  #6.24(…)]`, `serialisedShelleyHeader = #6.24(…)`, wrapped in `ns8`). It belongs in the
  network catalogue.
- What survives (BYTE-FORMAT, on disk): the `headerOffset`/`headerSize` byte range, with the
  Cardano facts in Byte layouts (offset 3 for every era; 2-byte prefix, tag at byte 1).

---

## Severity re-grades

| ID | Current | Correct | Why |
|---|---|---|---|
| STO-02, 03, 04, 11, 12, 16 | CONSENSUS-CRITICAL | INTEROP | A wrong index/chunk format cannot make the node disagree on the chain; it makes the DB unreadable. |
| STO-07, 09 | CONSENSUS-CRITICAL | VALIDITY | Local recovery envelope; no chain-disagreement path. |
| STO-17 | CONSENSUS-CRITICAL | COSMETIC | GC granularity of a cache. |
| STO-25 | CONSENSUS-CRITICAL | INTEROP | Snapshot cross-compatibility (incl. Mithril); not consensus. |
| STO-32, 33, 34 | CONSENSUS-CRITICAL | VALIDITY | Local bookkeeping; STO-33's EBB carve-out affects recovery, not agreement. |
| STO-39 | CONSENSUS-CRITICAL | INTEROP | Header extraction correctness. |
| STO-24 | INTEROP | COSMETIC (legacy half) | Dead branch, see Corrections. |
| STO-14 | VALIDITY | INTEROP | It is a byte-width rule. |
| STO-15 | COSMETIC | INTEROP | Wrong naming makes a real node's `volatile/` unreadable (`parseFd`, `VolatileDB/Impl/Util.hs:62-74`). |

---

## Duplicates

No exact duplicates. Overlapping groups, with the suggested keeper:

1. STO-07 / STO-08 / STO-09 are three facets of `validateChunk` (`Validation.hs:351-500`).
   Keep STO-09 as the parent and fold 07 (policy choice) and 08 (index rewrite) into it.
2. STO-05 / STO-06 both describe where the CRC lives and when it is checked. Keep STO-05; move
   the header-read exception into it as a sentence.
3. STO-04 / STO-12 both state "EBB is relative slot 0, only one per chunk". Keep STO-04 with the
   STO-12 correction (EBB-ness comes from the primary index).
4. STO-17 / STO-18 (unit of GC is the file; current file excluded). Keep STO-17, add one line.
5. STO-23 / STO-26 / STO-30 all hinge on `deleteSnapshotIfTemporary`. Keep STO-30 as the rule
   ("only unsuffixed directories are ever deleted") and reference it from 23 and 26.

STO-06's `readHeader` snippet is repeated verbatim in STO-39; cite once.

---

## Vector quality

| ID | Problem | Improved vector |
|---|---|---|
| STO-02 | Needs finalisation to have four offsets; slot 0 is the EBB slot | See STO-02 correction: 17-byte file `01 00000000 00000038 00000070 00000070`. |
| STO-03 | States only the total size | Give offsets: bytes 0-7 blockOffset, 8-9 headerOffset (= `0003` for every Cardano block), 10-11 headerSize, 12-15 CRC, 16-47 hash, 48-55 slot/epoch. For mainnet `00000.secondary` entry 0 (genesis EBB): bytes 0-7 = `00 00 00 00 00 00 00 00`, 8-9 = `00 03`, 48-55 = `00 00 00 00 00 00 00 00` (epoch 0). |
| STO-04 | Correct but under-specified | Add: every finalised `.primary` is 86 409 bytes; the first regular block of chunk n is at relative slot 1 and the entry for `SlotNo 21600·n` starts at secondary byte `56·(1 if EBB present else 0)`. |
| STO-11 | Relative slot wrong | `SlotNo 4492800` → chunk 208, relative slot 1; `.primary` byte position `1 + 4·1 = 5`. |
| STO-12 | Non-discriminating (identical bytes either way) | Use the primary-index-driven interpretation vector from the STO-12 correction. |
| STO-13 | UNVERIFIED | Now verified: 32 bytes, stride 56 (`secondary.ksy`). |
| STO-25 | Marked pending on the CRC variant | Variant settled (below). All four digests in `conformance/vectors/storage/STO-25.json` reproduce with zlib CRC-32: `crc32("3054198962596069104") = 2516804925`, `crc32("1234") = 2615402659`, BE distractor 2824484003, LE distractor 2256707051. The catalogue's own example `crc32("667") = 3993400394`. Promote the JSON to VERIFIED. |
| STO-27 | Grid slots stated as snapshot names | Use "greatest immutable slot < 86400·n" (correction above). |
| STO-31 | Fine | Add that `checksum` is a JSON number, not a string, and `tablesCodecVersion` must be exactly `1` (`Snapshots.hs:218-221`). |
| STO-39 | Vector describes a wire format | Replace with: block bytes `82 01 83 …` (Byron regular) / `82 00 83 …` (Byron EBB) / `82 06 …` (Babbage): headerOffset = 3 in all cases; nested context from bytes 0-1; decode with `decodeDiskDep` for that context. |
| STO-40 | UNVERIFIED | `Origin` = `80`; `NotOrigin (RealPoint s h)` = `81` followed by the point encoding. |

CRC variant, settled by source: `fs-api/src/System/FS/CRC.hs:24, 39-46` —
`import qualified Data.Digest.CRC32 as Digest`, `computeCRC = coerce Digest.crc32`,
`updateCRC = coerce (flip Digest.crc32Update)`, `initCRC = crc32 []` (= 0). The compiled
interface in `/nix/store/4pa6n9827c207z75vs7pl5qac1dl73qv-fs-api-lib-fs-api-0.4.0.0/.../System/FS/CRC.hi`
references only `Data.Digest.CRC32` (not the package's `CRC32C` module), and `digest-0.0.2.1`'s
package.conf declares `extra-libraries: z`. `Data.Digest.CRC32` is the zlib `crc32()` binding:
reflected polynomial `0xEDB88320`, init `0xFFFFFFFF`, final xor `0xFFFFFFFF` — identical to
Python `zlib.crc32`. Residual: the `digest` source itself is not in the local cache; the
identification rests on its module name, its zlib linkage, and the four vector digests
reproducing.

---

## Missing golden data

Every path listed under "Existing golden data" exists (`ls` checked), except:

- `docs/website/contents/for-developers/HandlingBlocksFromTheFuture.md` (STO-36) — absent, as
  the finding itself notes.
- `ouroboros-consensus/changelog.d/…mithril…` (STO-27) — wrong directory; the fragment is at
  `changelog.d/20260807_165141_javier.sagredo_mithril_snapshot_policy_40k.md` (repo root).
- `ouroboros-consensus/ouroboros-consensus.cabal` — implied by the version claim; the file is
  `ouroboros-consensus.cabal` at the repo root.
- `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/V1.hs`
  (STO-31 says it is absent) — confirmed absent.

No checked-in binary fixture exists for any of the ImmutableDB/VolatileDB/LedgerDB formats;
the Kaitai/CDDL files are the only in-tree specifications.

---

## Gaps

| Gap | Where | Risk |
|---|---|---|
| ChainDB root marker files: `protocolMagicId` (ASCII decimal magic), `clean`, `lock`, `gsm/CaughtUpMarker`; and the sub-directory names `immutable/`, `volatile/`, `ledger/`, `gsm/` | `Node/DbMarker.hs:161-173`, `Node/Recovery.hs:28-29`, `Node/DbLock.hs:37-38`, `Node/GSM.hs:549-550`, `ChainDB/Impl/Args.hs:206-237` | A reimplementation opening a real node's DB dir must check/write the magic marker (mismatch is a hard error, `DbMarker.hs:49-62, 94-149`) and must understand `clean` to pick the validation policy. BYTE-FORMAT. |
| VolatileDB has its own validation policy: `NoValidation` by default, `ValidateAll` after an unclean shutdown; with `NoValidation` block integrity is not checked at open | `VolatileDB/Impl.hs:186-188`, `VolatileDB/Impl/Parser.hs:86-100`, `ChainDB/Impl/Args.hs:157-166` | The catalogue's STO-07/08/09 cover only the ImmutableDB policy. INTERNAL, but a reimplementation must at least tolerate a truncated last item in `blocks-N.dat`. |
| Snapshot directory name grammar (`<decimal>[_<suffix>]`, parse on first `_`, non-numeric prefix ignored) | `Snapshots.hs:299-308, 432-437` | BYTE-FORMAT: a reimplementation that names snapshots differently is invisible to a real node and vice versa. Only implied by STO-30. |
| The `tables` file format for the in-memory backend (`valuesMKEncoder`), and the `checksum` file path still defined (`snapshotToChecksumPath`, `Snapshots.hs:440-441`) but unused in this tree | `V2/InMemory.hs:163-167`, `Util/CRC.hs:33-45` | The `tables` encoding is half of the checksum input (STO-25) and has no CDDL; without it a reimplementation cannot produce a loadable snapshot. |
| Cardano `headerOffset = 3` for all eras and the 2-byte nested-context prefix | `Cardano/Node.hs:205-236`, `Byron/Ledger/Serialisation.hs:280-291`, `Shelley/Ledger/Block.hs:331-340` | Concrete on-disk facts the catalogue never states; needed to fill `.secondary` entries byte-exactly. |
| `ValidateMostRecentChunk` walks **backwards** to earlier chunks only while chunks are empty/unusable and removes later files as it goes | `Validation.hs:271-303` | STO-07 mentions this in passing; the removal side effect (`removeFilesStartingFrom`) is not stated. |
| The default-policy selection in the node: clean marker present ⇒ `ValidateMostRecentChunk` + `NoValidation`; absent or `--validate-db` ⇒ `ensureValidateAll` | `ouroboros-consensus-diffusion/.../Node.hs:482, 514-520`, `cardano-node/src/Cardano/Node/Run.hs:493` | STO-07 cites only the docs table for the default. |
| Duplicate-in-same-file rejection at `putBlock` (`BlockAlreadyHere` via `currentRevMap`) is asserted by STO-19 but not cited | `VolatileDB/Impl.hs:391-394` | Minor; adds the missing citation. |
