# Storage layer conformance findings (ChainDB / ImmutableDB / VolatileDB / LedgerDB)

Scope: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/**`
at commit `0ce94ef215312633d44d049ea1a7e30eb4b3deb6` (136 commits past the
`release-ouroboros-consensus-4.0.0.0` tag — the cabal `version:` line still says `4.0.0.0`,
which is the *last released* number and not this tree; see Review status below). Checked out
2026-09-03. All `repo/path:LINE` citations below are relative to
`/Users/angerman/Projects/iohk/ouroboros-consensus/` unless stated otherwise. A number of findings
cite files outside the `Storage/` tree — `Peras/Weight.hs`, `MiniProtocol/.../InFutureCheck.hs`,
`Util/CBOR.hs`, `Util/Versioned.hs`, `Ledger/Tables.hs`, the era instances in
`ouroboros-consensus-cardano`, the node startup path in `ouroboros-consensus-diffusion`, and (for
`k` and the operator-facing knobs) `cardano-node` — because the Storage code directly imports and
depends on them in a way that changes on-disk or observable behaviour; each such case is flagged
explicitly.

## Review status (read this first)

Every finding below carries a `**Verified**` bullet recording the outcome of the adversarial
review of 2026-09-03 (`conformance/reviews/review-11-storage.md`), which re-derived every
claim from the source at `ouroboros-consensus` `0ce94ef21` and `cardano-node` master
`a38eac60b`: **40 findings reviewed — 29 CONFIRMED, 10 CORRECTED (STO-04, 11, 12, 13, 23,
24, 27, 31, 35, 40), 1 REFUTED (STO-39's headline claim)** — plus four new findings
(STO-41 … STO-44) added from its gap analysis.

Two pieces of context the original pass got wrong, which matter throughout:

- The checkout is **136 commits past** the `release-ouroboros-consensus-4.0.0.0` tag
  (`710fc31ca`, 2026-07-30). The `version: 4.0.0.0` line in `ouroboros-consensus.cabal` is
  the *last released* number, not evidence that HEAD equals that release, and
  `cardano-node/cardano-node.cabal:179` pins `ouroboros-consensus ^>= 4.1` — cardano-node
  master already targets a newer consensus than this checkout. This is load-bearing for
  STO-27, and any statement of the form "this checkout is 4.0.0.0, therefore release X
  behaves like this" is unsound.
- The on-disk specifications under `ouroboros-consensus-cardano/cddl/disk/**` (two Kaitai
  `.ksy` files, four `.cddl` files) exist and were not used by the original pass. They are
  now cited on the findings they pin; see the next section.

### What `Compatibility class` means here

The review re-audited every `Compatibility class` bullet against one rule and found **18
wrong**. The rule, stated once here so it is not re-litigated per finding:

| Class | Test |
|---|---|
| BYTE-FORMAT | Bytes, or file/directory names, on disk that a second implementation must read or write to interoperate. |
| OBSERVABLE-BEHAVIOUR | **Visible from outside the process**: to peers over the node-to-node/node-to-client protocols, to Mithril, or to any consumer of the database directory. |
| INTERNAL | A local policy a second implementation is free to change. |

Decisively: **visible in a trace, in disk usage, or through the in-process ChainDB API is
NOT observable** under this rule. The asymmetry is worth stating, because both errors cost:
a finding wrongly marked OBSERVABLE-BEHAVIOUR invites a reimplementer to spend effort
reproducing an arbitrary local choice, while one wrongly marked INTERNAL invites a database
no other tool can read.

Applied here: sixteen findings (STO-06, 07, 08, 09, 17, 18, 19, 20, 21, 22, 26, 29, 32, 33,
34, 38) were demoted to INTERNAL, and STO-30's retention rule with them; STO-24 and STO-39
were split, each having been right for one half and wrong for the other; and STO-04 and
STO-11 were narrowed from "BYTE-FORMAT and OBSERVABLE-BEHAVIOUR" to BYTE-FORMAT alone.

## Findings pinned by a committed specification

`ouroboros-consensus-cardano/cddl/` carries in-tree specifications of the on-disk formats.
Where one covers a finding, the claim is **specified**, not merely derived from the Haskell,
and the finding carries a `**Specified by**` bullet. There is no checked-in binary fixture
for any storage format anywhere in the tree; these files are the only in-tree ground truth.

| Specification | Pins |
|---|---|
| `cddl/disk/immutable/primary.ksy` | STO-02 — version byte `valid: 0x01`, `u4` big-endian offsets, `repeat: eos`. Does **not** pin the "repeated offset means empty" rule (STO-10) or the offset count; those stay derived. |
| `cddl/disk/immutable/secondary.ksy` | STO-03 (field order and widths), STO-05 (`crc` is a `u4` inside the entry), STO-13 (`header_hash size: 32`), STO-14 (`header_offset`/`header_size` are `u2`). It also confirms there is no EBB flag byte — see STO-12. |
| `cddl/disk/immutable/chunkFile.cddl` with `cddl/node-to-node/blockfetch/block.cddl` | STO-05 and STO-16 (`chunkFile = bytes .cborseq block.cardanoBlock` — no framing at all), STO-39 (the on-disk era tag: `byron.block / [2, shelley.block] / … / [8, dijkstra.block]`). |
| `cddl/disk/volatile/blocksDatFile.cddl` | STO-16 — the same rule as the chunk file, by specification rather than by inference. |
| `cddl/disk/ledger/stateFile.cddl` | STO-24 — and *only* the version-1 envelope `[1, extLedgerState]`; the legacy 3-tuple is absent from the specification. |
| `cddl/base.cddl` (`withOrigin<v> = [] / [v]`, `maybe<x> = [] / [x]`) | STO-40 — resolves the previously UNVERIFIED `encodeMaybe` shape. |
| `cddl/disk/ledger/ledgerstate.cddl`, `cddl/disk/ledger/headerstate.cddl` | STO-40 — the *live* uses of `withOrigin` in the current `state` file. |
| `cddl/node-to-node/chainsync/header.cddl` | STO-39, negatively: it shows the `[idx, …]` / `#6.24(…)` shapes are the ChainSync **wire** format, not any disk format. |

Not covered by any in-tree specification, and therefore still resting on the Haskell alone:
the `meta` JSON (STO-31), the `tables` file (STO-44), the snapshot directory-name grammar
(STO-43), the primary-index offset-count rule (STO-02/STO-10), the index and chunk file
naming (STO-01/STO-15), and the ChainDB root marker files (STO-41).

---

### STO-01: Chunk/index file naming is a 5-digit zero-padded decimal, unbounded above 99999
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the chunk/index filenames are the directory listing `db-analyser` and every other consumer of a real node's `immutable/` walks, so the padding rule is fixed for interoperability, not for consensus.
- **Compatibility class**: BYTE-FORMAT (must match on disk — a reimplementation must produce/read the same directory listing)
- **Applies to**: all node versions (format stable since the ImmutableDB rewrite)
- **Behaviour**: For chunk number `n`, the three files are named `<n zero-padded to 5 digits>.chunk`, `.primary`, `.secondary`, e.g. `00000.chunk`, `00008.secondary`. Padding uses `Data.Text.justifyRight 5 '0'`, which only pads up to width 5 — chunk numbers ≥ 100000 simply produce a longer (unpadded-beyond-5) string, they are not truncated or renumbered.
- **Naive-implementation trap**: Assuming a fixed-width field (e.g. always exactly 5 digits, or using `printf "%05d"` in a language whose formatter errors/truncates on overflow) rather than "pad to *at least* 5". Also assuming VolatileDB uses the same padding scheme (it does not — see STO-16).
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Impl/Util.hs:66-69`
  ```haskell
  renderFile :: Text -> ChunkNo -> FsPath
  renderFile fileType (ChunkNo chunk) = fsPathFromList [name]
   where
    name = T.justifyRight 5 '0' (T.pack (show chunk)) <> "." <> fileType
  ```
- **Consequence if wrong**: cannot read existing DB (file not found), or diverges once chunk numbers exceed 5 digits (only relevant to a very long-lived chain, but still a literal byte-for-byte requirement).
- **Test vector**: `ChunkNo 8` → path `00008.chunk`/`00008.primary`/`00008.secondary`. `ChunkNo 123456` → `123456.chunk` (6 digits, not truncated). Ground truth: run `db-analyser` or inspect any real `immutable/` directory.
- **Existing golden data**: `ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/ImmutableDB/Primary.hs` (primary-index tests reference the naming indirectly via `Index.Primary`); no literal golden file bytes found in-tree.

---

### STO-02: Primary index (`.primary`) file format: 1-byte version + `Word32BE` offsets, first offset always 0
- **Severity**: INTEROP (re-graded on 2026-09-03 per the review and the severity rule in conformance/README.md: a storage-format error means the node cannot read its own database, or one another tool wrote — a local or interop failure, not a chain divergence.)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the `.primary` byte layout is read by any other tool that opens a real node's ImmutableDB, so it is interoperability-fixed even though no verdict depends on it.
- **Compatibility class**: BYTE-FORMAT
- **Specified by**: `ouroboros-consensus/ouroboros-consensus-cardano/cddl/disk/immutable/primary.ksy` — `current_version: u1, valid: 0x01` then `secondary_offsets: u4, repeat: eos`, `endian: be`. The specification does **not** pin the "repeated offset means empty slot" rule (STO-10) or the number of offsets; both remain derived from the Haskell.
- **Applies to**: all node versions (`currentVersionNumber = 1`, unchanged since introduction)
- **Behaviour**: The file is `Word8` version number (`1`) followed by a flat sequence of `Word32` big-endian `SecondaryOffset` values, one per relative slot plus one extra leading `0`. Entry `i` and `i+1` bracket the byte range of the secondary-index entry for relative slot `i-1`; equal consecutive offsets mean "empty slot". The very first offset in the file is always `0` (smart constructor `mk` rejects any other value).
- **Naive-implementation trap**: Treating this as one offset per *filled* slot (sparse) rather than one entry per slot *including* empty ones (dense, with repeated offsets marking gaps) — the file must have exactly `numSlots + 1` `Word32` entries after the version byte, backfilled for every unwritten slot in between (see STO-10).
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Impl/Index/Primary.hs:84-95, 128-156, 154-156`
  ```haskell
  getSecondaryOffset :: Get SecondaryOffset
  getSecondaryOffset = Get.getWord32be
  ...
  mk :: ChunkNo -> [SecondaryOffset] -> Maybe PrimaryIndex
  mk chunk offsets@(0 : _)
    | and $ zipWith (<=) offsets (drop 1 offsets) =
        Just $ MkPrimaryIndex chunk $ V.fromList offsets
  mk _ _ = Nothing
  ...
  currentVersionNumber :: Word8
  currentVersionNumber = 1
  ```
- **Consequence if wrong**: `data corruption` detected on read (offsets non-monotonic or wrong length) or silently wrong block-offset lookups (serves wrong/garbage block bytes).
- **Test vector**: `ChunkSize True 2` (three relative slots), EBB at relative slot 0, one regular block at relative slot 1, relative slot 2 empty, chunk **finalised**. Entries are 56 bytes each (STO-03/STO-13), so the file is 17 bytes: `01 00000000 00000038 00000070 00000070` — version, then offsets `0, 56, 112, 112` (`0x38 = 56`, `0x70 = 112`). Two preconditions the original vector omitted: an offset for a *trailing* empty slot exists only once a later slot is written or the chunk is finalised (`ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Impl/Index/Primary.hs:625-655`), and in an EBB-capable chunk relative slot 0 is the EBB slot, not a regular block (`ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Chunks/Layout.hs:74-80, 193-204`). Since **every** chunk of a Cardano ImmutableDB is EBB-capable (STO-04), every finalised mainnet `.primary` is exactly `1 + 4·21602 = 86409` bytes. Ground truth: write a tiny synthetic DB with `db-analyser --db <dir> store-ledger-stats` or inspect via the `Test.Ouroboros.Storage.ImmutableDB.Primary` test suite.
- **Existing golden data**: `ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/ImmutableDB/Primary.hs` (round-trip `write`/`load` property tests, not fixed golden bytes).

---

### STO-03: Secondary index (`.secondary`) entry byte layout
- **Severity**: INTEROP (re-graded on 2026-09-03 per the review and the severity rule in conformance/README.md: a storage-format error means the node cannot read its own database, or one another tool wrote — a local or interop failure, not a chain divergence.)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the 56-byte secondary entry is on-disk format another implementation must parse; widening or reordering a field makes the directory unreadable to the real node.
- **Compatibility class**: BYTE-FORMAT
- **Specified by**: `ouroboros-consensus/ouroboros-consensus-cardano/cddl/disk/immutable/secondary.ksy` — `entry` is `block_offset u8, header_offset u2, header_size u2, crc u4, header_hash size: 32, block_or_ebb u8`, big-endian, `repeat: eos`, with no file header and no version byte. Field order and every width are therefore specified, not inferred.
- **Applies to**: all node versions
- **Behaviour**: Each entry is, in order: `blockOffset :: Word64BE` (offset of the block in the `.chunk` file), `headerOffset :: Word16BE`, `headerSize :: Word16BE`, `checksum :: Word32BE` (CRC-32 of the raw block bytes, see STO-05), `headerHash :: <ConvertRawHash-defined width>`, `blockOrEBB :: Word64BE` (interpreted as `SlotNo` if the entry is not an EBB, `EpochNo` if it is — see STO-04). Total per-entry size = `8+2+2+4+hashSize+8` bytes, asserted at runtime via `entrySize`.
- **Naive-implementation trap**: Assuming `headerHash` is a fixed 32 bytes for all block types — its width is determined by the block's `ConvertRawHash` instance (defined outside `Storage/`, e.g. per-era in `ouroboros-consensus-cardano`), not by this module. Getting it wrong desyncs every subsequent field in every entry after the first.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Impl/Index/Secondary.hs:60-146`
  ```haskell
  newtype BlockOffset = BlockOffset {unBlockOffset :: Word64}
  ...
  getEntry isEBB = do
    blockOffset <- get           -- Word64BE
    headerOffset <- get          -- Word16BE
    headerSize <- get            -- Word16BE
    checksum <- CRC <$> Get.getWord32be
    headerHash <- getHash pb     -- width = ConvertRawHash blk
    blockOrEBB <- getBlockOrEBB isEBB   -- Word64BE
    return Entry{..}
  ```
- **Consequence if wrong**: cannot read existing DB; every entry after a hash-width mismatch is garbage, corrupting block offsets/sizes/checksums for the whole chunk.
- **Test vector**: Every Cardano entry is exactly `8+2+2+4+32+8 = 56` bytes (STO-13 settles the 32). Within one entry: bytes 0-7 `blockOffset`, 8-9 `headerOffset` (= `00 03` for **every** Cardano block, see STO-39), 10-11 `headerSize`, 12-15 CRC, 16-47 hash, 48-55 slot-or-epoch. For mainnet `00000.secondary` entry 0 (the genesis EBB): bytes 0-7 = `00 00 00 00 00 00 00 00`, bytes 8-9 = `00 03`, bytes 48-55 = `00 00 00 00 00 00 00 00` (`EpochNo 0`). Ground truth: `entrySize` assertion in the same file, `secondary.ksy`, or a hex dump of any real `.secondary` file.
- **Existing golden data**: `ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/ImmutableDB/Primary.hs` and the `ChunkFileError`/parser tests exercise entries but no fixed golden byte file was found in-tree.

---

### STO-04: EBB occupies `RelativeSlot 0`; every regular block's relative slot is shifted by +1 within an EBB-capable chunk
- **Severity**: INTEROP (re-graded on 2026-09-03 per the review and the severity rule in conformance/README.md: a storage-format error means the node cannot read its own database, or one another tool wrote — a local or interop failure, not a chain divergence.)
- **Verified**: CORRECTED by review 2026-09-03 — the shift applies to **every** chunk, not only chunks that hold an actual EBB, because `simpleChunkInfo` marks all chunks EBB-capable; the class is BYTE-FORMAT only
- **Deviation**: MUST-INHERIT — the +1 EBB shift determines every primary/secondary index position in a real node's database, so the slot mapping is interoperability-fixed.
- **Compatibility class**: BYTE-FORMAT
- **Applies to**: all node versions; the +1 shift applies to **every** chunk of a Cardano ImmutableDB, because `simpleChunkInfo` marks all chunks EBB-capable (`simpleChunkInfo (EpochSize sz) = UniformChunkSize (ChunkSize True sz)`) and `getChunkSize` ignores the chunk number. Byron chunks (mainnet 0..207) have an actual EBB at relative slot 0; every later chunk reserves relative slot 0 and leaves it empty. The original claim that "only chunk 0 is affected" was wrong and changes every file offset that follows from it.
- **Behaviour**: `chunkCanContainEBB` chunks reserve relative slot 0 for an EBB, and for Cardano that is all of them. `chunkSlotForRegularBlock` computes `withinChunk = slot mod numRegularBlocks` and then uses relative index `withinChunk + 1` (not `withinChunk`) whenever the chunk supports an EBB. The reverse mapping `chunkSlotToSlot` subtracts 1 back off for any non-zero relative index in an EBB-capable chunk. An EBB and the regular block immediately after it therefore *share the same `SlotNo`* but occupy different `RelativeSlot`s (0 vs 1) and different primary/secondary-index entries.
- **Naive-implementation trap**: Computing `RelativeSlot = SlotNo mod chunkSize` directly (ignoring the EBB reservation). This is off by one for **every** chunk of a real Cardano DB, not just for the Byron ones — it will read/write the wrong secondary-index entry for every regular block in the database. The second form of the trap is assuming a post-Byron chunk has one fewer relative slot because it can never hold an EBB: it still has `numRegularBlocks + 1` of them, with index 0 permanently empty.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Chunks/Internal.hs:75-76` (`simpleChunkInfo (EpochSize sz) = UniformChunkSize (ChunkSize True sz)` — the `True` is `chunkCanContainEBB`), `Chunks/Internal.hs:167-170` (`getChunkSize chunkInfo _chunk` discards the chunk number) and `Chunks/Internal.hs:199-203` (`maxRelativeIndex ChunkSize{..} | chunkCanContainEBB = numRegularBlocks`), plus `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Chunks/Layout.hs:192-262` and the module-level diagram in `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Impl.hs:27-34`:
  ```
  > Chunks:         <──────── 0 ────────> <────── 1 ──────>
  > chunk size:               4                   3
  > 'RelativeSlot':   0   1   2   3   4     0   1   2   3
  > 'SlotNo':        EBB  0   1   2   3    EBB  4   5   6
  ```
  ```haskell
  chunkSlotForRegularBlock (UniformChunkSize sz@ChunkSize{..}) (SlotNo slot) =
    UnsafeChunkSlot { chunkIndex = ChunkNo chunk
                     , chunkRelative = RelativeSlot (ChunkNo chunk) sz $
                         if chunkCanContainEBB then withinChunk + 1 else withinChunk }
   where (chunk, withinChunk) = slot `divMod` numRegularBlocks
  ```
  Append ordering enforces EBB-before-regular-at-same-slot via `CompareTip`'s `Ord` instance: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/API.hs:316-334` (`compareIsEBB IsEBB IsNotEBB = LT`).
- **Consequence if wrong**: wrong block served for a `SlotNo` query in an EBB chunk, corrupted primary/secondary index once cross-checked at startup validation, or `AppendBlockNotNewerThanTipError` thrown if append ordering is violated.
- **Test vector**: Chunk 0, `numRegularBlocks=21600`, EBB present. Regular block for `SlotNo 0` → `RelativeSlot 1`; the genesis EBB → `RelativeSlot 0`; both entries have `blockOrEBB` encoding `SlotNo 0`/`EpochNo 0` respectively (see STO-03), i.e. they compare equal on slot but the EBB sorts first. Because the reservation is universal: every finalised mainnet `.primary` file is `1 + 4·21602 = 86409` bytes regardless of era; the first regular block of chunk `n` is at relative slot **1**, not 0; and the secondary entry for `SlotNo 21600·n` starts at byte `56·(1 if an EBB is present in that chunk else 0)`. Ground truth: any real mainnet `00000.secondary` (Byron era) has exactly this pattern for the genesis EBB, and any post-Byron `.primary` has `offset[1] == offset[0] == 0`.
- **Existing golden data**: NONE found as a checked-in binary fixture; `ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/ImmutableDB/Model.hs` encodes the same rules in its model (`InSlotEBB`/`InSlotBlock`/`InSlotBoth`, `CompareTip`).

---

### STO-05: CRC-32 checksum lives only in the secondary index, never inline in the `.chunk` file
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — where the CRC lives is part of the on-disk contract `db-analyser` and `snapshot-converter` depend on; a Bean-invented inline checksum produces chunk files no other tool reads.
- **Compatibility class**: BYTE-FORMAT
- **Specified by**: `ouroboros-consensus/ouroboros-consensus-cardano/cddl/disk/immutable/chunkFile.cddl` — `chunkFile = bytes .cborseq block.cardanoBlock`, i.e. a bare CBOR sequence with no framing and no inline checksum, and `cddl/disk/immutable/secondary.ksy`, which places the `crc u4` inside the index entry. The CRC-32 variant itself is settled under STO-25: zlib CRC-32 (reflected polynomial `0xEDB88320`, init and final xor `0xFFFFFFFF`).
- **Applies to**: all node versions
- **Behaviour**: The chunk file is a bare concatenation of block CBOR bytes — nothing else, no length prefixes, no per-block checksums, no padding for empty slots. The CRC-32 (`Data.Digest.CRC32`, standard IEEE/zlib polynomial, via the `fs-api` package's `System.FS.CRC.computeCRC`) of each block's raw bytes is computed once when the block is written or parsed, and stored **only** in that block's secondary-index entry (STO-03, offset +12..+16 within the entry). Reading a block via `GetBlock`/`GetVerifiedBlock` re-computes the CRC over the bytes read and compares it against the value stored in the secondary index.
- **Naive-implementation trap**: Expecting a self-describing chunk file (e.g. length-prefixed records with an inline checksum after each block, as many other blob-store designs do). The chunk file alone is not verifiable; verification requires the secondary index.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Impl/Parser.hs:106-110` (checksum computed while parsing) and `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Impl.hs:568-576` (checksum written to the secondary index at append time):
  ```haskell
  decoder = decodeDisk ccfg <&> \mkBlk bs ->
    let !blk = mkBlk bs
        !checksum = computeCRC bs
     in (,checksum) <$> blk
  ```
  ```haskell
  (blockSize, crc) <- hPutAllCRC hasFS currentChunkHandle bytes
  let entry = Secondary.Entry { ..., checksum = crc, ... }
  ```
- **Consequence if wrong**: a reimplementation that stores checksums differently cannot produce byte-identical `.secondary` files, breaking interop with tools (`db-analyser`, `snapshot-converter`) that expect the standard layout, and cross-validation against a real node's DB will always report `ChecksumMismatchError`.
- **Test vector**: block bytes `B`; `checksum = crc32(B)` (standard zlib CRC-32, not CRC-32C). Ground truth: `Data.Digest.CRC32` package semantics; cross-check with `crc32(1)` implementations (e.g. Python `zlib.crc32`) against a real block's raw CBOR bytes.
- **Existing golden data**: NONE (no checked-in golden `.chunk`/`.secondary` pair found in this checkout).

---

### STO-06: `GetHeader`/`GetRawHeader` reads do NOT verify the CRC — only `GetBlock`/`GetVerifiedBlock` do
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — how deeply a local read is verified is invisible outside the process, so Bean may CRC-check header reads (or keep a header-range digest of its own) without changing a byte on disk or on the wire.
- **Compatibility class**: INTERNAL — how deeply a *read* is verified is a local choice; an implementation that also CRC-checks header reads (or that stores an extra header-range digest of its own) is conformant, because nothing on disk and nothing a peer sees changes. Reclassified from OBSERVABLE-BEHAVIOUR by the review of 2026-09-03: the divergence is visible only through the in-process ChainDB API and a trace, which the rule at the top of this file excludes.
- **Applies to**: all node versions
- **Behaviour**: When streaming a header out of the ImmutableDB via the iterator, the implementation explicitly reads only `headerSize` bytes at `blockOffset + headerOffset` using a plain `hGetExactlyAt` (no CRC computation), because the stored checksum covers the *whole block*, not the header sub-range, so it cannot be checked against a header-only read.
- **Naive-implementation trap**: Assuming that because the ImmutableDB has checksums, every read path is integrity-checked. A reimplementer wiring "verify on read" generically would either (a) incorrectly try to CRC-check a header-only read and always fail, or (b) skip verification on `GetBlock` too, silently serving corrupted blocks. Only whole-block reads are checksum-verified; header-only reads (used pervasively by ChainSync header serving and follower "GetHeader" calls) are not.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Impl/Iterator.hs:672-699`
  ```haskell
  readBlock :: m Lazy.ByteString
  readBlock = do
    (bl, checksum') <- hGetExactlyAtCRC hasFS eHnd size offset
    checkChecksum chunkFile pt checksum checksum'
    return bl
  ...
  -- We cannot check the checksum in this case, as we're not reading the
  -- whole block
  readHeader :: m Lazy.ByteString
  readHeader = hGetExactlyAt hasFS eHnd size offset
  ```
- **Consequence if wrong**: a corrupted header region of a block file (that leaves the rest of the block intact) is served to peers without detection via `GetHeader`, but would be caught if the same block were later read in full via `GetBlock`.
- **Test vector**: Flip a byte inside a block's header region (leave the CRC-covered checksum stored in the secondary index unchanged, since the CRC only ever gets *compared*, not recomputed on header reads): `GetHeader` returns the corrupted header with no error; `GetBlock` on the same block detects the mismatch (because the whole-block CRC no longer matches) and throws `ChecksumMismatchError`.
- **Existing golden data**: NONE.

---

### STO-07: `ValidateMostRecentChunk` does not check hash continuity across chunk boundaries
- **Severity**: VALIDITY (re-graded on 2026-09-03 per the review and the severity rule in conformance/README.md: a storage-format error means the node cannot read its own database, or one another tool wrote — a local or interop failure, not a chain divergence.)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — startup validation depth is local recovery policy and validating every chunk always is conformant; nothing on disk or on the wire distinguishes the two.
- **Compatibility class**: INTERNAL — startup validation depth is local recovery policy. Validating *more* than the real node is conformant; nothing on disk or on the wire distinguishes the two. Reclassified from OBSERVABLE-BEHAVIOUR by the review of 2026-09-03. The one part of this finding that is not a free choice is the destructive side effect noted under Behaviour.
- **Applies to**: all node versions; `ValidateMostRecentChunk` is the default policy on a clean shutdown (see `docs/website/contents/references/consensus_configuration.md:176`). The default is selected in code, not only in prose: `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Node.hs:482, 514-520` picks `ValidateMostRecentChunk` (and VolatileDB `NoValidation`, STO-42) when the `clean` marker is present (STO-41), and calls `ensureValidateAll` when it is absent or when `--validate-db` was given (`cardano-node/src/Cardano/Node/Run.hs:493`).
- **Behaviour**: `validate` calls `validateMostRecentChunk`, which validates only the single most recent chunk on disk (walking backward through earlier chunks *only if* the most recent one turns out to be empty/unusable), passing `Nothing` as the "hash of the last block of the previous chunk" argument to `validateChunk`. By contrast, `validateAllChunks` (used after an unclean shutdown, or when `srnChainDbValidateOverride` is set) walks every chunk from 0 forward and threads the real previous-chunk tip hash through, so it *does* catch a chunk whose first block doesn't fit onto the previous chunk's last block. The backward walk is **destructive**, which the original pass did not state: as soon as `go` finds a chunk with a valid block it calls `removeFilesStartingFrom hasFS (nextChunkNo chunk)`, deleting every later `.chunk`/`.primary`/`.secondary` triple from disk, and if no chunk holds a valid block it calls `removeFilesStartingFrom hasFS firstChunkNo`, emptying the whole ImmutableDB (`Validation.hs:271-303`).
- **Naive-implementation trap**: Assuming any validation pass, however "light", re-derives and checks the full hash chain back to genesis. Under the default policy, corruption or truncation of an *older* chunk (one before the most recent) that leaves the most recent chunk internally self-consistent will not be detected until the next full validation (unclean shutdown, or explicit override).
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Impl/Validation.hs:263-267, 275-303, 336-343`
  ```haskell
  ValidateAllChunks ->
    validateAllChunks validateEnv validateTracer lastChunkOnDisk
  ValidateMostRecentChunk ->
    validateMostRecentChunk validateEnv validateTracer lastChunkOnDisk
  ...
  validateMostRecentChunk validateEnv@ValidateEnv{hasFS} validateTracer c = do
    res <- go c
   where
    go chunk =
      runExceptT
        (validateChunk validateEnv ShouldNotBeFinalised chunk Nothing validateTracer)
        ...
  ```
- **Consequence if wrong**: cannot correctly emulate cardano-node's fast-startup behaviour: a reimplementation that always fully validates will start slower but be "more correct"; one that skips validation for older chunks entirely (rather than skipping just the cross-chunk hash check) risks missing a truncation the real node's own default policy would also miss — the exact silent-corruption envelope must match to be a faithful reimplementation.
- **Test vector**: Corrupt (truncate) chunk 3 of a 5-chunk DB such that chunk 4 no longer fits onto it, but chunk 4 itself is internally valid, and shut down cleanly. On restart with `ValidateMostRecentChunk`: the DB opens successfully with tip = end of chunk 4 (corruption undetected). With `ValidateAllChunks`: `ChunkFileDoesntFit` is traced and the DB truncates back to the end of chunk 3.
- **Existing golden data**: `ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/ImmutableDB/StateMachine.hs` and `.../ImmutableDB/Model.hs` (property-based, not fixed bytes).

---

### STO-08: Index files are always rebuilt from the chunk file and overwritten on mismatch, even during "light" validation
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — when to rebuild an index is local policy, but the freedom runs one way only: Bean must still treat a stale or missing `.primary`/`.secondary` as rebuildable rather than as corruption, or it cannot open a real node's database after a crash.
- **Compatibility class**: INTERNAL for the *rewrite policy* (when and whether to rebuild is a local choice), with one BYTE-FORMAT consequence that is not: `.primary` and `.secondary` are **derived** files, reconstructible in full from `.chunk`, and after a crash they may lag it. Any implementation reading a real node's directory must therefore treat the chunk file as authoritative and be prepared for stale indices (`.../ImmutableDB/Impl/Validation.hs:324-327`). Reclassified from OBSERVABLE-BEHAVIOUR by the review of 2026-09-03: byte-identical index files after an identical crash is a *tooling-comparison* wish, not an interop requirement.
- **Applies to**: all node versions
- **Behaviour**: For every chunk that *is* validated (under either policy), `validateChunk` always re-parses the `.chunk` file from scratch, reconstructs the expected `.secondary` entries and `.primary` offsets from that parse, and — if the on-disk index files don't byte-for-byte match what was reconstructed (or are missing/unparseable) — truncates and rewrites them. The chunk file is unconditionally the source of truth for whichever chunk(s) get validated.
- **Naive-implementation trap**: Trusting on-disk index files as authoritative and only falling back to reconstruction when they're missing. The real node overwrites a *present but stale/mismatched* index silently (traced as `RewriteSecondaryIndex`/`RewritePrimaryIndex`), which a reimplementation must replicate to end up with byte-identical index files after opening a DB whose indices lag the chunk file (e.g. after a crash between writing the chunk data and the index).
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Impl/Validation.hs:441-476`
  ```haskell
  when ( entriesFromSecondaryIndex /= entries || not secondaryIndexFileExists ) $ do
    traceWith validationTracer $ RewriteSecondaryIndex chunk
    Secondary.writeAllEntries hasFS chunk entries
  ...
  unless primaryIndexFileMatches $ do
    traceWith validationTracer $ RewritePrimaryIndex chunk
    Primary.write hasFS chunk primaryIndex
  ```
- **Consequence if wrong**: reimplementation ends up with index files that differ byte-for-byte from a real node's after recovering from the same crash scenario, breaking any tooling/tests that compare DB directories.
- **Test vector**: Take a valid chunk 0 with matching indices; corrupt (bit-flip) one byte in `00000.secondary`. On open: the mismatch is detected, `00000.secondary` is truncated and rewritten identically to what a fresh reconstruction from `00000.chunk` would produce.
- **Existing golden data**: NONE (property-based coverage only, see STO-07).

---

### STO-09: Chunk validation truncates the file at the first corrupt block or broken previous-hash link
- **Severity**: VALIDITY (re-graded on 2026-09-03 per the review and the severity rule in conformance/README.md: a storage-format error means the node cannot read its own database, or one another tool wrote — a local or interop failure, not a chain divergence.)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — where a recovering node cuts a damaged chunk is local policy; the one thing Bean may not harden away is tolerance of a partial trailing CBOR item, which is the normal shape of a crashed node's chunk file.
- **Compatibility class**: INTERNAL for the *truncation policy* (where a recovering node chooses to cut is local), with one BYTE-FORMAT reading requirement that survives: a `.chunk` file written by a node that crashed mid-append may end with a **partial CBOR item**, and any implementation reading a real node's ImmutableDB must tolerate that rather than treating the file as corrupt (`.../ImmutableDB/Impl/Validation.hs:436-442`). Reclassified from OBSERVABLE-BEHAVIOUR by the review of 2026-09-03.
- **Applies to**: all node versions
- **Behaviour**: `parseChunkFile` streams blocks, tracking (a) whether each block's CBOR decodes and its checksum matches the corresponding secondary-index entry (falling back to the expensive `checkIntegrity` predicate when there's no matching checksum), and (b) whether each block's `blockPrevHash` equals the hash of the block immediately before it *within the same parse*. The first failure of either kind stops the stream and reports the byte offset of the end of the last valid block; `validateChunk` then truncates the `.chunk` file to that offset (and, if the corrupt/mismatching block was the very first one in the chunk, throws to force truncation of the *whole* chunk plus everything after it — see STO-07's `ChunkFileDoesntFit`).
- **Naive-implementation trap**: Treating a corrupt block in the middle of a chunk as "skip this one block, keep the rest" — the real behaviour is "everything from the first bad block onward, in this and all later chunks, is discarded", because the chunk/chain format has no way to skip a bad entry (slots are positional and blocks must chain by hash).
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Impl/Parser.hs:120-204` (`checkEntries`/`checkIfHashesLineUp`) and `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Impl/Validation.hs:426-434` (`hTruncate eHnd endOfLastValidBlock`).
- **Consequence if wrong**: a reimplementation that tries to preserve valid blocks *after* a corrupt one within the same chunk ends up with a different (and non-standard) tip after recovery than a real node would compute — divergent chain state after crash recovery.
- **Test vector**: Chunk with 3 valid blocks then a garbage byte sequence: truncation lands exactly at the end of block 3; tip becomes block 3. Ground truth: `ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/ImmutableDB/StateMachine.hs`'s corruption-injection tests (`FileCorruption`).
- **Existing golden data**: property-based only; no fixed golden bytes in-tree.

---

### STO-10: Primary-index "backfill" — empty slots are represented by repeating the previous `SecondaryOffset`
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — repeated offsets are how emptiness is encoded in a file other tools read, so any other backfill value corrupts every later offset for them too.
- **Compatibility class**: BYTE-FORMAT
- **Applies to**: all node versions
- **Behaviour**: When appending a block to relative slot `n` while the previously-written slot was `m < n-1`, the primary index must be padded for slots `m+1 .. n-1` with the *same* `SecondaryOffset` as slot `m` (marking them empty, per STO-02). `Primary.backfill` computes exactly `n - m - 1` repeated copies of the last offset; `backfillChunk` performs the analogous padding to the *end* of a chunk when it is finalised (closed off without every slot being filled).
- **Naive-implementation trap**: Backfilling with `0` or some sentinel instead of "repeat the last real offset" — since emptiness is encoded purely by *offset equality with the previous entry*, not a special value, backfilling incorrectly corrupts the meaning of every subsequent (correctly-written) offset too.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Impl/Index/Primary.hs:625-659`
  ```haskell
  backfill slot nextExpected offset = replicate (fromIntegral gap) offset
   where gap = relativeSlotIndex slot - relativeSlotIndex nextExpected
  ```
- **Consequence if wrong**: incorrect emptiness reporting for slots (`containsSlot`/`readOffset` return wrong results), and index files that don't match a real node's reconstruction (breaks STO-08's byte-identical-rewrite property).
- **Test vector**: Slots 0,1 filled (offsets `0,S,2S`), slot 4 written next: backfill produces two more `2S` entries for slots 2,3, then the real offset for slot 4. Full offsets: `0,S,2S,2S,2S,3S` (last if slot 4 entry size = `S`).
- **Existing golden data**: `ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/ImmutableDB/Primary.hs` (property tests reference `backfill`/`backfillChunk` directly).

---

### STO-11: `ChunkSize` is the Byron epoch size `10·k` read from the network's Byron genesis, frozen for the whole chain independent of later eras' epoch length
- **Severity**: INTEROP (re-graded on 2026-09-03 per the review and the severity rule in conformance/README.md: a storage-format error means the node cannot read its own database, or one another tool wrote — a local or interop failure, not a chain divergence.)
- **Verified**: CORRECTED by review 2026-09-03 — the chunk size is not the literal 21,600 but `10·k` taken from the network's Byron genesis (21,600 only because mainnet has `k = 2160`), and the vector's relative slot was off by one
- **Deviation**: MUST-INHERIT — `10·k` from the network's Byron genesis fixes every chunk boundary and therefore every file offset in a real node's ImmutableDB.
- **Compatibility class**: BYTE-FORMAT (it determines chunk-file boundaries and therefore every file offset)
- **Applies to**: all node versions running the Cardano HFC block. The value is **per network**, not a constant: a network whose Byron genesis carries a different `k` has a different chunk size and an incompatible ImmutableDB layout.
- **Behaviour**: `ChunkInfo` is a single, uniform `ChunkSize` for the entire ImmutableDB — there is no support for varying chunk size over time (`UniformChunkSize`, `TODO: Add support for non-uniform 'ChunkInfo'`). The value is chosen once, by the HFC taking the `ChunkInfo` of its **first era** (`HardFork/Combinator/Node/InitStorage.hs:21-27`), and Byron derives it from the network's own Byron genesis: `nodeImmutableDbChunkInfo = simpleChunkInfo . kEpochSlots . Genesis.gdK . …`, i.e. `10·k` slots. Mainnet's Byron genesis has `k = 2160`, hence 21,600 — and hence exactly 20 ImmutableDB chunk files per Shelley (or later) epoch of 432,000 slots. "Chunk" is **not** synonymous with "epoch" post-Byron even though the code and docs still describe the behaviour historically as `chunksAreEpochs`.
- **Naive-implementation trap**: Two distinct errors. (a) Deriving chunk boundaries from the *current* era's epoch length (which is what "chunk" suggests, and was true only in the original Byron-only design). (b) Hard-coding the literal 21,600 as though it were a protocol constant: it is `10·k` from the Byron genesis of the network being run, so a testnet with a different Byron `k` needs a different chunk size, and a hard-coded 21,600 silently produces an unreadable database there.
- **Evidence**: `ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Node.hs:276-285`
  ```haskell
  nodeImmutableDbChunkInfo =
    simpleChunkInfo
      . (coerce :: EpochSlots -> EpochSize)
      . kEpochSlots
      . Genesis.gdK
      . extractGenesisData
      . getByronBlockConfig
  ```
  the HFC's first-era rule at `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Node/InitStorage.hs:21-27`, mainnet's `"k": 2160` at `cardano-node/configuration/cardano/mainnet-byron-genesis.json:14534`, `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Chunks/Internal.hs:60-68` (uniform-size type, no era parameter) and `docs/website/contents/references/consensus_configuration.md:177`:
  ```
  `immChunkInfo` | *no default* | How many **slots** each chunk file covers.
  Supplied from the era parameters via `nodeImmutableDbChunkInfo`
  (for Cardano: 21,600 slots, which is a **Byron epoch**, so for each
  Shelley epoch there are 20 chunk files).
  ```
- **Consequence if wrong**: completely wrong chunk/slot mapping for every block after the Byron era — cannot read existing mainnet ImmutableDB data at all.
- **Test vector**: mainnet (`k = 2160`, chunk size `10·k = 21600`). `SlotNo 4492800` → `ChunkNo 4492800 / 21600 = 208`, **relative slot 1**, not 0 — because chunk 208 is EBB-capable like every other chunk and reserves relative slot 0 (STO-04). Its offset therefore sits at `.primary` byte position `1 + 4·1 = 5`. (Whether a block exists at exactly slot 4492800 on mainnet is not verifiable in-tree; the arithmetic is what the vector pins.) Ground truth: mainnet `immutable/00208.chunk` and `00208.primary` on a real synced node.
- **Existing golden data**: NONE checked in; verifiable against a real synced mainnet node's `immutable/` directory. The Byron `k` — and therefore the chunk size — of preprod and preview is **not verifiable offline**: only the mainnet Byron genesis is present in the cardano-node tree.

---

### STO-12: Only one EBB is permitted per chunk and it must be the first entry in the secondary index file
- **Severity**: INTEROP (re-graded on 2026-09-03 per the review and the severity rule in conformance/README.md: a storage-format error means the node cannot read its own database, or one another tool wrote — a local or interop failure, not a chain divergence.)
- **Verified**: CORRECTED by review 2026-09-03 — entries carry no EBB flag at all, so nothing is "mis-decoded"; EBB-ness of entry 0 is decided by the *primary* index, and the original vector was non-discriminating because the bytes are identical either way
- **Deviation**: MUST-INHERIT — EBB-ness of entry 0 is decided positionally from the primary index, and a real node's `.secondary` carries no flag Bean could decide it from instead.
- **Compatibility class**: BYTE-FORMAT (narrowed 2026-09-03: the review adjudicated neither way, but the rule that narrowed STO-04 applies here too — the index is on disk, not visible to a peer)
- **Applies to**: all node versions
- **Behaviour**: A secondary-index entry carries **no EBB flag** — the 56 bytes are identical whether the trailing `Word64` means `SlotNo` or `EpochNo` (`secondary.ksy` has only `block_or_ebb: u8`). The interpretation is supplied entirely from outside the entry: an entry is read as an EBB iff it is entry **0** of a chunk that can contain an EBB *and* the primary index marks relative slot 0 as filled (`ImmutableDB/Impl/Index/Cache.hs:519-527`). `readAllEntries` decodes the first entry with the caller-supplied `IsEBB` and every later entry as `IsNotEBB` — "Pass 'IsNotEBB' because there can only be one EBB and that must be the first one in the file" — which is a consequence of that rule, not an independent decoding decision. During validation the chunk parser reads entry 0 speculatively as an EBB and `fixupEBB` flips it back to `Block (SlotNo n)` iff the decoded epoch number does not equal the chunk number (`Validation.hs:401, 547-553`).
- **Naive-implementation trap**: Writing a general-purpose secondary-index reader that tries to decide EBB-vs-regular *per entry* — from the bytes, or by looking the hash up. There is nothing in the entry to decide it from. The rule is positional and cross-file: entry 0 only, EBB-capable chunk only, and only when the primary index says relative slot 0 is occupied.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Impl/Index/Secondary.hs:111-122` (`getEntry`/`getBlockOrEBB` — the `IsEBB` comes in as an argument, never off the disk) and `:255-273` (`go IsNotEBB remaining acc' (Just entry)`), `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Impl/Index/Cache.hs:519-527` (the primary index decides), `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Impl/Validation.hs:401, 547-553` (`fixupEBB`), and `ouroboros-consensus/ouroboros-consensus-cardano/cddl/disk/immutable/secondary.ksy` (no flag field exists).
- **Consequence if wrong**: an implementation that decides EBB-ness from the entry itself has no signal to decide it from and will pick wrongly for entry 0 of every Byron chunk — reporting `SlotNo n` where the real node reports `EpochNo n` — with the chunk/slot arithmetic and every streaming bound derived from it wrong in turn.
- **Test vector**: Take one 56-byte entry whose trailing `Word64` is `00 00 00 00 00 00 00 00`. Placed at entry 0 of chunk 0 with `offset[1] > offset[0]` in `00000.primary`, it is `EpochNo 0`; the same bytes anywhere else in the file are `SlotNo 0`. The one input the recovery heuristic cannot separate is a *regular* block at slot 0 of chunk 0, where `epoch 0 == chunk 0` and `fixupEBB` cannot tell them apart; validation resolves that case by rewriting the index from the chunk file (STO-08).
- **Existing golden data**: NONE as a fixture; the "no flag byte" half is pinned by `ouroboros-consensus/ouroboros-consensus-cardano/cddl/disk/immutable/secondary.ksy`.

---

### STO-13: Secondary-index `headerHash` width is not fixed by the Storage layer — it's `ConvertRawHash`-defined and asserted, not hardcoded
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-03 — `OneEraHash` is *not* an era tag plus inner hash; it is the bare hash bytes, and the Cardano width is now verified as 32, giving an entry stride of 56
- **Deviation**: MUST-INHERIT — the 32-byte `OneEraHash` fixes the entry stride in a directory other tools parse, and reserving room for a non-existent era tag desynchronises every later entry.
- **Compatibility class**: BYTE-FORMAT
- **Specified by**: `ouroboros-consensus/ouroboros-consensus-cardano/cddl/disk/immutable/secondary.ksy` — `header_hash` is declared `size: 32`, so the 32-byte width and the 56-byte entry stride are specified, not merely derived.
- **Applies to**: all node versions; width is per-block-type (defined outside `Storage/**`, in each era's `Ouroboros.Consensus.<Era>.Ledger.Block` module or the HFC wrapper). For **every** Cardano era it is 32.
- **Behaviour**: `entrySize` computes the expected on-disk entry size using `hashSize pb` from the `ConvertRawHash` class, and asserts (`Control.Exception.assert`) that each field's `Foreign.Storable.sizeOf` matches its documented width. For the Cardano HFC block the hash is `OneEraHash`, which — contrary to what its name suggests, and contrary to the original wording of this finding — carries **no era tag**: it is a `newtype OneEraHash (xs :: [k]) = OneEraHash ShortByteString` whose type parameter is purely phantom, and whose Haddock says so explicitly ("the hash by itself should not allow us to differentiate between eras. If it did, the *size* of the hash would necessarily have to increase, and that leads to trouble"). On disk the field is the raw hash bytes with no length prefix and no discriminator. The width is 32 for every Cardano era: `HashSize ByronBlock = 32`, `HashSize (ShelleyBlock proto era) = 32`, and the HFC uses the head era's size with all eras constrained equal.
- **Naive-implementation trap**: Two opposite errors, and the review found the catalogue had made the second. (a) Hardcoding 32 for an arbitrary block type without checking its `ConvertRawHash` instance — the Storage layer genuinely does not fix the width. (b) Reserving room for an era tag inside the hash field of a Cardano `.secondary` entry because the type is called `OneEraHash`: there is none, and any such allowance desynchronises every entry after the first.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Impl/Index/Secondary.hs:138-146`
  ```haskell
  entrySize pb =
    size 8 "blockOffset" blockOffset
      + size 2 "headerOffset" headerOffset
      + size 2 "headerSize" headerSize
      + size 4 "checksum" checksum
      + hashSize pb
      + 8 -- blockOrEBB
  ```
  and, for the Cardano width, `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/AcrossEras.hs:431-437` (`OneEraHash` is a bare `ShortByteString` with a phantom era list), `ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Ledger/Block.hs:84`, `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Block.hs:146-151` and `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Block.hs:174-180`.
- **Consequence if wrong**: cannot read existing DB (every entry after the first misparses) if the reimplementation's assumed hash width differs from the real one.
- **Test vector**: Cardano HFC block: `headerHash` occupies bytes 16..47 of the entry as **32 raw hash bytes**, no prefix and no era tag; the entry stride is therefore exactly 56 bytes and entry `i` begins at file offset `56·i`. Verified against `secondary.ksy` (`size: 32`) and the three `ConvertRawHash` instances above. Ground truth: measure a real `.secondary` file's size — it is always a multiple of 56.
- **Existing golden data**: NONE as a fixture; `ouroboros-consensus/ouroboros-consensus-cardano/cddl/disk/immutable/secondary.ksy` is the in-tree specification.

---

### STO-14: `headerOffset`/`headerSize` are `Word16` — a hard 65,535-byte ceiling on block header size for the ImmutableDB/VolatileDB on-disk format
- **Severity**: INTEROP (re-graded on 2026-09-03 per the review and the severity rule in conformance/README.md: a storage-format error means the node cannot read its own database, or one another tool wrote — a local or interop failure, not a chain divergence.)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `Word16` offset and size are the on-disk widths; widening them "to be safe" is precisely the hardening that breaks the format.
- **Compatibility class**: BYTE-FORMAT
- **Specified by**: `ouroboros-consensus/ouroboros-consensus-cardano/cddl/disk/immutable/secondary.ksy` — `header_offset` and `header_size` are both declared `type: u2`, so the 16-bit width is specified rather than inferred from the Haskell newtypes.
- **Applies to**: all node versions
- **Behaviour**: `BinaryBlockInfo` (shared contract between disk format and the block's own `HasBinaryBlockInfo` instance) stores `headerOffset :: Word16` and `headerSize :: Word16`. This is a real, silent-wraparound-risk width limit: if any block type's header ever exceeded 65,535 bytes, the stored offset/size would wrap rather than error at the type level (the field is just a `Word16`, no bounds check visible in this module).
- **Naive-implementation trap**: Using a wider integer type (e.g. `Word32`/`Int`) for header offset/size fields "to be safe" — this changes the on-disk byte width of every secondary-index entry (STO-03) and every VolatileDB in-memory `InternalBlockInfo`, breaking interop even though it seems like a harmless safety improvement.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/Common.hs:76-89`
  ```haskell
  data BinaryBlockInfo = BinaryBlockInfo
    { headerOffset :: !Word16
    , headerSize :: !Word16
    }
  ```
  and `ImmutableDB/Impl/Index/Secondary.hs:68-82` (`HeaderOffset`/`HeaderSize` newtypes over `Word16`, `Get.getWord16be`/`Put.putWord16be`).
- **Consequence if wrong**: format incompatibility (different entry byte width) if a reimplementation widens these fields; on the real implementation, a hypothetical >64KB header would corrupt the stored size silently.
- **Test vector**: A header exactly 65,536 bytes long would encode `headerSize` as `0` (`Word16` wraparound) — not exercised in practice since no Cardano era's header currently approaches this size.
- **Existing golden data**: NONE.

---

### STO-15: VolatileDB blob file naming: `blocks-<N>.dat`, unpadded decimal (unlike ImmutableDB's zero-padded chunk naming)
- **Severity**: INTEROP (re-graded on 2026-09-03 per the review and the severity rule in conformance/README.md: a storage-format error means the node cannot read its own database, or one another tool wrote — a local or interop failure, not a chain divergence.)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `blocks-<N>.dat` is the filename a real node and `db-analyser` extract the `FileId` from.
- **Compatibility class**: BYTE-FORMAT
- **Applies to**: all node versions
- **Behaviour**: `filePath fd = mkFsPath ["blocks-" ++ show fd ++ ".dat"]` — plain `show` of the `FileId` (an `Int`), no zero-padding, contrasted with ImmutableDB's fixed-width-padded chunk naming (STO-01).
- **Naive-implementation trap**: Assuming a consistent naming convention across the two databases (e.g. reusing the same zero-padded-5-digit renderer for both) — they are different, independently-implemented naming schemes.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/VolatileDB/Impl/Util.hs:73-74`
  ```haskell
  filePath :: FileId -> FsPath
  filePath fd = mkFsPath ["blocks-" ++ show fd ++ ".dat"]
  ```
  Documented in the type's Haddock: `VolatileDB/Impl/Types.hs:109` — "For example, the file `blocks-42.dat` has `FileId` `42`."
- **Consequence if wrong**: cannot read existing VolatileDB directory (`FileId` extraction from filename fails), or produces files a real node wouldn't recognise as VolatileDB blob files.
- **Test vector**: `FileId 0` → `blocks-0.dat` (not `blocks-00000.dat`). `FileId 42` → `blocks-42.dat`.
- **Existing golden data**: NONE.

---

### STO-16: VolatileDB blob files have no per-block framing/header record at all — pure concatenated block CBOR
- **Severity**: INTEROP (re-graded on 2026-09-03 per the review and the severity rule in conformance/README.md: a storage-format error means the node cannot read its own database, or one another tool wrote — a local or interop failure, not a chain divergence.)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the absence of framing is the format: any invented length prefix or per-block checksum record makes the file unreadable to a real node.
- **Compatibility class**: BYTE-FORMAT
- **Specified by**: `ouroboros-consensus/ouroboros-consensus-cardano/cddl/disk/volatile/blocksDatFile.cddl` — `blockDatFile = bytes .cborseq block.cardanoBlock`, the identical rule the chunk file gets from `cddl/disk/immutable/chunkFile.cddl`. The "no framing" claim is specified for both files, not inferred.
- **Applies to**: all node versions
- **Behaviour**: Exactly like the ImmutableDB chunk file (STO-05), a `blocks-N.dat` file is nothing but consecutive raw block CBOR encodings; block boundaries are discovered purely by running the CBOR decoder incrementally (`withStreamIncrementalOffsets`) and noting how many bytes each decode consumed. There is no length prefix, no magic number, no per-block checksum stored *in* the file — all metadata (`BlockOffset`, `BlockSize`, hash, slot, `NestedCtxt`) is reconstructed in memory at startup and never persisted separately (VolatileDB has no equivalent of ImmutableDB's separate index files on disk).
- **Naive-implementation trap**: Assuming there is some sidecar index file for VolatileDB analogous to `.primary`/`.secondary` — there isn't; the *entire* in-memory index (successor map, hash→location map, per-file `FileInfo`) must be rebuilt from scratch by decoding every block in every file on every VolatileDB open.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/VolatileDB/Impl/Parser.hs:49-70` (`withStreamIncrementalOffsets hasFS (decodeDisk ccfg) fsPath ...`) and the module doc `VolatileDB/Impl.hs:50-53`: "The in-memory indices can always be reconstructed from the file system."
- **Consequence if wrong**: cannot parse existing VolatileDB blob files, or (if a reimplementation invents its own framing) produces files a real cardano-node cannot read.
- **Test vector**: A `blocks-0.dat` with two back-to-back valid block CBOR encodings and nothing else parses as exactly two blocks, at offsets `0` and `len(block0)`.
- **Existing golden data**: `ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/VolatileDB/` (model/state-machine tests; no fixed golden bytes found).

---

### STO-17: VolatileDB garbage collection deletes whole files, gated by the *maximum* slot in the file, never a per-block decision
- **Severity**: COSMETIC (re-graded on 2026-09-03 per the review and the severity rule in conformance/README.md: a storage-format error means the node cannot read its own database, or one another tool wrote — a local or interop failure, not a chain divergence.)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the granularity at which a node reclaims its own volatile storage is local, and nothing outside the process depends on which file a block still lives in.
- **Compatibility class**: INTERNAL — the granularity at which a node reclaims its own volatile storage is a local policy. No peer and no on-disk consumer depends on it: which blocks remain retrievable is bounded by the ChainDB contract (blocks on the selected chain stay retrievable; fork blocks may vanish after GC, STO-38), not by the file-at-a-time rule. Reclassified from OBSERVABLE-BEHAVIOUR by the review of 2026-09-03; "observable via disk usage" is explicitly not observability under the rule at the top of this file.
- **Applies to**: all node versions
- **Behaviour**: `FileInfo.canGC` returns `True` for a file iff that file's `maxSlotNo` is strictly less than the GC target slot. A file containing 999 very old blocks and 1 recent block cannot be GC'd at all until the recent block's slot also falls below the cutoff — the whole file survives (or is deleted) atomically, never partially.
- **Naive-implementation trap**: Implementing GC per-block ("delete blocks older than slot X") because that's what the API's `garbageCollect :: SlotNo -> m ()` name and mental model suggest; the actual unit of deletion is the file, and eligibility is governed by the file's *newest* contained block, not each block's own slot.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/VolatileDB/Impl/FileInfo.hs:88-97`
  ```haskell
  canGC :: FileInfo blk -> SlotNo -> Bool
  canGC FileInfo{maxSlotNo} slot =
    case maxSlotNo of
      NoMaxSlotNo -> True
      MaxSlotNo latest -> latest < slot
  ```
  and module doc `VolatileDB/Impl.hs:34-37`: "Garbage collection will only delete a file from the VolatileDB when all blocks in it have a slot older than the one passed to `garbageCollect`."
- **Consequence if wrong**: reimplementation retains/discards different sets of blocks than a real node after GC — observable via `getIsMember`/`getBlockInfo` for blocks that should (or shouldn't) still be present, and via disk usage.
- **Test vector**: `maxBlocksPerFile = 3`; file 0 holds blocks at slots `{10, 11, 5000}`; `garbageCollect 100` does **not** delete file 0 (because `5000 >= 100`), even though two of its three blocks are far older than the cutoff.
- **Existing golden data**: `ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/VolatileDB/` model tests (`Model.hs` mirrors this exact rule); no fixed byte fixtures.

---

### STO-18: The VolatileDB's currently-open write file is never garbage collected, regardless of its contents' age
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the current-write-file carve-out is local GC policy; any scheme that never deletes a file it is appending to is conformant.
- **Compatibility class**: INTERNAL — the same local-policy reasoning as STO-17, of which this is the current-file carve-out. Reclassified from OBSERVABLE-BEHAVIOUR by the review of 2026-09-03.
- **Applies to**: all node versions
- **Behaviour**: `garbageCollectImpl`'s file-selection filter explicitly excludes `currentWriteId`, even if every block in it is old enough to qualify by STO-17's rule. Comment: "NOTE: the current file is never garbage collected."
- **Naive-implementation trap**: Applying the age/slot rule uniformly to all files including the one currently being appended to — a reimplementation doing this could delete a file mid-write (or refuse to append after "GC'ing" it), which the real node structurally prevents by special-casing the current file.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/VolatileDB/Impl.hs:452, 500-505`
  ```haskell
  -- NOTE: the current file is never garbage collected.
  ...
  canGC (fileId, fileInfo) =
    FileInfo.canGC fileInfo slot && fileId /= currentWriteId st
  ```
- **Consequence if wrong**: crash or corruption if a reimplementation deletes/truncates a file while a write handle to it is still open; or divergent retained-block set from a real node (a very old, mostly-idle node could keep its single (never-rotated) write file forever regardless of GC slot).
- **Test vector**: A VolatileDB with only one file ever opened (never reached `maxBlocksPerFile`), containing only ancient blocks: `garbageCollect <any slot>` deletes nothing.
- **Existing golden data**: NONE beyond property-based model tests.

---

### STO-19: `maxBlocksPerFile`/"file is full" is counted by the number of *unique block hashes*, not by write count or byte size
- **Severity**: COSMETIC
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — `maxBlocksPerFile` is a tunable and the file-rollover cadence that follows from it is a local choice.
- **Compatibility class**: INTERNAL — `maxBlocksPerFile` is a tunable (`ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/VolatileDB/Impl.hs:186`, default `mkBlocksPerFile 1000`) and the file-rollover cadence that follows from it is a local choice. Reclassified from OBSERVABLE-BEHAVIOUR by the review of 2026-09-03.
- **Applies to**: all node versions
- **Behaviour**: `FileInfo.isFull maxBlocksPerFile FileInfo{hashes} = Set.size hashes >= maxBlocksPerFile`. Since `hashes` is a `Set`, a resubmission of a block already present in the *same* file (a duplicate `putBlock` for a hash the file already has) does not count toward fullness a second time — though note that `putBlockImpl` short-circuits duplicate hashes at the whole-VolatileDB level (via `currentRevMap`) before this is even reached, so in practice this only matters for the theoretical within-file dedup semantics.
- **Naive-implementation trap**: Counting appended blocks (or bytes written) rather than the count of distinct hashes accumulated in the file when deciding whether to roll over to a new file.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/VolatileDB/Impl/FileInfo.hs:99-102`
  ```haskell
  isFull :: BlocksPerFile -> FileInfo blk -> Bool
  isFull maxBlocksPerFile FileInfo{hashes} =
    fromIntegral (Set.size hashes) >= unBlocksPerFile maxBlocksPerFile
  ```
  The whole-VolatileDB short-circuit that makes the within-file dedup unreachable in practice is `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/VolatileDB/Impl.hs:391-394` (`BlockAlreadyHere` via `currentRevMap`) — a citation the original pass asserted but did not give.
- **Consequence if wrong**: file-rollover cadence (and hence GC granularity) differs from a real node's, which is observable via the on-disk file count/sizes for an identical block stream, even though it doesn't affect correctness of served blocks.
- **Test vector**: `maxBlocksPerFile = 1000`; append 999 unique blocks, then append one of them a second time (rejected earlier by the dedup check in `putBlockImpl`, so file never reaches "full" from the duplicate alone).
- **Existing golden data**: NONE.

---

### STO-20: A block hash duplicated across VolatileDB files causes the *later* file to be truncated at the duplicate on next open
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — how a node resolves a duplicate hash while recovering its own volatile storage is local; nothing outside the process depends on which copy wins.
- **Compatibility class**: INTERNAL — how a node resolves a duplicate hash while recovering its own volatile storage is a local policy; nothing outside the process depends on which copy wins. Reclassified from OBSERVABLE-BEHAVIOUR by the review of 2026-09-03: "a byte-for-byte comparison of two recovered databases differs" is a tooling wish, not external observability.
- **Applies to**: all node versions
- **Behaviour**: On reopening (recovering) the VolatileDB, files are validated and folded into the reverse index in `FileId` order. `addToReverseIndex` inserts each parsed block's hash into the shared reverse index; if a hash already exists there (i.e. it was seen in an earlier file), that block and everything parsed after it *in the current file* is discarded (`DuplicatedBlock`), and the current file is truncated on disk at that block's offset. The earlier file's copy always wins.
- **Naive-implementation trap**: Treating "keep the newest" or "error out" as the resolution strategy for a duplicate hash across files — the real rule is "first-file-wins, and the later file gets physically truncated to remove the duplicate and everything after it in that file", which is a destructive, ordering-dependent recovery action.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/VolatileDB/Impl/State.hs:452-461, 464-505` (`addToReverseIndex` doc and `insertNew`) plus the truncation call site at `VolatileDB/Impl/State.hs:412-424` (`whenJust mErr' $ \(e, offset) -> truncateError file e offset`).
- **Consequence if wrong**: after a crash-recovery scenario involving a duplicated block (which can genuinely happen — VolatileDB doesn't dedup across a crash mid-write), a reimplementation could retain different bytes on disk than a real node, breaking any byte-for-byte comparison of recovered databases.
- **Test vector**: File 0 contains block `H`; file 1 (opened later) also contains `H` followed by a distinct block `H2`. On recovery: file 1 is truncated to remove both `H` and `H2` (truncation point = offset of the first duplicate), `H2` is lost even though it wasn't itself duplicated.
- **Existing golden data**: `ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/VolatileDB/` (state-machine corruption tests cover duplicate-block scenarios at a model level).

---

### STO-21: VolatileDB GC is scheduled and batched with a fixed 60s delay / 10s interval after copy-to-immutable, not run synchronously
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the 60s delay and 10s bucket are the timing of a local cache, not configurable from cardano-node and not observable to a peer.
- **Compatibility class**: INTERNAL — the delay and batching are the timing of a *local cache*. They are not configurable from cardano-node (no occurrence of `GcDelay`/`GcInterval` anywhere in `cardano-node/src`), and a peer cannot observe which of the two databases served it a block. Reclassified from OBSERVABLE-BEHAVIOUR by the review of 2026-09-03.
- **Applies to**: all node versions (defaults unchanged): `cdbsGcDelay = 60s`, `cdbsGcInterval = 10s`
- **Behaviour**: When a block becomes immutable (copied from VolatileDB to ImmutableDB), its VolatileDB GC is not performed immediately; it's scheduled for `now + gcDelay`, rounded up to the next `gcInterval` boundary, and consecutive schedule requests within the same interval bucket coalesce into one GC (only the newest requested `SlotNo` survives in the queue for that bucket). This deliberately leaves a ≈60–70s window where a block is present in *both* the VolatileDB and the ImmutableDB.
- **Naive-implementation trap**: GC'ing a block from the VolatileDB the instant it's copied to the ImmutableDB. This removes the safety margin the real node relies on (letting the OS flush the ImmutableDB write before the only remaining copy of a block is the (potentially non-durable) VolatileDB one) and changes observable behaviour: a reimplementation would report `getIsMember`/served-from-VolatileDB status differently during that window from a real node.
- **Evidence**: `docs/website/contents/references/consensus_configuration.md:158-159` and `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/Args.hs:76-124` (`cdbsGcDelay = secondsToDiffTime 60`, `cdbsGcInterval = secondsToDiffTime 10`); scheduling algorithm documented in `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/Background.hs:464-524`.
- **Consequence if wrong**: mismatched observable "where is block X" reporting during the overlap window; also affects when a reimplementation's disk usage/GC cadence can be directly compared against a real node's for conformance testing.
- **Test vector**: Block B becomes immutable at wall-clock `T`. It remains retrievable from *either* DB until GC runs for its slot, which happens no earlier than `T + 60s`, and at the next 10s-aligned schedule slot after that.
- **Existing golden data**: NONE (timing behaviour, not disk bytes).

---

### STO-22: VolatileDB GC also prunes the ChainDB's invalid-block cache, keyed by the same slot cutoff
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the invalid-block cache's retention is local: a peer that resends a known-bad block is punished either way, whether from the cache or from full re-validation.
- **Compatibility class**: INTERNAL — `cdbInvalid` is a cache, and when its entries expire is a local policy. The peer-visible outcome of resending an invalid block is identical either way: the sender is punished, whether because the hash was still cached or because full re-validation rejected it again. Reclassified from OBSERVABLE-BEHAVIOUR by the review of 2026-09-03.
- **Applies to**: all node versions
- **Behaviour**: `garbageCollectBlocks` (called by the same background GC path as STO-21/STO-17) both GCs the VolatileDB *and* drops entries from `cdbInvalid` (the map of known-invalid block hashes, see STO-24) whose recorded slot is older than the GC cutoff. This is an intentional bound on the invalid-block cache's size, tied to VolatileDB retention rather than being independently managed.
- **Naive-implementation trap**: Growing the invalid-block cache unboundedly (never pruning it), or pruning it on a different/independent schedule than VolatileDB GC — either diverges from real observable behaviour: after enough time/GC cycles, a previously-invalid block hash is "forgotten" and, if resent, will be *fully re-validated* (and can re-trigger peer punishment) rather than being instantly rejected from the cache.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/Background.hs:443-451`
  ```haskell
  garbageCollectBlocks CDB{..} slotNo = do
    VolatileDB.garbageCollect cdbVolatileDB slotNo
    atomically $ do
      modifyTVar cdbInvalid $ fmap $ Map.filter ((>= slotNo) . invalidBlockSlotNo)
    traceWith cdbTracer $ TraceGCEvent $ PerformedGC slotNo
  ```
  Type/doc: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/Types.hs:538-547` — "whenever a garbage collection is performed on the VolatileDB for some slot `s`, the hashes older or equal to `s` can be removed from this map." (Note: the code's filter predicate is `>= slotNo`, i.e. it *keeps* entries with slot exactly equal to the cutoff and only drops strictly-older ones — a minor wording/behaviour discrepancy between the doc comment and the actual `Map.filter` predicate worth verifying against a real node if bit-exact cache-eviction timing matters.)
- **Consequence if wrong**: divergent peer-punishment / re-validation behaviour for a block that was invalid long ago and is resent after the real node would have forgotten it.
- **Test vector**: Mark block `B` (slot 100) invalid. Advance the chain until VolatileDB GC runs for `slotNo = 101`. Resend the exact same bytes for `B`: the real node no longer finds `B`'s hash in `cdbInvalid` and re-runs full ledger validation (re-detecting the same error, but going through the whole validation path again, including any associated peer-punishment logic a second time).
- **Existing golden data**: NONE.

---

### STO-23: Ledger snapshot legacy detection: a plain *file* (not a directory) at the snapshot path means an old-format monolithic snapshot, and it is refused, not migrated
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-03 — the cited line numbers were wrong, and the protection is not "the legacy branch skips deletion" but "a flat file is never removed by any path, because deletion goes through `doesDirectoryExist`"
- **Deviation**: MAY-HARDEN — snapshot-load and cleanup policy is local; the only direction that is not free is becoming *more* destructive, since deleting a flat legacy snapshot is operator data loss.
- **Compatibility class**: BYTE-FORMAT / interop with older on-disk data
- **Applies to**: current (V2) format vs. pre-UTxO-HD snapshot format from older cardano-node releases
- **Behaviour**: Current snapshots are directories (`<slot>[_suffix]/{state,tables,meta}`, see STO-24/STO-25 and the name grammar in STO-43). `loadSnapshot` first checks `doesFileExist hfs (snapshotToDirPath ds)` — i.e. "is there a plain file where I expect a directory?" — and if so, immediately fails with `ReadSnapshotIsLegacy` *without attempting to read or migrate it*. This check runs **before** the `meta` file is read and before `state` is read at all, which is what makes STO-24's legacy 3-tuple decoder unreachable for real data. The startup snapshot-selection loop (`tryNewestFirst`) then leaves the snapshot on disk with a warning and tries the next-oldest one. Stated precisely: the reason a legacy snapshot survives is **not** that the legacy branch omits a deletion call. `snapshotTooRecent` is evaluated *before* `initFromSnapshot` (`API.hs:600-606`), so a flat file that is also "too recent" does reach `deleteSnapshotIfTemporary` — and survives anyway, because `defaultDeleteSnapshotIfTemporary` removes only via `doesDirectoryExist`/`removeDirectoryRecursive` and a flat file is not a directory. The `DeletedSnapshot` trace is still emitted in that case even though nothing was deleted. The correct statement of the protection is: **flat files are never removed by any path.**
- **Naive-implementation trap**: (a) Assuming all snapshots are always directories and crashing/misbehaving on encountering a flat file; (b) assuming a "corrupt/unreadable" snapshot is always deleted — most *other* unreadable temporary snapshots (checksum mismatch, truncated read, etc.) **are** deleted automatically; (c) implementing the legacy protection as a special case in the legacy branch, which is not where it lives — a reimplementation whose delete step also removes plain files will destroy legacy snapshots on the "too recent" path even with the legacy branch coded correctly.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/V2/InMemory.hs:244-245` (`fileEx <- lift $ doesFileExist hfs (snapshotToDirPath ds); Monad.when fileEx $ throwE $ InitFailureRead ReadSnapshotIsLegacy` — the original citation of `InMemory.hs:158-159` pointed at `implTakeHandleSnapshot`, an unrelated function) and `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/API.hs:622-624`
  ```haskell
  Left err@(InitFailureRead ReadSnapshotIsLegacy) -> do
    traceWith snapTracer $ InvalidSnapshot s err
    tryNewestFirst (acc . InitFailure s err) ss
  ```
  The three non-deleting branches are `API.hs:610-627` (missing metadata, backend mismatch, legacy); the generic failure branch that *does* delete is `API.hs:628-631`. The deletion itself is `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/Snapshots.hs:320-329`:
  ```haskell
  defaultDeleteSnapshotIfTemporary (SomeHasFS HasFS{doesDirectoryExist, removeDirectoryRecursive}) tracer ss =
    when (diskSnapshotIsTemporary ss) $ void $ try @m @SomeException $ do
      let p = snapshotToDirPath ss
      exists <- doesDirectoryExist p
      when exists (removeDirectoryRecursive p)
      traceWith tracer (DeletedSnapshot ss)
  ```
- **Consequence if wrong**: data loss (deleting a legacy snapshot a human might want to convert with `snapshot-converter`) or a crash trying to parse a flat file as a directory listing.
- **Test vector**: Create `ledger/163470034` as a regular file (any content) instead of a directory: `loadSnapshot` returns `Left (InitFailureRead ReadSnapshotIsLegacy)` and the file is left untouched on disk; startup proceeds to the next-older snapshot (or genesis replay if none remain). Discriminating case: make the same flat file *newer* than the ImmutableDB tip so it is rejected as "too recent" first — `deleteSnapshotIfTemporary` runs, a `DeletedSnapshot` trace is emitted, and the file is **still** on disk afterwards.
- **Existing golden data**: NONE; `ReadSnapshotErr`'s `ReadSnapshotIsLegacy` constructor and its handling are exercised only by unit-level reasoning here, not a checked-in fixture.

---

### STO-24: Ledger `state` file CBOR envelope is version-tagged, with an explicit backward-compatible decoder for the pre-versioning 3-tuple format
- **Severity**: INTEROP (for the version-1 envelope; the legacy 3-tuple half is COSMETIC — dead code, see below)
- **Verified**: CORRECTED by review 2026-09-03 — the legacy 3-tuple decoder is unreachable for any node-written snapshot, so it is not an interop requirement; only the version-1 envelope is
- **Deviation**: MUST-INHERIT — the `[1, extLedgerState]` envelope is what a real node writes and loads, so it is interoperability-fixed; only the unreachable legacy 3-tuple branch is free to omit.
- **Compatibility class**: BYTE-FORMAT for the version-1 envelope `[1, extLedgerState]`; INTERNAL (dead code) for the 3-tuple branch, which a reimplementation need not implement at all
- **Specified by**: `ouroboros-consensus/ouroboros-consensus-cardano/cddl/disk/ledger/stateFile.cddl` — `ledgerStateSnapshot = [snapshotEncodingVersion1, extLedgerState]`, `snapshotEncodingVersion1 = 1`, `extLedgerState = [ledgerState, headerState]`. The legacy 3-tuple is **absent** from the specification, which is consistent with the correction below.
- **Applies to**: the current format. The legacy branch nominally covers pre-UTxO-HD `state` files, but see Behaviour: no node ever wrote one at a path this decoder can reach.
- **Behaviour**: The current `state` file is CBOR `[1, <extLedgerState>]` (a 2-element list: version number `1`, then `[ledgerState, headerState]`), produced by `encodeVersion`/`encodeL`. `decodeLBackwardsCompatible` additionally accepts a pre-versioning format, detected by peeking the CBOR token type: a list of length exactly 3 is decoded as the legacy triple `[WithOrigin (RealPoint blk), Word64 chainLength, ledgerState]`, with the first two fields decoded and discarded. Any other list length, or a non-list token, fails outright. **That branch is unreachable for real data.** `decodeLBackwardsCompatible` is only ever reached through `readExtLedgerState` on `<dir>/state` (`Snapshots.hs:377-392`, `V2/InMemory.hs:258`), so it only ever sees a file that lives *inside* a snapshot directory. Every pre-directory snapshot is a flat file, and a flat file is rejected as `ReadSnapshotIsLegacy` at `InMemory.hs:244-245` before any read of `state` happens (STO-23). No node version ever wrote a *directory* snapshot containing the pre-versioning 3-tuple. The branch is therefore dead for node-written data.
- **Naive-implementation trap**: The trap is the reverse of what this finding originally claimed. Implementing the 3-tuple decoder is **not** required for read-compatibility with old nodes — reaching it requires a hand-built input no node produces — so effort spent on it buys nothing, and reasoning from its existence to "old snapshots are directories with a 3-tuple `state`" is wrong. The real requirement is narrower and still easy to miss: the outer envelope is a 2-element list whose first element is the *version number* `1`, not the ledger state itself, and `decodeVersionWithHook`'s "list length 2 always means the new format" rule is what makes the peek-and-branch sound in the first place.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/Snapshots.hs:455-505` (`encodeL`/`decodeLBackwardsCompatible`) and the general mechanism `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Util/Versioned.hs:92-163` (`encodeVersion`/`decodeVersionWithHook`):
  ```haskell
  encodeVersion vn encodedA = mconcat [ encodeListLen 2, encode vn, encodedA ]
  ...
  decodeOldFormat (Just 3) = do
    _ <- withOriginRealPointToPoint <$> decodeWithOrigin (decodeRealPoint @blk decodeHash)
    _ <- Dec.decodeWord64
    decodeLedger
  decodeOldFormat mbListLen = fail $ "decodeSnapshotBackwardsCompatible: invalid start " <> show mbListLen
  ```
  For the unreachability: the only caller is `readExtLedgerState` on `<dir>/state` (`ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/Snapshots.hs:377-392`, invoked from `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/V2/InMemory.hs:258`), and the flat-file rejection that precedes it is `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/V2/InMemory.hs:244-245`.
- **Consequence if wrong**: getting the version-1 envelope wrong means no snapshot written by a real node can be loaded (and none written by the reimplementation can be loaded by a real node), forcing replay from genesis. Getting the 3-tuple branch wrong, or omitting it, has **no consequence** on node-written data.
- **Test vector**: Current file = `[1, [<ledgerState>, <headerState>]]` — outer CBOR array of length 2, first element the unsigned integer `1` (`0x82 0x01 0x82 …`) → decodes via the version-1 path, and is the only shape `stateFile.cddl` admits. The legacy shape (outer list length 3, first two elements discarded) decodes if handed to `decodeLBackwardsCompatible` directly, but **cannot be reached from a snapshot directory on disk**: place it at `ledger/<n>/state` and it decodes; place it at `ledger/<n>` as a flat file — the only way any node ever wrote it — and `loadSnapshot` fails with `ReadSnapshotIsLegacy` before opening it. Ground truth: `Ouroboros.Consensus.Util.Versioned`'s own Haddock plus `ouroboros-consensus/test/consensus-test/Test/Consensus/Util/Versioned.hs`.
- **Existing golden data**: `ouroboros-consensus/test/consensus-test/Test/Consensus/Util/Versioned.hs` (round-trip property tests for the versioning scheme itself, not a specific legacy-snapshot fixture).

---

### STO-25: Ledger snapshot `meta.checksum` is `crcOfConcat(state-CRC, tables-CRC)` — CRC-32 of the **decimal ASCII concatenation** of the two CRC values, not a byte-concatenation hash or a proper CRC-combine
- **Severity**: INTEROP (re-graded on 2026-09-03 per the review and the severity rule in conformance/README.md: a storage-format error means the node cannot read its own database, or one another tool wrote — a local or interop failure, not a chain divergence.)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `crcOfConcat`'s decimal-ASCII intermediate is the checksum a real node verifies, and every "better" CRC combine yields a different, rejected value.
- **Compatibility class**: BYTE-FORMAT
- **Applies to**: all node versions using the current (post-UTxO-HD) `meta` JSON format
- **CRC variant, settled**: the primitive underneath `computeCRC` is **zlib CRC-32** — reflected polynomial `0xEDB88320`, init `0xFFFFFFFF`, final xor `0xFFFFFFFF`, i.e. identical to Python's `zlib.crc32`. `System.FS.CRC` in `fs-api 0.4.0.0` defines `computeCRC = coerce Digest.crc32`, `updateCRC = coerce (flip Digest.crc32Update)` and `initCRC = crc32 []` (= 0) over `import qualified Data.Digest.CRC32 as Digest` (`fs-api/src/System/FS/CRC.hs:24, 39-46`); that module comes from `digest-0.0.2.1`, whose package configuration declares `extra-libraries: z`, and the compiled interface references `Data.Digest.CRC32` and not the package's separate `CRC32C` module. This settles the one question the original pass left open — it is **not** CRC-32C. Residual caveat: the `digest` package's own source is not in the local cabal cache, so the identification rests on the module name, the zlib linkage, and on all four digests in `conformance/vectors/storage/STO-25.json` reproducing under `zlib.crc32`, rather than on reading its C.
- **Behaviour**: `crcOfConcat crc1 crc2` does **not** concatenate the `state`/`tables` file bytes and CRC that, and does **not** use a standard CRC-32 "combine" (polynomial-arithmetic) operation either. It renders each `Word32` CRC as **decimal ASCII digits with no leading zeros and no separator** (`Data.ByteString.Builder.word32Dec`), concatenates those two ASCII strings, and computes a fresh CRC-32 over the resulting ASCII byte string. This is an easy detail to get catastrophically wrong because every "obvious" implementation (concatenate raw file bytes and CRC once; concatenate the two 4-byte big-endian CRC values and CRC that; use `zlib`'s `crc32_combine`) produces a *different*, non-matching result.
- **Naive-implementation trap**: Any of: (a) computing a single CRC-32 over `state_bytes <> tables_bytes`; (b) concatenating the two CRCs as raw 4-byte big-endian binary and hashing that; (c) using a CRC-combine algorithm that mathematically merges two CRCs given the second input's length (the standard `zlib`/`boost` technique) — none of these match. The actual algorithm goes through a *decimal-text* intermediate representation.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Util/CRC.hs:20-26`
  ```haskell
  crcOfConcat :: CRC -> CRC -> CRC
  crcOfConcat crc1 crc2 =
    computeCRC $
      BSL.toStrict $
        BS.toLazyByteString $
          (BS.word32Dec $ getCRC crc1)
            <> (BS.word32Dec $ getCRC crc2)
  ```
  Used at write time in `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/V2/InMemory.hs:223` (`snapshotChecksum = maybe crc1 (crcOfConcat crc1) crc2`) and verified at read time at `InMemory.hs:269` (`computedCRC = crcOfConcat checksumAsRead crcTables`), also used identically by the LSM backend (`ouroboros-consensus/src/ouroboros-consensus-lsm/Ouroboros/Consensus/Storage/LedgerDB/V2/LSM.hs:471`).
- **Consequence if wrong**: every snapshot a reimplementation writes will fail a real node's checksum verification (and vice versa) even if the `state`/`tables` file contents are byte-identical — a subtle, high-severity interop bug that would only surface as mysterious `ReadSnapshotDataCorruption` errors.
- **Test vector**: `conformance/vectors/storage/STO-25.json`, now **VERIFIED**: all four digests reproduce under `zlib.crc32` — `crc32("3054198962596069104") = 2516804925` (the true answer for `crc1 = 305419896`, `crc2 = 2596069104`), against the big-endian raw-byte distractor `2824484003` and the little-endian one `2256707051`, plus `crc32("1234") = 2615402659`. Worked by hand: `crc1 = 0x00000042` (decimal `66`), `crc2 = 0x00000007` (decimal `7`) → ASCII bytes `"667"` (no padding — `66` then `7` as text, **not** `"0000006600000007"`) → `snapshotChecksum = crc32("667") = 3993400394`. Ground truth: `python3 -c "import zlib; print(zlib.crc32(b'667'))"`.
- **Existing golden data**: `conformance/vectors/storage/STO-25.json` (status VERIFIED, computed locally). No checked-in binary snapshot fixture exists. `ouroboros-consensus-cardano/src/unstable-snapshot-conversion/Ouroboros/Consensus/Cardano/SnapshotConversion.hs:208-222` uses the identical `crcOfConcat` function for `snapshot-converter`, confirming this is the one true algorithm across all tooling, not an accident of one backend.

---

### STO-26: `snapshotTooRecent` startup check is EBB-aware and asymmetric (`>=` vs `>`), and it silently **deletes** the offending temporary snapshot
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — which of its own snapshots a node resumes from, and which it cleans up, is local startup policy.
- **Compatibility class**: INTERNAL — which of its own snapshots a node is willing to resume from at startup, and which it cleans up, is local policy. Reclassified from OBSERVABLE-BEHAVIOUR by the review of 2026-09-03; the directory-name grammar these decisions operate on *is* BYTE-FORMAT and is stated separately in STO-43, and the "never delete a suffixed snapshot" rule is STO-30.
- **Applies to**: all node versions
- **Behaviour**: A candidate snapshot named `dsNumber` (the slot number it claims to represent) is rejected as "too recent" relative to the replay goal (the ImmutableDB tip) as follows: if the replay goal's block is *not* an EBB, reject when `dsNumber > goalSlot`; if the replay goal's block *is* an EBB, reject when `dsNumber >= goalSlot` (`>=`, not `>`) — because an EBB shares its `SlotNo` with the regular block immediately after it (STO-04), so a snapshot named after that shared slot number is ambiguous between "the EBB itself" (fine) and "the EBB's successor" (not yet immutable) and is conservatively always rejected. Critically, when a *temporary* (unsuffixed) snapshot fails this check, `deleteSnapshotIfTemporary` is called on it — it is permanently removed from disk, not just skipped for this run.
- **Naive-implementation trap**: Using a uniform `>` (or `>=`) comparison regardless of whether the replay goal is an EBB, and/or leaving a rejected-as-too-recent snapshot on disk instead of deleting it (which a real node does, matching its general policy of deleting *unsuffixed* snapshots that fail to load for basically any reason except "legacy format" or "missing/mismatched metadata", see STO-23).
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/API.hs:571-576, 600-605`
  ```haskell
  snapshotTooRecent :: DiskSnapshot -> Bool
  snapshotTooRecent s = case pointSlot replayGoal of
    Origin -> True
    At p -> case replayGoalIsEBB of
      IsEBB -> dsNumber s >= unSlotNo p
      IsNotEBB -> dsNumber s > unSlotNo p
  ...
  tryNewestFirst acc (s : ss) =
    if snapshotTooRecent s
      then do
        deleteSnapshotIfTemporary snapManager s
        traceWith snapTracer . InvalidSnapshot s $ InitFailureTooRecent s replayGoal
        tryNewestFirst (acc . InitFailure s (InitFailureTooRecent s replayGoal)) ss
  ```
- **Consequence if wrong**: (a) accepting a snapshot that's actually ahead of the immutable tip (replaying blocks that don't exist yet in the ImmutableDB, a hard error/crash downstream), or (b) leaving stray unusable snapshots on disk that a real node would have cleaned up, causing disk-usage and startup-time divergence from a real node across repeated restarts.
- **Test vector**: ImmutableDB tip is an EBB at slot 100; a temporary snapshot named `100` exists: it is rejected (`>=`) and **deleted**, even though (in this specific case) it might validly be the EBB's own state — the real node accepts the false-positive-rejection risk deliberately ("EBBs are rare enough for this not to matter", per the source comment) rather than trying to disambiguate.
- **Existing golden data**: `ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/LedgerDB/OnDisk.hs:426` (`MockTooRecent` in the model) — property-based, not fixed bytes.

---

### STO-27: Mithril/default snapshot policy recently changed (breaking): interval `40·k` slots with **offset 0**, replacing the older fixed `432,000`-slot interval with a `388,800`-slot offset
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-03 — the new policy is in **no release tag**, not in "4.0.0.0"; the changelog path was wrong; and snapshots are named after the greatest immutable slot strictly *before* each grid point, not after the grid slot
- **Deviation**: MUST-INHERIT — Mithril compares the snapshot slot grid across nodes, so Bean must match the interval and offset of whichever release it targets; only the choice of target release is free.
- **Compatibility class**: OBSERVABLE-BEHAVIOUR — version-dependent, must match the exact node version being emulated. This is one of the few genuinely observable behaviours in this catalogue: `docs/website/contents/references/consensus_configuration.md:239` states that nodes sharing an interval and offset snapshot the same slots, and that Mithril compares snapshots across nodes.
- **Applies to**: **version-dependent, and the new policy is unreleased at this commit.** ouroboros-consensus commit `4c27a8a4f` ("Take Mithril snapshots every 40*k slots with no offset", authored 2026-08-07, committed 2026-08-14) changed the default. That commit is an ancestor of the reviewed HEAD but is contained in **no release tag**: `git tag --contains 4c27a8a4f` is empty, and `git merge-base --is-ancestor 4c27a8a4f release-ouroboros-consensus-4.0.0.0` exits non-zero. At the 4.0.0.0 tag, `Snapshots.hs:645-646` still reads `sfaInterval = unsafeNonZero 432_000` and `sfaOffset = 388_800`. So **every released consensus up to and including 4.0.0.0 carries the old policy**, and the reviewed checkout — 136 commits past that tag — carries the new one. Which released version first ships the new policy **cannot be determined offline**: cardano-node master pins `ouroboros-consensus ^>= 4.1` (`cardano-node/cardano-node.cabal:179`), and no 4.1 source or changelog is on disk. Do not read "this checkout is 4.0.0.0" as "release 4.0.0.0 behaves like this"; that inference is what the original finding got wrong.
  Both interval and offset (and the retention count and rate limit) are operator-overridable via `LedgerDB.SnapshotInterval`, `LedgerDB.SlotOffset`, `LedgerDB.NumOfDiskSnapshots` and `LedgerDB.RateLimit`, plus the deprecated top-level `SnapshotInterval` (`cardano-node/src/Cardano/Node/Configuration/POM.hs:489-527`), so the default is a default, not a constant.
- **Behaviour**: The snapshot policy places a **grid** of slots at `offset + n·interval` and, for each grid point, snapshots the last immutable state whose slot falls strictly before it. The old (released) default is `sfaInterval = 432_000`, `sfaOffset = 388_800` — one snapshot per Shelley epoch. The new (unreleased at this commit) default is `sfaInterval = 40·k` resolved through `resolveSnapshotInterval`, `sfaOffset = 0` — on mainnet `40·k = 86400`, five snapshots per Shelley epoch. Both are then filtered by a rate limit (`sfaRateLimit`, default 10 minutes: at most one of the qualifying slots survives) and by the requirement that the state be immutable (STO-28). Because `86400 = 432000/5`, some snapshots under both policies fall near the same epoch boundaries, but the cadences and the specific slots differ.
- **Naive-implementation trap**: Hardcoding either policy without checking which cardano-node release is being targeted for conformance — a reimplementation validated against a node built from consensus master (new policy) would mis-time snapshots relative to any released node (old policy). The second trap is treating the grid slots as snapshot names; see the test vector.
- **Evidence**: `changelog.d/20260807_165141_javier.sagredo_mithril_snapshot_policy_40k.md` — at the **repository root**, not under `ouroboros-consensus/` as originally cited ("### Breaking — The Mithril snapshot policy ... now takes a snapshot every `40 * k` slots with no offset, instead of every 432,000 slots with an offset of 388,800."), the current implementation `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/Snapshots.hs:664-682` (`mithrilSnapshotPolicyArgs`, `sfaOffset = 0`), `resolveSnapshotInterval` at `Snapshots.hs:638-642`, and the selector itself at `Snapshots.hs:724-735`:
  ```haskell
  -- > candidateSlot < offset + n * interval <= nextSlot
  shouldTakeSnapshot candidateSlot nextSlot
    | nextSlot < sfaOffset = Nothing
    | candidateSlot < sfaOffset + n * SlotNo interval = Just candidateSlot
    | otherwise = Nothing
   where n = SlotNo $ unSlotNo (nextSlot - sfaOffset) `div` interval
  ```
- **Consequence if wrong**: for conformance testing against a specific cardano-node version, snapshotting at the wrong slots is directly observable (different `ledger/<slot>` directory names) and is exactly what Mithril compares across nodes, even though it does not affect chain validity.
- **Test vector**: mainnet, `k=2160`, so `40·k = 86400`. The snapshot is named after the **greatest immutable slot strictly less than** the grid point, not after the grid point itself — the selector returns `candidateSlot`, the slot on the *near* side of the boundary. New policy: for each `n`, the directory is `<s>` where `s` is the greatest immutable slot with `s < 86400·n`. Old policy: the greatest immutable slot with `s < 388800 + 432000·n`. Only on a chain with a block in every slot do these coincide with `86400·n` and `388800 + 432000·n`; on mainnet they never do. Subject in both cases to the rate limit and to only immutable states being eligible (STO-28). Ground truth: `ouroboros-consensus`'s own git history around commit `4c27a8a4f` for the prior constants; `git show release-ouroboros-consensus-4.0.0.0:…/Snapshots.hs` for the released values.
- **Existing golden data**: NONE (behavioural, not a disk fixture); `docs/website/contents/references/consensus_configuration.md:227-263` documents only the *current* (unreleased) policy in prose.

---

### STO-28: Which ledger state gets snapshotted: only states that survive pruning the *volatile suffix* (k or Peras-weight based, see STO-32), then a grid-selector over the remaining immutable slots, with EBB-duplicate slots removed
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — snapshotting a state chain selection could still roll back changes the ledger state Bean resumes from after a restart, and the selected slot set is Mithril-visible besides.
- **Compatibility class**: OBSERVABLE-BEHAVIOUR — *which* slots get snapshotted is compared across nodes by Mithril (`docs/website/contents/references/consensus_configuration.md:239`), so it is externally visible in the same sense as STO-27.
- **Applies to**: all node versions (V2 backend)
- **Behaviour**: `implTryTakeSnapshot` first computes `immutableStates` by taking the current `LedgerSeq` and dropping exactly the volatile suffix (`AS.dropNewest (AS.length (volSuffix states)) states`, where `volSuffix` uses the same k/Peras-weight rule as chain selection's `takeVolatileSuffix`, see STO-32). It builds the candidate slot list from these states' tips, deduplicating via `nubOrd` — necessary because an EBB and its successor share a `SlotNo` (STO-04) and would otherwise appear twice. `onDiskSnapshotSelector` (STO-27's grid + rate limit) picks a subset of these slots; for each selected slot, the `LedgerSeq` is pruned so its anchor is exactly that slot's state, and *that* anchor state is what gets written to disk.
- **Naive-implementation trap**: Snapshotting the current chain tip (or "the state k blocks back") without first deduplicating EBB-sharing slots, or without going through the same volatile-suffix computation chain selection itself uses (a reimplementation with a slightly different/independent "which states are immutable" computation could snapshot a state that chain selection would still consider rollback-able, corrupting the LedgerDB's core safety invariant that only immutable states are ever snapshotted).
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/V2.hs:343-395`
  ```haskell
  lseq@(LedgerSeq immutableStates) <- atomically $ do
    LedgerSeq states <- readTVar $ ldbSeq env
    volSuffix <- getVolatileSuffix (ldbGetVolatileSuffix env)
    pure $ LedgerSeq $ AS.dropNewest (AS.length (volSuffix states)) states
  let immutableSlots =
        nubOrd . mapMaybe (withOriginToMaybe . getTipSlot . state) $
          AS.anchor immutableStates : AS.toOldestFirst immutableStates
      snapshotSlots = onDiskSnapshotSelector (ldbSnapshotPolicy env) SnapshotSelectorContext{..}
  Monad.forM snapshotSlots $ \slot -> do
    let pruneStrat = LedgerDbPruneBeforeSlot (slot + 1)
    (slot,) <$> (duplicateStateRef $ anchorHandle $ snd $ prune pruneStrat lseq)
  ```
- **Consequence if wrong**: snapshotting a non-immutable (rollback-able) state is a correctness bug (the LedgerDB's core invariant assumes every snapshot corresponds to an immutable block, per the module doc in `Snapshots.hs`), risking loading an already-invalidated state after a crash+restore.
- **Test vector**: A chain with an EBB at slot 100 immediately followed by a regular block also reporting tip slot 100: `immutableSlots` contains `100` exactly once (not twice), even though both the EBB state and the regular-block state individually have `getTipSlot = 100`.
- **Existing golden data**: NONE fixed; behaviour covered by `ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/LedgerDB/OnDisk.hs`'s property tests at a model level.

---

### STO-29: `NumOfDiskSnapshots` default is 2, specifically to survive an interrupted write (snapshots are never `fsync`ed)
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the retention count is an operator knob, and keeping more snapshots only widens the crash-recovery envelope.
- **Compatibility class**: INTERNAL — the retention count is an operator-configurable local knob (`LedgerDB.NumOfDiskSnapshots`, and the deprecated top-level `NumOfDiskSnapshots`, at `cardano-node/src/Cardano/Node/Configuration/POM.hs:499, 510`), so a second implementation choosing a different default is conformant. Reclassified from OBSERVABLE-BEHAVIOUR by the review of 2026-09-03.
- **Applies to**: all node versions (`spaNum = NumOfDiskSnapshots 2` in `mithrilSnapshotPolicyArgs`)
- **Behaviour**: `trimSnapshots` deletes only *temporary* (unsuffixed) snapshots, oldest-first, keeping at most `onDiskNumSnapshots` of them. The documented rationale for defaulting to 2 rather than 1 is explicit: since snapshot writes are not `fsync`'d, a write that's interrupted mid-way (crash, power loss) could leave a corrupt newest snapshot; keeping the previous one intact means startup can still fall back to it (via STO-23's checksum-failure-deletes-and-retries-older logic) instead of replaying from genesis.
- **Naive-implementation trap**: Trimming eagerly to 1 "to save disk space", or trimming *before* the new snapshot write is confirmed complete (rather than only trimming after a successful write, per `write` in `V2.hs`'s `implTryTakeSnapshot` calling `trimSnapshots` only after `takeSnapshot` succeeds) — either changes the crash-safety envelope a real node provides.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/Snapshots.hs:410-430` (`trimSnapshots`, "We only trim temporary snapshots") and doc at `Snapshots.hs:538-548`:
  ```
  * @1@: Delete the previous snapshot immediately after writing the next
         Dangerous policy: if for some reason the deletion happens before
         the new snapshot is written entirely to disk (we don't @fsync@),
         we have no choice but to start at the genesis snapshot on the
         next startup.
  ```
  Trim only happens post-write in `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/V2.hs:404` (`Monad.void $ trimSnapshots snapManager (ldbSnapshotPolicy env)`, inside `write`, after `takeSnapshot`).
- **Consequence if wrong**: reduced crash resilience (forced genesis replay after a crash during snapshot write) if `spaNum` is set/interpreted as 1, or disk-usage divergence from a real node's retention if trimmed at the wrong point in the write sequence.
- **Test vector**: With `spaNum=2` and two existing temporary snapshots `A < B`, taking a new snapshot `C` results in `{B, C}` on disk (`A` deleted) — never a moment where fewer than the pre-existing count minus the trim overlap is present, because trim runs strictly after the new write completes.
- **Existing golden data**: NONE.

---

### STO-30: Suffixed ("named") snapshots are permanent — exempt from both interval-based trimming and automatic deletion on load failure
- **Severity**: COSMETIC
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — which of its own snapshots a node declines to delete is local retention policy; the naming grammar the rule keys on is not (STO-43).
- **Compatibility class**: INTERNAL for the *retention rule* — which of its own snapshots a node declines to delete is a local policy. The grammar the rule keys on (`<decimal>[_<suffix>]`) is BYTE-FORMAT and is stated separately in STO-43, because a reimplementation that names snapshots differently is invisible to a real node and vice versa. Reclassified from OBSERVABLE-BEHAVIOUR by the review of 2026-09-03.
- **Applies to**: all node versions
- **Behaviour**: `diskSnapshotIsPermanent = isJust . dsSuffix` — any snapshot directory named `<slot>_<suffix>` (e.g. `4492799_last_Byron`) is never touched by `trimSnapshots` (which filters to `diskSnapshotIsTemporary` first) and never auto-deleted by the startup-load failure paths (STO-23/STO-26's `deleteSnapshotIfTemporary` is a no-op for permanent snapshots — see its guard `when (diskSnapshotIsTemporary ss) $ ...`).
- **Naive-implementation trap**: Applying the same retention/cleanup logic uniformly to every snapshot directory regardless of whether its name has a suffix — this would delete operator-pinned snapshots (a data-loss bug from the operator's point of view) that a real node deliberately protects.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/Snapshots.hs:289-297, 319-329`
  ```haskell
  diskSnapshotIsPermanent :: DiskSnapshot -> Bool
  diskSnapshotIsPermanent = isJust . dsSuffix
  diskSnapshotIsTemporary :: DiskSnapshot -> Bool
  diskSnapshotIsTemporary = not . diskSnapshotIsPermanent
  ...
  defaultDeleteSnapshotIfTemporary ... ss =
    when (diskSnapshotIsTemporary ss) $ void $ try @m @SomeException $ do ...
  ```
- **Consequence if wrong**: data loss of operator-pinned snapshots in a reimplementation that doesn't honour the suffix convention.
- **Test vector**: `ledger/4492799_last_Byron/` exists alongside two temporary snapshots older than the retention count: `trimSnapshots` never removes `4492799_last_Byron`, no matter how old or how many temporary snapshots accumulate.
- **Existing golden data**: NONE.

---

### STO-31: `SnapshotBackend` metadata tag still accepts legacy `"utxohd-lmdb"` even though the LMDB/V1 backend code has been removed from this tree
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-03 — the backend-mismatch check is at `V2/InMemory.hs:249-253`, not `163-166` (which is the `tables` writer); the JSON field types are now stated
- **Deviation**: MUST-INHERIT — the tolerant `"utxohd-lmdb"` tag must be parsed rather than rejected: hardening the metadata codec makes Bean refuse `meta` files a real node reads without complaint.
- **Compatibility class**: BYTE-FORMAT / INTEROP
- **Applies to**: the reviewed checkout (136 commits past the `4.0.0.0` tag) has no `LedgerDB/V1` module and no LMDB backend implementation under `Storage/LedgerDB/`; only `V2` (in-memory) and (in a separate sublibrary, `ouroboros-consensus-lsm`) LSM exist. Yet the `SnapshotMetadata`/`SnapshotBackend` JSON codec still round-trips the string `"utxohd-lmdb"` to/from a `UTxOHDLMDBSnapshot` constructor.
- **Behaviour**: `snapshotBackend` in `meta` JSON is one of `"utxohd-mem"`, `"utxohd-lmdb"`, `"utxohd-lsm"`. `loadSnapshot` (V2/InMemory backend) rejects any snapshot whose `meta` doesn't say `"utxohd-mem"` (`MetadataBackendMismatch`) — so an LMDB-tagged snapshot is recognised as a *valid, parseable tag* but cannot actually be *loaded* by any backend present in this tree; it exists purely so the `SnapshotMetadata` JSON codec doesn't error out on old metadata files (or files produced by external tooling still emitting that tag) and so `snapshot-converter`-style tooling can identify the format without crashing.
- **Naive-implementation trap**: Treating `"utxohd-lmdb"` as evidence that an LMDB backend must be implemented for full parity — as of this tree, it's a recognised-but-unimplementable enum value from this repo's own perspective, evidence of a still-supported-in-metadata-only historical format rather than a live code path.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/Snapshots.hs:212-262` (the `SnapshotMetadata` Aeson instances and the `SnapshotBackend` enum including `UTxOHDLMDBSnapshot`) and the backend-mismatch check at `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/V2/InMemory.hs:249-253` — the originally cited `InMemory.hs:163-166` is inside `implTakeHandleSnapshot`, which writes the `tables` file and has nothing to do with backend tags:
  ```haskell
  Monad.when (snapshotBackend snapshotMeta /= UTxOHDMemSnapshot) $
    throwE $ InitFailureRead $ ReadMetadataError (snapshotToMetadataPath ds) MetadataBackendMismatch
  ```
  Confirmed no `V1`/LMDB implementation directory exists: `find .../Storage -iname "*LMDB*"` and `find .../Storage/LedgerDB -maxdepth 1` show only `V2*`/`Args.hs`/`API.hs`/`Forker.hs`/`Snapshots.hs`/`TraceEvent.hs` (no `V1.hs`).
- **Consequence if wrong**: a reimplementation that refuses to even *parse* `meta` files with `"utxohd-lmdb"` (treating it as an unknown/invalid tag) diverges from real cardano-node's tolerant metadata codec, even though neither can actually *load* such a snapshot's tables in this tree.
- **Test vector**: `meta` JSON `{"backend":"utxohd-lmdb","checksum":123,"tablesCodecVersion":1}` parses successfully as `SnapshotMetadata{snapshotBackend=UTxOHDLMDBSnapshot,...}`, but `loadSnapshot` for the V2 in-memory backend then immediately fails with `MetadataBackendMismatch`. Field types matter and are easy to get wrong: `checksum` is a JSON **number**, not a string (a `Word32` rendered by Aeson), and `tablesCodecVersion` must be exactly `1` — the parser reads it with `o .: "tablesCodecVersion"` and any other value is rejected (`Snapshots.hs:218-221, 235, 243`). Key order in the object is not significant.
- **Existing golden data**: NONE, and no in-tree specification covers the `meta` JSON — it is one of the formats resting on the Haskell alone.

---

### STO-32: ChainDB `addBlock` decision ladder: older-than-immutable-tip → already-in-VolatileDB → known-invalid → else write+select, each with distinct disk/no-disk and punish/no-punish effects
- **Severity**: VALIDITY (re-graded on 2026-09-03 per the review and the severity rule in conformance/README.md: a storage-format error means the node cannot read its own database, or one another tool wrote — a local or interop failure, not a chain divergence.)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the ladder's disk/no-disk distinctions are in-process values; the only externally visible half is branch (3)'s peer punishment, and over-punishing costs honest peers rather than changing any verdict.
- **Compatibility class**: INTERNAL, **except** the punishment branch. `AddBlockPromise` and `deliverWrittenToDisk` are in-process values — nothing outside the node sees whether a block was written this time or was already there. The one externally visible effect is `InvalidBlockPunishment.enact ... BlockItself` on branch (3) (`ChainSel.hs:430-434`), which disconnects the sending peer; that half is OBSERVABLE-BEHAVIOUR and properly belongs with the ChainSync-client findings. Reclassified from a blanket OBSERVABLE-BEHAVIOUR by the review of 2026-09-03.
- **Applies to**: all node versions
- **Behaviour**: `chainSelSync` for `ChainSelAddBlock` checks, strictly in this order: (1) is the header older-than-or-equal-to the immutable tip by block number (STO-33)? → ignored, **not written to VolatileDB at all**, `deliverWrittenToDisk False`. (2) is the block hash already a VolatileDB member? → ignored (no rewrite), `deliverWrittenToDisk True` (it's already durably on disk from before). (3) is the block hash in the invalid-block cache (`cdbInvalid`)? → ignored, not written, **and the sender is punished** (`InvalidBlockPunishment.BlockItself`, since we only know it's invalid because *this exact hash* was previously judged invalid, not because of a prefix). (4) otherwise: write to VolatileDB, then run chain selection.
- **Naive-implementation trap**: Collapsing cases (1)/(2)/(3) into a single "reject duplicate/bad block, don't punish" branch — case (3) is the *only* one of the three "ignore" branches that punishes the sender, and only cases (1)/(3) skip the disk write (case (2) reports `True` for "written" even though nothing was written *this time*, because it already exists).
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/ChainSel.hs:410-455`
  ```haskell
  if
    | olderThanImmTip hdr immBlockNo -> do
        lift $ traceWith addBlockTracer $ IgnoreBlockOlderThanImmTip (blockRealPoint b)
        lift $ deliverWrittenToDisk False
    | isMember (blockHash b) -> do
        lift $ traceWith addBlockTracer $ IgnoreBlockAlreadyInVolatileDB (blockRealPoint b)
        lift $ deliverWrittenToDisk True
    | Just (InvalidBlockInfo reason _) <- Map.lookup (blockHash b) invalid -> do
        lift $ traceWith addBlockTracer $ IgnoreInvalidBlock (blockRealPoint b) reason
        lift $ deliverWrittenToDisk False
        lift $ InvalidBlockPunishment.enact blockPunish InvalidBlockPunishment.BlockItself
    | otherwise -> do
        ...
        lift $ VolatileDB.putBlock cdbVolatileDB b
        lift $ deliverWrittenToDisk True
        chainSelectionForBlock cdb (BlockCache.singleton b) hdr blockPunish
  ```
- **Consequence if wrong**: wrong `AddBlockPromise` results (`blockWrittenToDisk`/whether chain selection even ran) observable by callers, and wrong peer-punishment behaviour for resent-known-invalid blocks vs. other ignored cases.
- **Test vector**: Resend a block hash already recorded invalid (from a prior chain-selection failure): promise resolves with `blockWrittenToDisk = False`, no new chain selection, and the punishment action fires exactly once per resend (not once total).
- **Existing golden data**: `ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/ChainDB/StateMachine.hs` (model covers `addBlock` outcomes at a high level).

---

### STO-33: `olderThanImmTip` compares `BlockNo`, not `SlotNo` — with an explicit EBB carve-out for the "shares block number with predecessor" case
- **Severity**: VALIDITY (re-graded on 2026-09-03 per the review and the severity rule in conformance/README.md: a storage-format error means the node cannot read its own database, or one another tool wrote — a local or interop failure, not a chain divergence.)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — what a node keeps in its own volatile storage is local, but the EBB carve-out is a leniency to preserve rather than a strictness to add: dropping it stalls recovery after VolatileDB loss.
- **Compatibility class**: INTERNAL — `olderThanImmTip` decides only what a node keeps in its own volatile storage; peers cannot observe the decision. Reclassified from OBSERVABLE-BEHAVIOUR by the review of 2026-09-03. The EBB carve-out affects local recovery, not agreement about the chain.
- **Applies to**: all node versions
- **Behaviour**: A newly-added block/header is rejected as "too old to ever matter" iff its `BlockNo` is weakly less-than-or-equal to the current immutable tip's `BlockNo` — **except** when the header is an EBB whose `BlockNo` exactly equals the immutable tip's `BlockNo` (EBBs share their block number with the block *before* them, per Byron-era convention), in which case it is *not* rejected. The doc comment gives the concrete scenario: after VolatileDB corruption wipes everything, the immutable tip becomes the chain tip; re-adding the EBB that historically followed it (same `BlockNo` as the now-tip) must still be accepted.
- **Naive-implementation trap**: Comparing `SlotNo` instead of `BlockNo` (an easy mistake since "too old" intuitively sounds slot-based) — this gets the EBB case backwards, since an EBB's `SlotNo` equals its *successor's* `SlotNo` (STO-04), not its predecessor's, so a slot-based check would need the *opposite* special case from the real block-number-based one.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/ChainSel.hs:553-579`
  ```haskell
  olderThanImmTip hdr immBlockNo
    | NotOrigin bNo == immBlockNo
    , headerToIsEBB hdr == IsEBB =
        False
    | otherwise =
        NotOrigin bNo <= immBlockNo
   where bNo = blockNo hdr
  ```
- **Consequence if wrong**: either rejecting a legitimate EBB re-add after VolatileDB corruption (stalling recovery), or accepting genuinely-too-old blocks (unbounded VolatileDB growth from re-added ancient blocks) if the wrong field/direction is used.
- **Test vector**: Immutable tip is regular block with `BlockNo 41` (whatever `SlotNo`); an EBB with `BlockNo 41` (by convention) arrives: accepted (`False` from `olderThanImmTip`). A regular block with `BlockNo 41` arrives: rejected (`NotOrigin 41 <= NotOrigin 41` is `True`).
- **Existing golden data**: `ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/ChainDB/StateMachine.hs` (model-level).

---

### STO-34: Invalid-block "poisoning" of descendants is implicit (candidate-chain truncation), not an explicit transitive mark of every descendant hash
- **Severity**: VALIDITY (re-graded on 2026-09-03 per the review and the severity rule in conformance/README.md: a storage-format error means the node cannot read its own database, or one another tool wrote — a local or interop failure, not a chain divergence.)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the shape and size of the invalid-block cache is a local data-structure choice, since truncation and eager transitive marking select the same chain.
- **Compatibility class**: INTERNAL — the shape and size of the invalid-block cache is a local data-structure choice; the finding's own "consequence" (a differently-sized `cdbInvalid`) is visible only through a diagnostic surface. Reclassified from OBSERVABLE-BEHAVIOUR by the review of 2026-09-03.
- **Applies to**: all node versions
- **Behaviour**: When ledger validation of a candidate chain fails at block `pt`, only `pt`'s own hash is inserted into `cdbInvalid` (`addInvalidBlock`, keyed by that one hash + its slot). Blocks that build *on top of* `pt` are never individually recorded as invalid. Instead, every time a new candidate chain is constructed and considered, `truncateRejectedBlocks` walks it and cuts it off at the first header whose hash is a *member* of the (non-transitively-computed) `cdbInvalid` map — so any candidate containing `pt` gets truncated to end right before `pt`, and is then only kept as a switch candidate if that truncated prefix is still preferred over the current chain. A block whose *parent* is invalid, but whose own hash was never itself run through ledger validation (because the chain got truncated before reaching it), is never added to `cdbInvalid` — it's simply never reachable as part of any candidate that survives truncation.
- **Naive-implementation trap**: Implementing "poisoning" as an eager transitive closure (walking the whole known-successor tree and marking every descendant hash invalid the moment an ancestor is found invalid) — this is both unnecessary (truncation achieves the same practical effect for chain selection) and *not* what happens: if a block "poisoned" this way is later queried directly (not via chain-diff construction), its hash is simply absent from `cdbInvalid`, so — depending on what other code paths consult that map — a reimplementation that eagerly marks descendants could diverge in edge cases (e.g. querying `getIsMember`/served-block status for an unreachable descendant) from a real node that never touched that hash.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/ChainSel.hs:1359-1366` (`addInvalidBlock`, single-hash insert) and `ChainSel.hs:1223-1240` (`truncateRejectedBlocks`, per-candidate truncation on rebuild, not a persistent mark):
  ```haskell
  addInvalidBlock :: ExtValidationError blk -> RealPoint blk -> m ()
  addInvalidBlock e (RealPoint slot hash) = atomically $
    modifyTVar varInvalid $ \(WithFingerprint invalid fp) ->
      WithFingerprint (Map.insert hash (InvalidBlockInfo e slot) invalid) (succ fp)
  ...
  truncateRejectedBlocks cands = do
    invalid <- atomically $ readTVar varInvalid
    let isRejected hdr = Map.member (headerHash hdr) (forgetFingerprint invalid)
        newCandidates = map (Diff.takeWhileOldest (not . isRejected) . fst) cands
    ...
  ```
- **Consequence if wrong**: a reimplementation using eager transitive marking would grow `cdbInvalid` far larger than a real node's for the same input sequence (observable via any diagnostic/introspection surface exposing the invalid-block set size), and would prune it differently under STO-22's slot-based GC (since it now contains many more, possibly much-older-slotted, entries).
- **Test vector**: Chain `A -> B(invalid) -> C -> D`, delivered as one candidate. Only `B`'s hash lands in `cdbInvalid` after validation fails at `B`; `C` and `D`'s hashes are never inserted. If `C` is later resent as the tip of a *different*, otherwise-valid candidate that doesn't include `B` (e.g. a differently-built block at the same height with `C`'s exact bytes reused as a sibling — contrived, but illustrates the mechanism) it would be validated fresh, not short-circuited by a stale poisoned mark.
- **Existing golden data**: `ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/ChainDB/StateMachine.hs`.

---

### STO-35: The `k`-based immutable-tip / volatile-suffix rule is block-*count*-based (`AF.anchorNewest k`) when Peras is inactive, but weight-based when Peras boosts are present
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the documentation citation was wrong: lines 315-323 are the Genesis (`gcfEnableLoP`/`gcfEnableCSJ`) table, not Peras
- **Deviation**: MUST-INHERIT — the volatile-suffix rule decides which block becomes immutable, and therefore the rollback bound a peer's ChainSync server can offer.
- **Compatibility class**: OBSERVABLE-BEHAVIOUR — the rollback bound is protocol-visible: it is what a peer's ChainSync server can and cannot roll back to.
- **Applies to**: all node versions; the weight-based branch only has observable effect once Peras is actually enabled and boosting blocks. The single Peras mention in the configuration reference is `rnFeatureFlags` at `docs/website/contents/references/consensus_configuration.md:56`; the originally cited lines 315-323 are the **Genesis** table (`gcfEnableLoP`, `gcfEnableCSJ`, …) and say nothing about Peras.
- **Behaviour**: `ChainDB.Impl.Query.getCurrentChain` (and hence "what's on the volatile chain fragment vs. what has become immutable") calls `Ouroboros.Consensus.Peras.Weight.takeVolatileSuffix weights k curChain`. `takeVolatileSuffix` special-cases the common case: if the current `PerasWeightSnapshot` has no boosted points at all (`Map.null`), it falls back to plain `AF.anchorNewest (unPerasWeight k)` — the classic "last k blocks" rule. Otherwise, it uses `takeLongestSuffix` against *cumulative weight* (`totalWeightOfFragment`), which can retain a *different number of blocks* than `k` if any of them carry a Peras weight boost — meaning "how many blocks are still rollback-able" is no longer a pure function of block count once Peras boosts exist on the chain.
- **Naive-implementation trap**: Hardcoding "immutable tip = k blocks back from the current tip" as an unconditional invariant. This is byte-for-byte true for every node today (Peras inactive in production), but the codebase's own architecture (and this exact function) already generalizes it to weight-based, so a reimplementation that hardwires block-count semantics will diverge the moment Peras (or any future weight-boost mechanism reusing this same function) is turned on.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/Query.hs:144-158`
  ```haskell
  getCurrentChainLike cdb@CDB{..} getCurChain = do
    weights <- forgetFingerprint <$> getPerasWeightSnapshot cdb
    takeVolatileSuffix weights k <$> getCurChain
   where k = configSecurityParam cdbTopLevelConfig
  ```
  and (outside `Storage/**`, but directly imported/called from it) `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Peras/Weight.hs:361-374`:
  ```haskell
  takeVolatileSuffix snap secParam
    | Map.null $ getPerasWeightSnapshot snap = AF.anchorNewest (unPerasWeight k)
    | otherwise = takeLongestSuffix (totalWeightOfFragment snap) (<= k)
   where k = maxRollbackWeight secParam
  ```
- **Consequence if wrong**: for any reimplementation that never implements Peras, this is currently a non-issue (the `Map.null` fast path is always taken in practice), but it's the exact mechanism that decides "which block moves from volatile to immutable" and is load-bearing the instant Peras ships — flagged here so a reimplementer doesn't bake in an assumption that will break under a near-term protocol upgrade.
- **Test vector**: `k=2160`, no Peras boosts anywhere on the fragment: `takeVolatileSuffix` returns exactly the last 2160 headers, identical to plain `AF.anchorNewest 2160`.
- **Existing golden data**: `ouroboros-consensus/test/consensus-test/Test/Consensus/Peras/WeightSnapshot.hs` (`takeVolatileSuffixReference` cross-check).

---

### STO-36: ChainDB does not itself enforce any "block from the future" clock-skew tolerance — it's a caller precondition, with a known startup gap
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the caller-side skew check and the startup gap together decide which future blocks reach chain selection, so the gap must be replicated rather than closed.
- **Compatibility class**: OBSERVABLE-BEHAVIOUR / scope boundary — the future-block rejection happens at the network protocol boundary, so it is visible to peers.
- **Applies to**: all node versions
- **Behaviour**: `addBlockAsync`'s Haddock states a hard **PRECONDITION**: "the block to be added must not be from the future," and explicitly notes the current code only ensures this via its *callers* (ChainSync client and the forging loop use a separate clock-skew check — `InFutureCheck.defaultClockSkew = 2` seconds, defined at `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Client/InFutureCheck.hs:206-207`, **outside** `Storage/**`), not by the ChainDB/Storage layer itself. Moreover, `initialChainSelection` (run at every node startup, over whatever is already sitting in the VolatileDB) contains an explicit, still-open TODO acknowledging that blocks from the future *can* already be present in the VolatileDB (e.g. after the system clock was set far forward and then corrected) and are **not** trimmed before initial chain selection runs — such a block can be selected onto the chain at startup even though it would never have been accepted via normal block delivery.
- **Naive-implementation trap**: (a) Assuming the ChainDB/Storage layer enforces clock skew and building a reimplementation that silently drops future blocks inside its equivalent of `addBlockAsync` — this makes the reimplementation's storage layer stricter than the real one's contract, but is fine only if every caller in the reimplementation also independently enforces it (matching the real system's actual architecture, not just its net effect). (b) Missing the startup gap entirely and assuming *no* future block can ever reach chain selection — a reimplementation aiming for exact conformance on adversarial/clock-skewed test vectors must replicate this specific gap, not "fix" it.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/API.hs:175-181`
  ```
  -- PRECONDITON: the block to be added must not be from the future.
  --
  -- The current code ensures that the two sources of blocks
  -- ('ChainSync' and forging) do not allow blocks from the future,
  -- however this is not guaranteed when during initialization if the
  -- VolatileDB contains blocks from the future. See:
  -- https://github.com/IntersectMBO/ouroboros-consensus/blob/main/docs/website/contents/for-developers/HandlingBlocksFromTheFuture.md
  ```
  and `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/ChainSel.hs:136-152` (the `initialChainSelection` TODO block, quoted above in the investigation, describing exactly this gap). The referenced design doc (`HandlingBlocksFromTheFuture.md`) is **not present in this checkout** — it's referenced by a GitHub URL only.
- **Consequence if wrong**: a reimplementation that (correctly, per the storage layer's actual contract) doesn't itself check clock skew, but also fails to replicate the caller-side check, will accept future blocks the real system rejects at the network-protocol boundary — a validity/security-relevant divergence, not just cosmetic.
- **Test vector**: Manually inject (bypassing normal delivery, e.g. directly into a VolatileDB directory before startup) a block whose slot is more than the local `2`s clock-skew tolerance in the future, then start the node: `initialChainSelection` can select it onto the chain fragment despite it being "from the future," because the future-check never runs on the initial-chain-selection code path.
- **Existing golden data**: NONE in this checkout (design doc referenced but absent).

---

### STO-37: Follower rollback across a fork switch: only followers whose current position was on the *discarded* suffix get rolled back, to the exact intersection point
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — a follower's rollback points are the `ChainUpdate` stream a downstream node's ChainSync server relays, so a spurious or missing rollback serves a peer a chain that is not Bean's.
- **Compatibility class**: OBSERVABLE-BEHAVIOUR — a follower's rollback points are what a downstream node's ChainSync server sends, so they are protocol-visible.
- **Applies to**: all node versions
- **Behaviour**: `switchFork` is applied to every open follower's state whenever the ChainDB switches to a new fork. It only changes followers currently in the `FollowerInMem` state (in-memory tail, i.e. within the last `k`/weight window) whose current point (`RollBackTo pt` or `RollForwardFrom pt`) lies on the *old* chain's now-discarded suffix (`isOnOldSuffix`, checked via `AF.pointOnFragment` against the exact `oldSuffix` fragment passed in); such a follower is forced into `FollowerInMem (RollBackTo ipoint)` where `ipoint` is the fork's intersection point (the old suffix's anchor). Followers already positioned at or before the intersection, or in `FollowerInImmutableDB`/`FollowerInit`, are left untouched — an ImmutableDB-backed follower is, by construction, already anchored at a point old enough that no VolatileDB-only fork switch can affect it.
- **Naive-implementation trap**: Rolling back *every* open follower on every fork switch (wasteful and semantically wrong for followers already past/before the fork point), or computing the rollback target as "genesis" / "some fixed point" instead of the actual fork intersection (`AF.anchorPoint oldSuffix`).
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/Follower.hs:540-564`
  ```haskell
  switchFork oldSuffix = \case
    FollowerInMem (RollBackTo pt)      | isOnOldSuffix pt -> FollowerInMem (RollBackTo ipoint)
    FollowerInMem (RollForwardFrom pt) | isOnOldSuffix pt -> FollowerInMem (RollBackTo ipoint)
    followerState -> followerState
   where
    ipoint = castPoint $ AF.anchorPoint oldSuffix
    isOnOldSuffix pt = AF.pointOnFragment (castPoint pt) oldSuffix
  ```
- **Consequence if wrong**: a follower observes either a spurious rollback (if all followers are reset unconditionally) or fails to observe a rollback it should see (serving now-orphaned blocks as if still canonical) — both are directly visible to any client consuming a `Follower`'s `ChainUpdate` stream (e.g. a downstream node's ChainSync server).
- **Test vector**: Chain `... -> I -> A -> B` switches to `... -> I -> A' -> B' -> C'` (intersection at `I`, old suffix `A -> B`). A follower currently at `RollForwardFrom B`: rolled back to `RollBackTo I`. A follower currently at `RollForwardFrom I` (already at the intersection): unchanged.
- **Existing golden data**: `ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/ChainDB/StateMachine.hs` (follower model coverage).

---

### STO-38: Iterator streaming switches between VolatileDB and ImmutableDB, with a "no-progress" rule to avoid infinite switch-thrashing, reporting `IteratorBlockGCed` only when truly stuck
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the "made progress" guard is one strategy for a race every implementation has; any strategy honouring "selected-chain blocks stay retrievable, fork blocks may vanish after GC" is conformant.
- **Compatibility class**: INTERNAL — the "made progress" guard is one implementation strategy for a problem every implementation has. The external contract is only: *blocks on the selected chain stay retrievable; fork blocks may vanish after GC*, and any strategy that honours it (including keeping the two databases' ranges disjoint, so the race cannot arise) is conformant. Reclassified from OBSERVABLE-BEHAVIOUR by the review of 2026-09-03.
- **Applies to**: all node versions
- **Behaviour**: An iterator's path may start in the VolatileDB (walking backward via predecessor links) and, if the path doesn't reach all the way back to the requested start point within the VolatileDB, the remainder is expected to already be immutable — it must fit exactly onto the ImmutableDB tip *at iterator-open time* (otherwise `ForkTooOld`). During streaming, if a block that was in the VolatileDB when the iterator opened has since been GC'd (STO-17/STO-21's background GC race), the iterator opens an ImmutableDB iterator with an *open* upper bound and streams from there until either the VolatileDB path is fully consumed, the ImmutableDB iterator is exhausted, or a streamed block doesn't match the expected point — at which point it switches back to the VolatileDB, but **only if the ImmutableDB stream made progress (streamed ≥ 1 matching block)**; if it made *zero* progress (not even the very first expected block matched/existed), the iterator concludes the block is gone from both DBs and returns `IteratorBlockGCed`, terminating the stream, rather than looping between the two DBs forever.
- **Naive-implementation trap**: Switching back to the VolatileDB unconditionally whenever the ImmutableDB stream "fails" (runs out or mismatches) — without the "made progress" guard, a genuinely-GC'd block at the very start of a VolatileDB→ImmutableDB switchover would cause the two DBs to be probed alternately forever instead of correctly reporting `IteratorBlockGCed` once.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/Iterator.hs:92-131` (module-doc "Garbage collection" section, quoted in full during investigation) — key sentence at lines 124-131:
  ```
  -- ImmutableDB has made progress, i.e. streamed at least one block with the
  -- expected point. If no block was streamed from the ImmutableDB, not even the
  -- first one, we know for sure that that block isn't part of the VolatileDB
  -- (the reason we switch to the ImmutableDB) and isn't part of the ImmutableDB
  -- (no block was streamed). In that case, we return 'IteratorBlockGCed' and
  -- stop the stream.
  ```
  with the two call sites `ChainDB/Impl/Iterator.hs:693` and `:784` (`return $ IteratorBlockGCed pt` / `IteratorBlockGCed expectedPt`).
- **Consequence if wrong**: either an infinite/looping iterator (hang) on a legitimately GC'd block, or premature `IteratorBlockGCed` reports for blocks that are actually still retrievable (just via the "other" DB than initially expected), both directly observable via block-streaming behaviour (used by ChainSync servers and local tooling alike).
- **Test vector**: Open an iterator whose VolatileDB-resident portion includes block `X` at the oldest end; before `iteratorNext` reaches `X`, a background GC removes `X` from the VolatileDB (it was already copied to the ImmutableDB) — the iterator transparently continues via the ImmutableDB with no visible error, because progress *was* made. If instead `X` was GC'd from the VolatileDB *without* ever having been copied to the ImmutableDB (a fork block), the iterator returns `IteratorBlockGCed` on first attempt (zero progress).
- **Existing golden data**: `ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/ChainDB/StateMachine.hs` / `Test/Ouroboros/Storage/ChainDB/Iterator.hs` (if present) — property-based GC-injection tests, not fixed byte fixtures.

---

### STO-39: REFUTED — the `[depIx, bytes]`-versus-bare-`#6.24` envelope is the node-to-node ChainSync header format, not an on-disk format; on disk a header is only a byte sub-range, and `headerOffset = 3` for every Cardano era
- **Severity**: INTEROP (re-graded on 2026-09-03 per the review and the severity rule in conformance/README.md: a storage-format error means the node cannot read its own database, or one another tool wrote — a local or interop failure, not a chain divergence.)
- **Verified**: REFUTED by review 2026-09-03
- **Deviation**: n/a — refuted
- **Compatibility class**: BYTE-FORMAT for the surviving half — the `headerOffset`/`headerSize` byte range and the 2-byte era prefix inside the stored block. The envelope half is **node-to-node WIRE format** and out of this catalogue's scope; it is owned by `NET-22` in `13-network-mini-protocols.md` ("ChainSync headers on the wire are `[eraIndex, CBOR-in-CBOR(header)]` — and the era index is **not** the block era tag").
- **Specified by**: `ouroboros-consensus/ouroboros-consensus-cardano/cddl/disk/immutable/chunkFile.cddl` with `cddl/node-to-node/blockfetch/block.cddl` for the on-disk era tag (`cardanoBlock = byron.block / [2, shelley.block] / … / [8, dijkstra.block]`), and `cddl/node-to-node/chainsync/header.cddl` **negatively**: it shows the `[[0|1, word32], #6.24(…)]` and `#6.24(…)` shapes belong to ChainSync, not to any disk file.
- **Applies to**: all node versions. The refutation is not version-specific.
- **Behaviour**: The original claim was wrong twice over. **(1) Nothing of the envelope is on disk.** Both databases store exactly `encodeDisk ccfg blk` and nothing else (`ImmutableDB/Impl.hs:567-570`; VolatileDB `putBlock` via `Parser.hs:53-72`), and `GetRawHeader` is a plain `pread` of `headerSize` bytes at `blockOffset + headerOffset`. The `SerialisedHeader` value — the thing that carries a `[depIx, bytes]` or a bare `#6.24(bytes)` shape — is assembled **in memory** from `GetNestedCtxt` plus `GetRawHeader` (`ChainDB/API.hs:670-674`) and only then handed to a wire codec. There is no on-disk header record at all, so there is no on-disk envelope to choose between. **(2) The axis is Byron versus the Shelley family, not HFC versus single-era.** The `[depIx, #6.24(bytes)]` form is Byron's node-to-node encoding (`ByronNodeToNodeVersion2 -> encodeDisk ccfg`, `Byron/Node/Serialisation.hs:112-130`, with `encodeDiskDepIx = [[0|1, size], …]` at `:215-227`); the bare `#6.24(bytes)` form is the Shelley-family node-to-node encoding (`Shelley/Node/Serialisation.hs:172-173`); and the HFC adds `[eraIdx, …]` on top of both (`HardFork/Combinator/Serialisation/SerialiseNodeToNode.hs:145-148`). That is precisely `node-to-node/chainsync/header.cddl`, and it applies to *every* Cardano node, HFC included — not to single-era block types only.
  **What is actually true on disk**, and what this finding is now reduced to: a stored header is the byte range `[blockOffset + headerOffset, + headerSize)` inside the stored block, with `headerOffset = 3` for **every** Cardano era. Byron reaches 3 as `1` (outer `encodeListLen` of the `Either` envelope) `+ 1` (the tag) `+ 1` (the block's own `encodeListLen`); the Shelley family reaches the same 3 as its own `headerOffset = 1` plus the 2-byte hard-fork prefix that `getHfcBinaryBlockInfo` adds via `shiftHeaderOffset 2`. The nested context needed to pick a decoder is reconstructed from the first **2 bytes** of the stored block (`reconstructHfcPrefixLen _ = PrefixLen 2`), dispatching on **byte 1**: `0x00` Byron EBB, `0x01` Byron regular, `0x02`…`0x08` Shelley, Allegra, Mary, Alonzo, Babbage, Conway, Dijkstra. Note that this on-disk tag is *not* the era index — it is offset by one because Byron consumes both 0 and 1; the era index used on the wire runs 0…7. That distinction is NET-22's subject.
- **Naive-implementation trap**: The trap the original finding described — "choose between `[depIx, bytes]` and bare bytes when writing a header to disk" — does not exist, because no header is ever written to disk. The real traps are: (a) looking for a header record in the chunk or `blocks-N.dat` file instead of slicing the block; (b) assuming `headerOffset` varies by era and re-deriving it per block, when for Cardano it is the constant 3 and a wrong value silently yields garbage header bytes that still pass the whole-block CRC (STO-06); (c) reading the era tag at byte 0 rather than byte 1, since byte 0 is the CBOR `0x82` list header; and (d) equating the on-disk tag (Byron 0/1, Shelley 2 … Dijkstra 8) with the wire era index (Byron 0 … Dijkstra 7).
- **Evidence**: byte-range extraction: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/VolatileDB/Impl.hs:303-306`
  ```haskell
  GetRawHeader -> withFile hasFS ibiFile ReadMode $ \hndl -> do
    let size = fromIntegral biHeaderSize
        offset = unBlockOffset ibiBlockOffset + fromIntegral biHeaderOffset
    hGetExactlyAt hasFS hndl size (AbsOffset offset)
  ```
  identical in the ImmutableDB at `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Impl/Iterator.hs:694-703` (the same snippet quoted under STO-06; cite it once). Blocks are stored raw: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Impl.hs:567-570` and `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/VolatileDB/Impl/Parser.hs:53-72`. In-memory assembly of the `SerialisedHeader`: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/API.hs:670-674`. The `headerOffset = 3` facts: `ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:220-236` (`shiftHeaderOffset 2` for every Shelley-family era), `ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Ledger/Serialisation.hs:280-291` (`1 + 1 + 1`), `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Block.hs:331-340` (`headerOffset = 1`). The 2-byte prefix and the byte-1 dispatch: `ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:205-218`. That the envelope forms are wire codecs: `ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Node/Serialisation.hs:112-130, 215-227` and `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Node/Serialisation.hs:172-173`.
- **Consequence if wrong**: reading the byte range wrongly means a served header is garbage that the whole-block CRC will not catch, because the CRC is never checked on a header-only read (STO-06). Believing the refuted claim instead costs a reimplementation an on-disk envelope it must not write — producing chunk files no real node can parse — and sends it looking for a compile-time `TrivialDependency` distinction that has no bearing on any Cardano network.
- **Test vector**: On disk, for every era, `headerOffset = 3`. Byron regular block bytes begin `82 01 83 …`, Byron EBB `82 00 82 …`, Babbage `82 06 …`; take bytes 0-1 as the nested-context prefix, dispatch on byte 1, and decode the range `[3, 3 + headerSize)` with `decodeDiskDep` for that context. The wire shapes the original vector described — `[[0|1, word32], #6.24(…)]` for Byron and `#6.24(…)` for the Shelley family, wrapped by the HFC in `ns8` — are correct *as a ChainSync vector* and belong to NET-22; they never appear in a `.chunk` or `blocks-N.dat` file.
- **Existing golden data**: no on-disk fixture. The wire side has exact golden bytes for every era at `ouroboros-consensus/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/` (see NET-22); those are wire bytes, not disk bytes, and must not be used to validate a chunk file.

---

### STO-40: Storage-layer `Tip` is *not* an on-disk structure, but `WithOrigin` is — it is CBOR `[]` / `[x]`, and it is live in the current `state` file, not only in the dead legacy field
- **Severity**: COSMETIC
- **Verified**: CORRECTED by review 2026-09-03 — the UNVERIFIED `encodeMaybe` shape is resolved (`[]` / `[x]`), and the scope claim was too narrow: `withOrigin` appears in the **live** `state` file, not only in the legacy field
- **Deviation**: MUST-INHERIT — `WithOrigin` as `[]`/`[x]` is live in the `state` file a real node loads, and a wrong encoding desynchronises the snapshot at its first field; the ImmutableDB `Tip` half has no on-disk form to get wrong.
- **Compatibility class**: mixed, as stated: the `WithOrigin` encoding is BYTE-FORMAT (and now known to be live, so it is a real interop requirement, not a legacy curiosity); the ImmutableDB `Tip` is INTERNAL, being an in-memory value with no on-disk representation at all.
- **Specified by**: `ouroboros-consensus/ouroboros-consensus-cardano/cddl/base.cddl` — `withOrigin<v> = [] / [v]` and `maybe<x> = [] / [x]`, which resolves the shape by specification; and `cddl/disk/ledger/ledgerstate.cddl:15` (`shelleyLedgerState = [withOrigin<shelleyTip>, …]`) with `cddl/disk/ledger/headerstate.cddl:2` (`headerState = [withOrigin<headerStateTip>, headerStateChainDep]`) for the live uses.
- **Applies to**: all node versions
- **Behaviour**: `Ouroboros.Consensus.Storage.ImmutableDB.API`'s `Tip blk` (4 fields: `tipSlotNo`, `tipIsEBB`, `tipBlockNo`, `tipHash`) is a purely **in-memory** value — it has no `Serialise`/`EncodeDisk` instance anywhere in `Storage/**`, and is never itself written to disk; the ImmutableDB's notion of "current tip" is always reconstructed from the chunk files' actual contents on every open (see STO-07/STO-08), never persisted as a standalone marker file. The wire-protocol `Tip` triple sent over ChainSync is a *different*, `ouroboros-network`-owned type, entirely outside `Storage/**`. `WithOrigin`, however, **is** on disk, and in more places than the original pass found. Its encoding is `Cardano.Binary`'s `encodeMaybe`, wrapped by `Ouroboros.Consensus.Util.CBOR.encodeWithOrigin`/`decodeWithOrigin`: `Nothing`/`Origin` is `encodeListLen 0` — the single byte `0x80` — and `Just x`/`NotOrigin x` is `encodeListLen 1` followed by the payload, i.e. `0x81 …`; `decodeMaybe` accepts exactly the lengths 0 and 1 and fails on anything else. The legacy snapshot field (STO-24) uses it, but that field is dead code; the **live** uses are in the current `state` file, where both `shelleyLedgerState` and `headerState` begin with a `withOrigin<…>` tip.
- **Naive-implementation trap**: Looking for a `Tip`/`Point` CBOR codec in the storage-format code and expecting it to matter on disk — for the ImmutableDB and VolatileDB it does not exist, because the tip is always re-derived. The inverse trap, and the one this finding originally invited, is concluding from "the only `WithOrigin` encoding is in a legacy format" that the codec is optional: it is on the read and write path of every snapshot a running node takes. The third trap is encoding `Origin` as CBOR `null` (`0xf6`) or as a 0-length *byte string* rather than as a 0-length **array** `0x80`.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/API.hs:276-286` (`Tip` has only `Eq`/`Show`/`NoThunks`/`NFData` derived, no `Serialise`); `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Util/CBOR.hs:344-348` (`encodeWithOrigin`/`decodeWithOrigin`, **outside** `Storage/**`, wrapping `Cardano.Binary`); `cardano-base/cardano-binary/src/Cardano/Binary/ToCBOR.hs:718-721` (`encodeMaybe`: `Nothing → encodeListLen 0`, `Just x → encodeListLen 1 <> x`) and `cardano-base/cardano-binary/src/Cardano/Binary/FromCBOR.hs:421-429` (`decodeMaybe` accepts lengths 0 and 1 only); `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/Snapshots.hs:496-501` (the dead legacy decoder).
- **Consequence if wrong**: nothing for the ImmutableDB/VolatileDB, where there is genuinely nothing to get wrong on disk. For the `state` file it is a real failure: a wrong `WithOrigin` encoding desynchronises the CBOR stream at the very first field of both the ledger state and the header state, corrupting everything after it, so no snapshot round-trips.
- **Test vector**: `Origin` = the single byte `80`. `NotOrigin x` = `81` followed by the encoding of `x`; for the legacy field's `RealPoint`, `81` followed by the point encoding. Both shapes are pinned by `withOrigin<v> = [] / [v]` in `cddl/base.cddl`. This is no longer UNVERIFIED.
- **Existing golden data**: NONE as a fixture; `ouroboros-consensus/ouroboros-consensus-cardano/cddl/base.cddl`, `cddl/disk/ledger/ledgerstate.cddl` and `cddl/disk/ledger/headerstate.cddl` are the in-tree specifications.

---

### STO-41: The ChainDB root directory carries three marker files — `protocolMagicId` (ASCII decimal), `clean`, `lock` — and four fixed sub-directory names
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — `protocolMagicId`, `clean` and `lock` are file names and contents a real node reads before it will open the directory at all.
- **Compatibility class**: BYTE-FORMAT — these are file names and file contents in the database directory that a second implementation must read and write; a wrong or missing `protocolMagicId` is a hard startup error, not a warning.
- **Applies to**: all node versions. Cited files live in `ouroboros-consensus-diffusion` rather than under `Storage/**` — flagged per the scope note at the top of this file — because the ChainDB root is owned by the node's startup path, not by the ChainDB itself.
- **Behaviour**: Directly under the database root, alongside the sub-databases, a real node maintains three markers.
  `protocolMagicId` holds the network magic as **human-readable ASCII decimal digits** with no newline and no padding: `dbMarkerContents (NetworkMagic nm) = BS.Char8.pack (show nm)`, so mainnet's file contains the eleven bytes `764824073`. It is checked before anything else is opened, and the check has four outcomes, all of which a reimplementation must reproduce: magic matches → proceed; magic differs → `DbMarkerError` and abort (the whole point is to refuse to treat a mainnet database as a testnet one and delete gigabytes of valid chain); file absent and the directory **empty** → create it with this network's magic; file absent and the directory **not** empty → `DbMarkerError`, because the path is probably wrong or the marker was deleted. A file present but unreadable or unparseable is also an error.
  `clean` is an empty file whose *presence at startup* means the previous shutdown was clean, and it selects the validation policy: present ⇒ ImmutableDB `ValidateMostRecentChunk` (STO-07) and VolatileDB `NoValidation` (STO-42); absent ⇒ full revalidation of both. It is removed during a run and re-created on a clean exit, and deliberately **not** re-created when the node exits on an exception that indicates corruption, so that the next start revalidates.
  `lock` is an empty file used as a whole-database lock so that two processes cannot open the same directory; the node waits 2 seconds for it.
  The sub-database directory names are fixed: `immutable/`, `volatile/`, `ledger/`, `gsm/`, mounted by `completeChainDbArgs`. `gsm/CaughtUpMarker` is a further empty marker meaning the node was in the `CaughtUp` state when it shut down.
- **Naive-implementation trap**: (a) Writing the magic as 4 raw big-endian bytes, or as JSON, instead of ASCII decimal digits — a real node then refuses to open the directory. (b) Treating a missing `protocolMagicId` in a non-empty directory as "first run, create it": the real node treats that as an error precisely because it is the signature of a wrong path or a deleted marker. (c) Ignoring `clean` and always doing light validation, which silently skips the recovery a real node performs after a crash. (d) Creating `clean` in an exit handler unconditionally, including on corruption-indicating exceptions, which suppresses the revalidation the real node arranges.
- **Evidence**: `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Node/DbMarker.hs:161-162` (`dbMarkerFile = "protocolMagicId"`), `:171-173` (`dbMarkerContents (NetworkMagic (nm :: Word32)) = BS.Char8.pack $ show nm`), `:49-62` (the four-outcome contract in prose) and `:94-149` (the implementation and the `DbMarkerError` constructors); `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Node/Recovery.hs:28-29` (`cleanShutdownMarkerFile = mkFsPath ["clean"]`) and `:93-149` (`runWithCheckedDB`, `removeMarkerOnUncleanShutdown`, `createMarkerOnCleanShutdown`); `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Node/DbLock.hs:37-38` (`dbLockFsPath = fsPathFromList ["lock"]`); `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Node/GSM.hs:549-550` (`markerFile = mkFsPath ["CaughtUpMarker"]`); `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/Args.hs:206-237` (`RelativeMountPoint "immutable"`, `"volatile"`, `"ledger"`, `"gsm"`).
- **Consequence if wrong**: a real cardano-node refuses to open the reimplementation's database directory (`DbMarkerError`), or the reimplementation refuses to open a real node's, or — worst case — it opens a database belonging to a different network and treats every block in it as invalid.
- **Test vector**: A mainnet database root contains a file `protocolMagicId` whose entire content is the ASCII bytes `37 36 34 38 32 34 30 37 33` (`"764824073"`), no trailing newline. Delete it and leave the directory otherwise populated: a real node aborts with `DbMarkerError` rather than recreating it. Replace its content with a preprod magic: the node aborts rather than deleting the chain.
- **Existing golden data**: NONE checked in; directly observable in any real node's database directory.

---

### STO-42: The VolatileDB has its own validation policy, defaulting to `NoValidation` — block integrity is not checked when it opens
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MAY-HARDEN — VolatileDB validation depth is local, but Bean must still accept a truncated trailing item, which is the normal shape of a crashed node's `blocks-N.dat`.
- **Compatibility class**: INTERNAL for the policy itself (validation depth is a local choice), with one reading requirement that is not: a `blocks-N.dat` written by a node that crashed mid-append may end in a **partial CBOR item**, and any implementation opening a real node's `volatile/` must tolerate that rather than declaring the file corrupt.
- **Applies to**: all node versions. STO-07/STO-08/STO-09 describe only the **ImmutableDB**'s policy; this is the separate VolatileDB one, and the two are set independently. One citation is in `ouroboros-consensus-diffusion` — flagged per the scope note at the top of this file.
- **Behaviour**: `VolatileDB.defaultArgs` sets `volValidationPolicy = NoValidation`. Under that policy the parser still decodes every block in every file — it has to, since the entire in-memory index is rebuilt from the bytes on each open (STO-16) — but it does **not** run the `checkIntegrity` predicate on the decoded blocks: `checkEntries` accepts each block when `noValidation || isNotCorrupt blk`. A truncated final item is handled identically under both policies: the incremental decoder stops, the parse returns the offset of the end of the last complete block, and the file is truncated there. The policy is raised to `ValidateAll` for the whole ChainDB by `ensureValidateAll`, which the node calls when the `clean` marker is absent or `--validate-db` was given (STO-41), so in practice: clean shutdown ⇒ `NoValidation`, unclean shutdown or explicit override ⇒ `ValidateAll`.
- **Naive-implementation trap**: (a) Assuming the ImmutableDB's `ValidateMostRecentChunk`/`ValidateAllChunks` setting also governs the VolatileDB — they are two independent fields set by two independent defaults. (b) Assuming that because the VolatileDB "parses everything on open" it also *verifies* everything: by default it does not, so a block whose body fails `checkIntegrity` but whose CBOR decodes is admitted to the volatile index on a clean restart. (c) Refusing to open a `blocks-N.dat` whose last item is truncated: that is the expected shape after a crash, and the real node simply truncates to the last complete block.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/VolatileDB/Impl.hs:182-188`
  ```haskell
  defaultArgs =
    VolatileDbArgs
      { volCheckIntegrity = noDefault
      , … , volMaxBlocksPerFile = mkBlocksPerFile 1000
      , volValidationPolicy = NoValidation
      }
  ```
  the policy's only use, `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/VolatileDB/Impl/Parser.hs:86-100` (`| noValidation || isNotCorrupt blk ->`), and the override `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/Args.hs:153-167` (`ensureValidateAll` setting `ImmutableDB.ValidateAllChunks` and `VolatileDB.ValidateAll` together).
- **Consequence if wrong**: a reimplementation that validates VolatileDB block integrity unconditionally is stricter than the real node and may reject a database the real node happily opens; one that refuses a truncated trailing item cannot recover from a crash at all.
- **Test vector**: Append a valid block to `blocks-0.dat`, then append the first 10 bytes of a second block and stop. Open with `NoValidation` (the default, i.e. after a clean shutdown): the file is truncated to the end of block 1, block 1 is indexed, no error is raised. The same file with `volValidationPolicy = ValidateAll` behaves identically for the truncation; the difference between the policies is only whether `isNotCorrupt` is consulted for the blocks that *did* decode.
- **Existing golden data**: NONE fixed; `ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/VolatileDB/` covers the parser at model level.

---

### STO-43: Ledger snapshot directory-name grammar: `<decimal>[_<suffix>]`, split on the **first** underscore, non-numeric prefixes silently ignored
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — snapshot directory names are the handshake between Bean's `ledger/` and a real node's, and a different grammar makes each side's snapshots invisible to the other.
- **Compatibility class**: BYTE-FORMAT — these are directory names in the database that both sides must agree on. A reimplementation that names snapshots differently is invisible to a real node, and a real node's snapshots are invisible to it. Previously only implied by STO-30's "suffixed snapshots are permanent" rule, never stated.
- **Applies to**: all node versions using directory snapshots (post-UTxO-HD).
- **Behaviour**: Writing: `snapshotToDirName DiskSnapshot{dsNumber, dsSuffix} = show dsNumber <> maybe "" ("_" <>) dsSuffix` — the decimal rendering of the slot number, with no zero padding, optionally followed by `_` and a free-form suffix. Reading: `snapshotFromPath` splits the name at the **first** `_` (`break (== '_')`), parses the part before it with `readMaybe` as the number, and takes everything after that first `_` — including any further underscores — as the suffix. A name whose prefix does not parse as a number yields `Nothing` and the directory is **silently skipped** during listing, not reported as an error. A name with a trailing `_` and nothing after it parses as suffix `Just ""`, which is a permanent snapshot with an empty suffix, not a temporary one. Inside the directory the three file names are fixed: `state`, `tables`, `meta` (and `checksum`, whose path is still defined by `snapshotToChecksumPath` but is unused in this tree).
- **Naive-implementation trap**: (a) Zero-padding the slot number, which makes every snapshot invisible to a real node's listing (`readMaybe "0004492799"` does parse, but the *name* no longer matches what the node writes, so `trimSnapshots` and the operator both see two unrelated sets). (b) Splitting on the **last** underscore, which mis-parses `4492799_last_Byron` as number `4492799_last`, fails `readMaybe`, and silently drops the snapshot. (c) Treating an unparseable directory name as an error — the real node ignores it, so a `ledger/` directory containing unrelated files still starts. (d) Assuming the suffix is constrained: it is not, beyond being whatever follows the first underscore.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/Snapshots.hs:299-308`
  ```haskell
  snapshotFromPath fileName = do
    number <- readMaybe prefix
    return $ DiskSnapshot number suffix'
   where
    (prefix, suffix) = break (== '_') fileName
    suffix' = case suffix of
      "" -> Nothing
      _ : str -> Just str
  ```
  and `Snapshots.hs:432-437` (`snapshotToDirName`), with the fixed member paths at `Snapshots.hs:440-445` (`snapshotToChecksumPath`, `snapshotToMetadataPath`) and the listing at `Snapshots.hs:311-316` (`defaultListSnapshots`, highest number first).
- **Consequence if wrong**: the reimplementation's snapshots are never found by a real node (forcing replay from genesis) and never trimmed by it (unbounded disk growth); operator-pinned suffixed snapshots may be mis-parsed as temporary and deleted (STO-30's data-loss case).
- **Test vector**: `4492799` → `DiskSnapshot 4492799 Nothing`, temporary. `4492799_last_Byron` → `DiskSnapshot 4492799 (Just "last_Byron")`, permanent — the suffix keeps its own underscore. `04492799` → `DiskSnapshot 4492799 Nothing` on read, but a real node would never have written that name. `snapshot` → `Nothing`, skipped in silence. `4492799_` → `DiskSnapshot 4492799 (Just "")`, permanent.
- **Existing golden data**: NONE, and no in-tree specification covers the name grammar.

---

### STO-44: The snapshot `tables` file is CBOR `[<era-dispatched map>]` and is **not** self-describing — decoding it requires the already-decoded `state` file as a hint
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — `tables` is half the snapshot on disk and half the checksum input, and a wrong decode silently resumes from a different UTxO set.
- **Compatibility class**: BYTE-FORMAT — it is half of the snapshot on disk and half of the checksum input (STO-25). Without it a reimplementation cannot produce a snapshot a real node will load, or load one a real node produced.
- **Applies to**: the V2 in-memory backend, which is the only one present in this tree (see STO-31). No in-tree CDDL or Kaitai specification covers this file; it is the largest unspecified on-disk format in the storage layer.
- **Behaviour**: `implTakeHandleSnapshot` creates the snapshot directory and writes exactly one file, `tables`, whose whole content is `valuesMKEncoder hint values` — that is, `CBOR.encodeListLen 1` followed by `encodeTablesWithHint`. The inner encoding is dispatched on the **current era of the hint ledger state**, not on anything present in the file: for the Cardano block the Byron branch emits `encodeMapLen 0` (an empty map — Byron has no UTxO-HD tables) and every Shelley-family branch emits a CBOR map from `encodeMemPack`-packed keys to `encodeMemPack`-packed values, serialised at that era's `eraProtVerLow`. Reading is symmetric: `valuesMKDecoder` requires `decodeListLenOf 1` and then dispatches on the same hint, additionally using the state to build the interning tables that let the decoder share `TxOut` data the way the ledger does. Consequences a reimplementation must honour: the two files have a **read order** — `state` must be decoded first, because it supplies the era and the interns for `tables` — and the byte encoding of the same UTxO set differs between eras, so `tables` cannot be copied between snapshots taken in different eras. The file's CRC is the second input to `meta.checksum` (STO-25); the `checksum` file path that `snapshotToChecksumPath` still defines is unused in this tree.
- **Naive-implementation trap**: (a) Expecting `tables` to be self-describing and trying to decode it standalone — there is no era tag, no version byte, and no length prefix beyond the outer 1-element list. (b) Omitting that outer `encodeListLen 1`, which is easy to miss because it carries no information; `decodeListLenOf 1` rejects the file without it. (c) Writing a Byron-era snapshot's `tables` as an empty *array* or an absent file rather than an empty CBOR **map** inside the 1-element list. (d) Encoding keys and values as generic CBOR structures rather than as `MemPack`-packed byte strings.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/V2/InMemory.hs:161-167`
  ```haskell
  createDirectoryIfMissing hasFS True $ mkFsPath [snapshotName]
  withFile hasFS (mkFsPath [snapshotName, "tables"]) (WriteMode MustBeNew) $ \hf ->
    fmap (Just . snd) $ hPutAllCRC hasFS hf $ CBOR.toLazyByteString $ valuesMKEncoder hint values
  ```
  the envelope at `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Ledger/Tables.hs:276-292` (`valuesMKEncoder st tbs = CBOR.encodeListLen 1 <> encodeTablesWithHint st tbs`; `valuesMKDecoder st = CBOR.decodeListLenOf 1 >> decodeTablesWithHint st`) and `:306-330` (the class, and why the hint is needed for both directions), the Cardano instance at `ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Ledger.hs:187-235` (Byron ⇒ `encodeMapLen 0`; each Shelley-family era ⇒ `encodeMap encodeMemPack (eliminateCardanoTxOut (const encodeMemPack)) tbs` at that era's `eraProtVerLow`), the read side at `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/V2/InMemory.hs:258-271` (`state` first, then `tables`, then the combined checksum), and the unused checksum path at `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/Snapshots.hs:440-441`.
- **Consequence if wrong**: the snapshot fails `ReadSnapshotDataCorruption` at load — the `tables` CRC feeds `crcOfConcat` (STO-25), so any byte difference at all is caught — or, worse, decodes into a UTxO set that differs from the one the writing node held, silently diverging the ledger state on resume.
- **Test vector**: A Byron-era snapshot's `tables` file is exactly two bytes: `81 A0` — `encodeListLen 1` followed by `encodeMapLen 0`. A Shelley-family snapshot's is `81` followed by a CBOR map whose keys and values are `MemPack` byte strings for that era. Decoding either without first reading `state` is impossible: nothing in the file says which of the eight branches produced it.
- **Existing golden data**: NONE, and no in-tree specification; `ouroboros-consensus-cardano/src/unstable-snapshot-conversion/Ouroboros/Consensus/Cardano/SnapshotConversion.hs` is the closest thing to a second reader of this format.

---

## Summary of version-sensitive items (recap)

- **STO-27**: Mithril/default snapshot interval+offset changed at ouroboros-consensus commit `4c27a8a4f` (authored 2026-08-07, committed 2026-08-14): old = `432000`/`388800`, new = `40·k`/`0`. That commit is an ancestor of the reviewed HEAD but is in **no release tag** — `release-ouroboros-consensus-4.0.0.0` still carries the old constants, so every released consensus up to and including 4.0.0.0 uses the old policy and the new one is unreleased at this commit. **Which release first ships it cannot be determined offline** (cardano-node master pins `^>= 4.1`, whose sources are not on disk). Must match the exact cardano-node release being targeted; do not infer the release's behaviour from this checkout's `version:` line.
- **STO-31**: `"utxohd-lmdb"` backend tag is metadata-only in this tree (no LMDB code present); relevant if targeting older cardano-node releases that actually wrote/read LMDB-backed snapshots.
- **STO-11**: the ImmutableDB chunk size is `10·k` from the *network's* Byron genesis, so it is network-dependent rather than version-dependent: 21,600 on mainnet and on any network with `k = 2160`, and something else elsewhere. The Byron `k` of preprod and preview is not verifiable offline; only the mainnet Byron genesis is in the cardano-node tree.
- Everything else documented here (ImmutableDB/VolatileDB on-disk formats, CRC placement and variant, EBB slot arithmetic, snapshot CBOR envelope/checksum algorithm, ChainDB addBlock/invalid-block/iterator/follower semantics) has been stable across the node versions inspected in this pass (no changelog entries found indicating a break in these specific mechanisms), but this was not exhaustively cross-checked against every historical tag — only the current tree plus `changelog.d`/`CHANGELOG.md` entries actually present in this checkout.

## Sub-claims that remain unverifiable offline

The review could not settle three points from the material on disk. They are recorded here so
they are not mistaken for settled facts elsewhere in this file:

- **STO-11** — the Byron `k`, and therefore the chunk size, of preview and preprod.
- **STO-27** — the first released `ouroboros-consensus`/`cardano-node` version carrying the
  new Mithril snapshot policy.
- **STO-36** — the content of `docs/website/contents/for-developers/HandlingBlocksFromTheFuture.md`,
  confirmed absent from the checkout and referenced only by a GitHub URL.

One further residual, on STO-25: the `digest` package's own C source is not in the local cabal
cache, so "zlib CRC-32" rests on the module name, the `extra-libraries: z` declaration, the
compiled interface, and all four vector digests reproducing — not on reading the C.
