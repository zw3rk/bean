# Storage layer conformance findings (ChainDB / ImmutableDB / VolatileDB / LedgerDB)

Scope: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/**`
at commit `0ce94ef215312633d44d049ea1a7e30eb4b3deb6` (ouroboros-consensus `4.0.0.0`, checked out
2026-09-03). All `repo/path:LINE` citations below are relative to
`/Users/angerman/Projects/iohk/ouroboros-consensus/` unless stated otherwise. A few findings cite
one file just outside the `Storage/` tree (`Peras/Weight.hs`, `MiniProtocol/.../InFutureCheck.hs`,
`Util/CBOR.hs`, `Util/Versioned.hs`) because the Storage code directly imports and depends on it in
a way that changes on-disk/observable behaviour; each such case is flagged explicitly.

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
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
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
- **Test vector**: Chunk with slots 0,1 filled (secondary entries of size `S` each), slot 2 empty: primary file bytes = `01 || 00000000 || 0000000S || 000000{2S} || 000000{2S}` (version, then offsets `0, S, 2S, 2S`). Ground truth: write a tiny synthetic DB with `db-analyser --db <dir> store-ledger-stats` or inspect via the `Test.Ouroboros.Storage.ImmutableDB.Primary` test suite.
- **Existing golden data**: `ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/ImmutableDB/Primary.hs` (round-trip `write`/`load` property tests, not fixed golden bytes).

---

### STO-03: Secondary index (`.secondary`) entry byte layout
- **Severity**: CONSENSUS-CRITICAL
- **Compatibility class**: BYTE-FORMAT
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
- **Test vector**: For a Shelley-era block with a 32-byte Blake2b-256 hash, one entry is exactly `8+2+2+4+32+8 = 56` bytes. Ground truth: `entrySize` assertion in the same file, or a hex dump of any real `.secondary` file.
- **Existing golden data**: `ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/ImmutableDB/Primary.hs` and the `ChunkFileError`/parser tests exercise entries but no fixed golden byte file was found in-tree.

---

### STO-04: EBB occupies `RelativeSlot 0`; every regular block's relative slot is shifted by +1 within an EBB-capable chunk
- **Severity**: CONSENSUS-CRITICAL
- **Compatibility class**: BYTE-FORMAT and OBSERVABLE-BEHAVIOUR
- **Applies to**: all node versions; only chunks that can contain an EBB (in practice: chunk 0, since chunk size == Byron epoch size, see STO-12) are affected, but the shift logic is chunk-generic.
- **Behaviour**: `chunkCanContainEBB` chunks reserve relative slot 0 for an EBB. `chunkSlotForRegularBlock` computes `withinChunk = slot mod numRegularBlocks` and then uses relative index `withinChunk + 1` (not `withinChunk`) whenever the chunk supports an EBB. The reverse mapping `chunkSlotToSlot` subtracts 1 back off for any non-zero relative index in an EBB-capable chunk. An EBB and the regular block immediately after it therefore *share the same `SlotNo`* but occupy different `RelativeSlot`s (0 vs 1) and different primary/secondary-index entries.
- **Naive-implementation trap**: Computing `RelativeSlot = SlotNo mod chunkSize` directly (ignoring the EBB reservation) works for chunks that don't support EBBs but is off-by-one for the one (or more) that do — it will read/write the wrong secondary-index entry for every regular block in that chunk.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Chunks/Layout.hs:192-262` and the module-level diagram in `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Impl.hs:27-34`:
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
- **Test vector**: Chunk 0, `numRegularBlocks=21600`, EBB present. Regular block for `SlotNo 0` → `RelativeSlot 1`; the genesis EBB → `RelativeSlot 0`; both entries have `blockOrEBB` encoding `SlotNo 0`/`EpochNo 0` respectively (see STO-03), i.e. they compare equal on slot but the EBB sorts first. Ground truth: any real mainnet `00000.secondary` (Byron era) has exactly this pattern for the genesis EBB.
- **Existing golden data**: NONE found as a checked-in binary fixture; `ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/ImmutableDB/Model.hs` encodes the same rules in its model (`InSlotEBB`/`InSlotBlock`/`InSlotBoth`, `CompareTip`).

---

### STO-05: CRC-32 checksum lives only in the secondary index, never inline in the `.chunk` file
- **Severity**: VALIDITY
- **Compatibility class**: BYTE-FORMAT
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
- **Compatibility class**: OBSERVABLE-BEHAVIOUR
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
- **Severity**: CONSENSUS-CRITICAL
- **Compatibility class**: OBSERVABLE-BEHAVIOUR
- **Applies to**: all node versions; `ValidateMostRecentChunk` is the default policy on a clean shutdown (see `docs/website/contents/references/consensus_configuration.md:176`).
- **Behaviour**: `validate` calls `validateMostRecentChunk`, which validates only the single most recent chunk on disk (walking backward through earlier chunks *only if* the most recent one turns out to be empty/unusable), passing `Nothing` as the "hash of the last block of the previous chunk" argument to `validateChunk`. By contrast, `validateAllChunks` (used after an unclean shutdown, or when `srnChainDbValidateOverride` is set) walks every chunk from 0 forward and threads the real previous-chunk tip hash through, so it *does* catch a chunk whose first block doesn't fit onto the previous chunk's last block.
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
- **Compatibility class**: OBSERVABLE-BEHAVIOUR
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
- **Severity**: CONSENSUS-CRITICAL
- **Compatibility class**: OBSERVABLE-BEHAVIOUR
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

### STO-11: `ChunkSize` is hard-wired to the Byron epoch size (21,600 slots) for the whole chain, independent of era epoch length — the "chunks are epochs" legacy behaviour
- **Severity**: CONSENSUS-CRITICAL
- **Compatibility class**: OBSERVABLE-BEHAVIOUR (and BYTE-FORMAT, since it determines chunk-file boundaries)
- **Applies to**: all node versions running the Cardano HFC block (mainnet and any network derived from it)
- **Behaviour**: `ChunkInfo` is a single, uniform `ChunkSize` for the entire ImmutableDB — there is no support for varying chunk size over time (`UniformChunkSize`, `TODO: Add support for non-uniform 'ChunkInfo'`). For Cardano, `nodeImmutableDbChunkInfo` (outside `Storage/`, wired in via `immChunkInfo` with no default) fixes chunk size at 21,600 slots — the original Byron epoch length — for the entire chain, even after the transition to Shelley where the *ledger* epoch is 432,000 slots. Consequently there are exactly 20 ImmutableDB chunk files per Shelley (or later) epoch, and "chunk" is **not** synonymous with "epoch" post-Byron even though the code and docs still call it `chunksAreEpochs`-style behaviour historically.
- **Naive-implementation trap**: Deriving chunk boundaries from the current era's epoch length (which is what "chunk" suggests, and was true only in the original Byron-only design) instead of from the fixed 21,600-slot constant that was frozen in at the Byron→Shelley transition for backward compatibility with already-written ImmutableDB files.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Chunks/Internal.hs:60-68` (uniform-size type, no era parameter) and `docs/website/contents/references/consensus_configuration.md:177`:
  ```
  `immChunkInfo` | *no default* | How many **slots** each chunk file covers.
  Supplied from the era parameters via `nodeImmutableDbChunkInfo`
  (for Cardano: 21,600 slots, which is a **Byron epoch**, so for each
  Shelley epoch there are 20 chunk files).
  ```
- **Consequence if wrong**: completely wrong chunk/slot mapping for every block after the Byron era — cannot read existing mainnet ImmutableDB data at all.
- **Test vector**: `SlotNo 4492800` (first Shelley slot on mainnet) → `ChunkNo 4492800 / 21600 = 208`, relative index `0`. Ground truth: mainnet `immutable/00208.chunk` should contain the first Shelley block.
- **Existing golden data**: NONE checked in; verifiable against a real synced mainnet node's `immutable/` directory.

---

### STO-12: Only one EBB is permitted per chunk and it must be the first entry in the secondary index file
- **Severity**: CONSENSUS-CRITICAL
- **Compatibility class**: BYTE-FORMAT and OBSERVABLE-BEHAVIOUR
- **Applies to**: all node versions
- **Behaviour**: `readAllEntries`'s streaming loop decodes the *first* entry using the caller-supplied `IsEBB`, and unconditionally decodes every subsequent entry in the same chunk as `IsNotEBB` — "Pass 'IsNotEBB' because there can only be one EBB and that must be the first one in the file." This is a hard structural assumption, not just a validation check: a second EBB-shaped entry later in the file would simply be mis-decoded as a regular block (its `blockOrEBB` field would be read as a `SlotNo`, not an `EpochNo`).
- **Naive-implementation trap**: Writing a general-purpose secondary-index reader that inspects each entry independently to decide EBB-vs-regular (e.g. by trying to look up whether the block hash matches a known EBB) instead of hard-coding "only entry 0 can be an EBB, and only if the chunk supports one at all" (see STO-04).
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Impl/Index/Secondary.hs:255-273` (specifically the comment and the `go IsNotEBB remaining acc' (Just entry)` recursive call).
- **Consequence if wrong**: silent misinterpretation of a `SlotNo`/`EpochNo` field for any block after a would-be second EBB — wrong slot reported for that block and everything derived from it (chunk/slot arithmetic, streaming bounds).
- **Test vector**: A hand-crafted secondary index with two EBB-shaped entries: the real parser reads entry 0 as `EBB epoch0`, and mis-reads entry 1's `blockOrEBB` `Word64` as `SlotNo` (not `EpochNo`) regardless of what it "should" mean.
- **Existing golden data**: NONE; behaviour inferred directly from source, not exercised by a specific checked-in test in this search.

---

### STO-13: Secondary-index `headerHash` width is not fixed by the Storage layer — it's `ConvertRawHash`-defined and asserted, not hardcoded
- **Severity**: INTEROP
- **Compatibility class**: BYTE-FORMAT
- **Applies to**: all node versions; width is per-block-type (defined outside `Storage/**`, in each era's `Ouroboros.Consensus.<Era>.Ledger.Block` module or the HFC wrapper)
- **Behaviour**: `entrySize` computes the expected on-disk entry size using `hashSize pb` from the `ConvertRawHash` class, and asserts (`Control.Exception.assert`) that each field's `Foreign.Storable.sizeOf` matches its documented width. For the Cardano HFC block this hash is the `OneEraHash` wrapper (era tag + inner hash bytes) — its exact width is determined outside this directory and was not independently re-verified in this pass.
- **Naive-implementation trap**: Hardcoding 32 bytes (a common Blake2b-256 width) for every era/block type without checking the actual `ConvertRawHash` instance for the HFC-wrapped Cardano block, which is defined outside `Storage/**`.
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
- **Consequence if wrong**: cannot read existing DB (every entry after the first misparses) if the reimplementation's assumed hash width differs from the real one.
- **Test vector**: **UNVERIFIED** — exact byte width of the Cardano HFC block's on-disk header hash was not independently confirmed in this pass since `ConvertRawHash`'s instance lives outside `Storage/**`. Ground truth: inspect `ouroboros-consensus-cardano`'s block module, or measure a real `.secondary` file's entry stride directly.
- **Existing golden data**: NONE.

---

### STO-14: `headerOffset`/`headerSize` are `Word16` — a hard 65,535-byte ceiling on block header size for the ImmutableDB/VolatileDB on-disk format
- **Severity**: VALIDITY
- **Compatibility class**: BYTE-FORMAT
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
- **Severity**: COSMETIC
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
- **Severity**: CONSENSUS-CRITICAL
- **Compatibility class**: BYTE-FORMAT
- **Applies to**: all node versions
- **Behaviour**: Exactly like the ImmutableDB chunk file (STO-05), a `blocks-N.dat` file is nothing but consecutive raw block CBOR encodings; block boundaries are discovered purely by running the CBOR decoder incrementally (`withStreamIncrementalOffsets`) and noting how many bytes each decode consumed. There is no length prefix, no magic number, no per-block checksum stored *in* the file — all metadata (`BlockOffset`, `BlockSize`, hash, slot, `NestedCtxt`) is reconstructed in memory at startup and never persisted separately (VolatileDB has no equivalent of ImmutableDB's separate index files on disk).
- **Naive-implementation trap**: Assuming there is some sidecar index file for VolatileDB analogous to `.primary`/`.secondary` — there isn't; the *entire* in-memory index (successor map, hash→location map, per-file `FileInfo`) must be rebuilt from scratch by decoding every block in every file on every VolatileDB open.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/VolatileDB/Impl/Parser.hs:49-70` (`withStreamIncrementalOffsets hasFS (decodeDisk ccfg) fsPath ...`) and the module doc `VolatileDB/Impl.hs:50-53`: "The in-memory indices can always be reconstructed from the file system."
- **Consequence if wrong**: cannot parse existing VolatileDB blob files, or (if a reimplementation invents its own framing) produces files a real cardano-node cannot read.
- **Test vector**: A `blocks-0.dat` with two back-to-back valid block CBOR encodings and nothing else parses as exactly two blocks, at offsets `0` and `len(block0)`.
- **Existing golden data**: `ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/VolatileDB/` (model/state-machine tests; no fixed golden bytes found).

---

### STO-17: VolatileDB garbage collection deletes whole files, gated by the *maximum* slot in the file, never a per-block decision
- **Severity**: CONSENSUS-CRITICAL
- **Compatibility class**: OBSERVABLE-BEHAVIOUR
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
- **Compatibility class**: OBSERVABLE-BEHAVIOUR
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
- **Compatibility class**: OBSERVABLE-BEHAVIOUR
- **Applies to**: all node versions
- **Behaviour**: `FileInfo.isFull maxBlocksPerFile FileInfo{hashes} = Set.size hashes >= maxBlocksPerFile`. Since `hashes` is a `Set`, a resubmission of a block already present in the *same* file (a duplicate `putBlock` for a hash the file already has) does not count toward fullness a second time — though note that `putBlockImpl` short-circuits duplicate hashes at the whole-VolatileDB level (via `currentRevMap`) before this is even reached, so in practice this only matters for the theoretical within-file dedup semantics.
- **Naive-implementation trap**: Counting appended blocks (or bytes written) rather than the count of distinct hashes accumulated in the file when deciding whether to roll over to a new file.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/VolatileDB/Impl/FileInfo.hs:99-102`
  ```haskell
  isFull :: BlocksPerFile -> FileInfo blk -> Bool
  isFull maxBlocksPerFile FileInfo{hashes} =
    fromIntegral (Set.size hashes) >= unBlocksPerFile maxBlocksPerFile
  ```
- **Consequence if wrong**: file-rollover cadence (and hence GC granularity) differs from a real node's, which is observable via the on-disk file count/sizes for an identical block stream, even though it doesn't affect correctness of served blocks.
- **Test vector**: `maxBlocksPerFile = 1000`; append 999 unique blocks, then append one of them a second time (rejected earlier by the dedup check in `putBlockImpl`, so file never reaches "full" from the duplicate alone).
- **Existing golden data**: NONE.

---

### STO-20: A block hash duplicated across VolatileDB files causes the *later* file to be truncated at the duplicate on next open
- **Severity**: VALIDITY
- **Compatibility class**: OBSERVABLE-BEHAVIOUR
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
- **Compatibility class**: OBSERVABLE-BEHAVIOUR (timing, not on-disk bytes, but affects when a served block disappears)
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
- **Compatibility class**: OBSERVABLE-BEHAVIOUR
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
- **Compatibility class**: BYTE-FORMAT / interop with older on-disk data
- **Applies to**: current (V2) format vs. pre-UTxO-HD snapshot format from older cardano-node releases
- **Behaviour**: Current snapshots are directories (`<slot>[_suffix]/{state,tables,meta}`, see STO-24/STO-25). `loadSnapshot` first checks `doesFileExist hfs (snapshotToDirPath ds)` — i.e. "is there a plain file where I expect a directory?" — and if so, immediately fails with `ReadSnapshotIsLegacy` *without attempting to read or migrate it*. The startup snapshot-selection loop (`tryNewestFirst`) treats this specially: unlike most other snapshot failures, a legacy snapshot is **not deleted**; it's left on disk with a warning, and the next-oldest snapshot is tried.
- **Naive-implementation trap**: (a) Assuming all snapshots are always directories and crashing/misbehaving on encountering a flat file; (b) assuming a "corrupt/unreadable" snapshot is always deleted — legacy-format snapshots are deliberately preserved (not deleted) so an operator can recover data with older tooling if needed, whereas most *other* unreadable temporary snapshots (checksum mismatch, truncated read, etc.) **are** deleted automatically (see STO-24).
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/V2/InMemory.hs:158-159` (`fileEx <- lift $ doesFileExist hfs (snapshotToDirPath ds); when fileEx $ throwE $ InitFailureRead ReadSnapshotIsLegacy`) and `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/API.hs:622-624`
  ```haskell
  Left err@(InitFailureRead ReadSnapshotIsLegacy) -> do
    traceWith snapTracer $ InvalidSnapshot s err
    tryNewestFirst (acc . InitFailure s err) ss
  ```
  (no `deleteSnapshotIfTemporary` call on this branch, unlike the generic-failure branch at `API.hs:627-630`).
- **Consequence if wrong**: data loss (deleting a legacy snapshot a human might want to convert with `snapshot-converter`) or a crash trying to parse a flat file as a directory listing.
- **Test vector**: Create `ledger/163470034` as a regular file (any content) instead of a directory: `loadSnapshot` returns `Left (InitFailureRead ReadSnapshotIsLegacy)` and the file is left untouched on disk; startup proceeds to the next-older snapshot (or genesis replay if none remain).
- **Existing golden data**: NONE; `ReadSnapshotErr`'s `ReadSnapshotIsLegacy` constructor and its handling are exercised only by unit-level reasoning here, not a checked-in fixture.

---

### STO-24: Ledger `state` file CBOR envelope is version-tagged, with an explicit backward-compatible decoder for the pre-versioning 3-tuple format
- **Severity**: INTEROP
- **Compatibility class**: BYTE-FORMAT
- **Applies to**: current format vs. very old (pre-UTxO-HD-era, `cardano-node` well before the 1.x series that introduced tables) snapshot `state` files
- **Behaviour**: The current `state` file is CBOR `[1, <ledger-state-CBOR>]` (a 2-element list: `Word8` version number `1`, then the ledger-state encoding), produced by `encodeVersion`/`encodeL`. `decodeLBackwardsCompatible` additionally accepts the pre-versioning format, detected by peeking the CBOR token type: if it's a list of length exactly 3 rather than 2, it's decoded as the legacy triple `[WithOrigin (RealPoint blk), Word64 chainLength, ledgerState]`, with the first two fields decoded and discarded. Any other list length, or a non-list token, fails outright. New writes never produce the legacy 3-element form.
- **Naive-implementation trap**: Writing/reading only the current 2-element form and rejecting anything else as corrupt — a reimplementation aiming for read-compatibility with snapshots taken by very old node versions must implement this exact dual-format peek-and-branch decoder, including the "list length 2 always means new format" rule (`decodeVersionWithHook`'s doc explicitly warns this only works because the legacy format never happens to also start with list-length 2).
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
- **Consequence if wrong**: cannot load ledger-state snapshots produced by sufficiently old cardano-node releases; forces a full replay from genesis instead of resuming from a valid old snapshot.
- **Test vector**: Legacy `state` file = CBOR `[ {tag 24? no — plain list} <WithOrigin RealPoint CBOR>, <Word64 BE-as-CBOR chain length>, <ledger state CBOR> ]` (outer list length 3) → decodes successfully, ignoring the first two elements. Current file = `[1, <ledger state CBOR>]` (outer list length 2) → decodes via the version-1 path. Ground truth: `Ouroboros.Consensus.Util.Versioned`'s own Haddock plus `ouroboros-consensus/test/consensus-test/Test/Consensus/Util/Versioned.hs`.
- **Existing golden data**: `ouroboros-consensus/test/consensus-test/Test/Consensus/Util/Versioned.hs` (round-trip property tests for the versioning scheme itself, not a specific legacy-snapshot fixture).

---

### STO-25: Ledger snapshot `meta.checksum` is `crcOfConcat(state-CRC, tables-CRC)` — CRC-32 of the **decimal ASCII concatenation** of the two CRC values, not a byte-concatenation hash or a proper CRC-combine
- **Severity**: CONSENSUS-CRITICAL
- **Compatibility class**: BYTE-FORMAT
- **Applies to**: all node versions using the current (post-UTxO-HD) `meta` JSON format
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
- **Test vector**: `crc1 = 0x00000042` (decimal `66`), `crc2 = 0x00000007` (decimal `7`) → ASCII bytes `"667"` (note: no padding — `66` then `7`, concatenated as text, **not** `"0000006600000007"**) → `snapshotChecksum = crc32("667")`. Ground truth: run `System.FS.CRC.computeCRC` (or equivalently `zlib.crc32(b"667")` in Python) directly.
- **Existing golden data**: NONE; `ouroboros-consensus-cardano/src/unstable-snapshot-conversion/Ouroboros/Consensus/Cardano/SnapshotConversion.hs:208-222` uses the identical `crcOfConcat` function for `snapshot-converter`, confirming this is the one true algorithm across all tooling, not an accident of one backend.

---

### STO-26: `snapshotTooRecent` startup check is EBB-aware and asymmetric (`>=` vs `>`), and it silently **deletes** the offending temporary snapshot
- **Severity**: VALIDITY
- **Compatibility class**: OBSERVABLE-BEHAVIOUR
- **Applies to**: all node versions
- **Behaviour**: A candidate snapshot named `dsNumber` (the slot number it claims to represent) is rejected as "too recent" relative to the replay goal (the ImmutableDB tip) as follows: if the replay goal's block is *not* an EBB, reject when `dsNumber > goalSlot`; if the replay goal's block *is* an EBB, reject when `dsNumber >= goalSlot` (`>=`, not `>`) — because an EBB shares its `SlotNo` with the regular block immediately after it (STO-04), so a snapshot named after that shared slot number is ambiguous between "the EBB itself" (fine) and "the EBB's successor" (not yet immutable) and is conservatively always rejected. Critically, when a *temporary* (unsuffixed) snapshot fails this check, `deleteSnapshotIfTemporary` is called on it — it is permanently removed from disk, not just skipped for this run.
- **Naive-implementation trap**: Using a uniform `>` (or `>=`) comparison regardless of whether the replay goal is an EBB, and/or leaving a rejected-as-too-recent snapshot on disk instead of deleting it (which a real node does, matching its general policy of deleting *unsuffixed* snapshots that fail to load for basically any reason except "legacy format" or "missing/mismatched metadata", see STO-23).
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/API.hs:570-599`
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
- **Compatibility class**: OBSERVABLE-BEHAVIOUR — version-dependent, must match the exact node version being emulated
- **Applies to**: **version-dependent.** ouroboros-consensus commit `4c27a8a4f` ("Take Mithril snapshots every 40*k slots with no offset", dated 2026-08-07) changed the default. This checkout is ouroboros-consensus `4.0.0.0`. Any cardano-node release bundling ouroboros-consensus < that commit uses the *old* policy (interval = exactly `432,000` slots = 1 Shelley epoch, offset = `388,800`); releases bundling ouroboros-consensus ≥ that commit use the *new* policy (interval = `40·k` slots resolved via `resolveSnapshotInterval`, offset = `0`). On mainnet (`k=2160`) `40·k = 86400`, which happens to also equal `432000/5`, so both policies still land some snapshots on Shelley epoch boundaries, but at very different overall cadences (1 snapshot/epoch vs. 5 snapshots/epoch) and different specific slots.
- **Naive-implementation trap**: Hardcoding either policy without checking which cardano-node release is being targeted for conformance — a reimplementation validated against a recent testnet node (new policy) would silently mis-time snapshots relative to an older mainnet-era node's behaviour, or vice versa. This is exactly the kind of "byte format is fine, but observable behaviour differs by version" case the task asks to flag.
- **Evidence**: `ouroboros-consensus/changelog.d/20260807_165141_javier.sagredo_mithril_snapshot_policy_40k.md` ("### Breaking — The Mithril snapshot policy ... now takes a snapshot every `40 * k` slots with no offset, instead of every 432,000 slots with an offset of 388,800.") and current implementation `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/Snapshots.hs:664-682` (`mithrilSnapshotPolicyArgs`, `sfaOffset = 0`) plus `resolveSnapshotInterval` at `Snapshots.hs:638-642`.
- **Consequence if wrong**: for conformance testing against a specific historical cardano-node version, snapshotting at the wrong slots is directly observable (different `ledger/<slot>` directory names) even though it doesn't affect chain validity.
- **Test vector**: mainnet, `k=2160`. New policy: snapshot slots are `0, 86400, 172800, ...` (subject to rate-limiting and only for immutable states). Old policy: snapshot slots are `388800, 820800, 1252800, ...` i.e. `388800 + n·432000`. Ground truth: `ouroboros-consensus`'s own git history around commit `4c27a8a4f` for the exact prior constants.
- **Existing golden data**: NONE (behavioural, not a disk fixture); `docs/website/contents/references/consensus_configuration.md:227-263` documents only the *current* policy in prose.

---

### STO-28: Which ledger state gets snapshotted: only states that survive pruning the *volatile suffix* (k or Peras-weight based, see STO-32), then a grid-selector over the remaining immutable slots, with EBB-duplicate slots removed
- **Severity**: VALIDITY
- **Compatibility class**: OBSERVABLE-BEHAVIOUR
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
- **Compatibility class**: OBSERVABLE-BEHAVIOUR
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
- **Compatibility class**: OBSERVABLE-BEHAVIOUR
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
- **Compatibility class**: BYTE-FORMAT / INTEROP
- **Applies to**: current tree (ouroboros-consensus `4.0.0.0`) has no `LedgerDB/V1` module and no LMDB backend implementation under `Storage/LedgerDB/`; only `V2` (in-memory) and (in a separate sublibrary, `ouroboros-consensus-lsm`) LSM exist. Yet the `SnapshotMetadata`/`SnapshotBackend` JSON codec still round-trips the string `"utxohd-lmdb"` to/from a `UTxOHDLMDBSnapshot` constructor.
- **Behaviour**: `snapshotBackend` in `meta` JSON is one of `"utxohd-mem"`, `"utxohd-lmdb"`, `"utxohd-lsm"`. `loadSnapshot` (V2/InMemory backend) rejects any snapshot whose `meta` doesn't say `"utxohd-mem"` (`MetadataBackendMismatch`) — so an LMDB-tagged snapshot is recognised as a *valid, parseable tag* but cannot actually be *loaded* by any backend present in this tree; it exists purely so the `SnapshotMetadata` JSON codec doesn't error out on old metadata files (or files produced by external tooling still emitting that tag) and so `snapshot-converter`-style tooling can identify the format without crashing.
- **Naive-implementation trap**: Treating `"utxohd-lmdb"` as evidence that an LMDB backend must be implemented for full parity — as of this tree, it's a recognised-but-unimplementable enum value from this repo's own perspective, evidence of a still-supported-in-metadata-only historical format rather than a live code path.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/Snapshots.hs:245-262` (`SnapshotBackend` enum incl. `UTxOHDLMDBSnapshot`) and the backend-mismatch check `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/V2/InMemory.hs:163-166`:
  ```haskell
  Monad.when (snapshotBackend snapshotMeta /= UTxOHDMemSnapshot) $
    throwE $ InitFailureRead $ ReadMetadataError (snapshotToMetadataPath ds) MetadataBackendMismatch
  ```
  Confirmed no `V1`/LMDB implementation directory exists: `find .../Storage -iname "*LMDB*"` and `find .../Storage/LedgerDB -maxdepth 1` show only `V2*`/`Args.hs`/`API.hs`/`Forker.hs`/`Snapshots.hs`/`TraceEvent.hs` (no `V1.hs`).
- **Consequence if wrong**: a reimplementation that refuses to even *parse* `meta` files with `"utxohd-lmdb"` (treating it as an unknown/invalid tag) diverges from real cardano-node's tolerant metadata codec, even though neither can actually *load* such a snapshot's tables in this tree.
- **Test vector**: `meta` JSON `{"backend":"utxohd-lmdb","checksum":123,"tablesCodecVersion":1}` parses successfully as `SnapshotMetadata{snapshotBackend=UTxOHDLMDBSnapshot,...}`, but `loadSnapshot` for the V2 in-memory backend then immediately fails with `MetadataBackendMismatch`.
- **Existing golden data**: NONE.

---

### STO-32: ChainDB `addBlock` decision ladder: older-than-immutable-tip → already-in-VolatileDB → known-invalid → else write+select, each with distinct disk/no-disk and punish/no-punish effects
- **Severity**: CONSENSUS-CRITICAL
- **Compatibility class**: OBSERVABLE-BEHAVIOUR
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
- **Severity**: CONSENSUS-CRITICAL
- **Compatibility class**: OBSERVABLE-BEHAVIOUR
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
- **Severity**: CONSENSUS-CRITICAL
- **Compatibility class**: OBSERVABLE-BEHAVIOUR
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
- **Compatibility class**: OBSERVABLE-BEHAVIOUR
- **Applies to**: all node versions; the weight-based branch only has observable effect once Peras is actually enabled and boosting blocks (an experimental/future feature per `rnFeatureFlags`/`gcfEnable*` — see `docs/website/contents/references/consensus_configuration.md:315-323`)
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
- **Compatibility class**: OBSERVABLE-BEHAVIOUR / scope boundary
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
- **Compatibility class**: OBSERVABLE-BEHAVIOUR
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
- **Compatibility class**: OBSERVABLE-BEHAVIOUR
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

### STO-39: `GetHeader` reconstruction from a stored block: byte-range extraction via `headerOffset`/`headerSize`, then decoded through a `NestedCtxt`-dependent decoder — CBOR-in-CBOR only for multi-era (HFC) blocks, plain bytes otherwise
- **Severity**: CONSENSUS-CRITICAL
- **Compatibility class**: BYTE-FORMAT (on disk) — this module is explicitly documented as "Serialisation for on-disk storage," distinct from any wire codec
- **Applies to**: all node versions
- **Behaviour**: Both VolatileDB and ImmutableDB implement `GetHeader`/`GetRawHeader` identically in spirit: read exactly `headerSize` bytes starting at `blockOffset + headerOffset` within the stored raw block bytes (no separate on-disk header copy — see STO-14), then decode those bytes using a decoder selected by a `NestedCtxt` value (which, for the HFC-wrapped Cardano block, encodes *which era* the header belongs to). The dependent-pair encoding used when a block type has more than one possible nested-context shape (`EncodeDiskDepIx`/`EncodeDiskDep`) is `GenDepPair`: CBOR `[<dep-index-encoding>, <bytes-wrapped-header>]` — a 2-element list whose first element identifies the era/context and whose second element is the header bytes wrapped as a CBOR byte string (`Serialised`, i.e. genuine CBOR-in-CBOR: a CBOR bytes-major-type literal containing the header's own already-CBOR-encoded bytes). For a block type with only one possible context (`TrivialDependency`), `encodeTrivialSerialisedHeader` skips the list-and-index wrapper entirely and just emits the bytes literal directly — no envelope at all.
- **Naive-implementation trap**: Always emitting the `[depIx, bytes]` 2-list envelope even for single-era/trivial-dependency block types, or conversely always emitting bare bytes and losing the era tag needed to select the right header decoder for a genuinely multi-era (HFC) block. The two forms are genuinely different CBOR on disk and the choice is compile-time-determined by the block type's `TrivialDependency (NestedCtxt_ blk Header)` instance, not a runtime flag.
- **Evidence**: byte-range extraction: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/VolatileDB/Impl.hs:302-306`
  ```haskell
  GetRawHeader -> withFile hasFS ibiFile ReadMode $ \hndl -> do
    let size = fromIntegral biHeaderSize
        offset = unBlockOffset ibiBlockOffset + fromIntegral biHeaderOffset
    hGetExactlyAt hasFS hndl size (AbsOffset offset)
  ```
  (identical pattern in ImmutableDB at `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Impl/Iterator.hs:692-699`, noted in STO-06). CBOR-in-CBOR envelope: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/Serialisation.hs:197-201, 273-286`
  ```haskell
  instance EncodeDiskDepIx f blk => EncodeDisk blk (GenDepPair Serialised (f blk)) where
    encodeDisk ccfg (GenDepPair fa serialised) =
      mconcat [ CBOR.encodeListLen 2, encodeDiskDepIx ccfg (SomeSecond fa), encode serialised ]
  ...
  -- | Encode the header without the 'NestedCtxt' -- Uses CBOR-in-CBOR
  encodeTrivialSerialisedHeader = encode . Serialised . snd . serialisedHeaderToPair
  ```
- **Consequence if wrong**: cannot correctly extract/serve a block's header without decoding the whole block (defeats the entire point of storing `headerOffset`/`headerSize`), or produces headers a real node's peers can't decode (wrong CBOR shape) when this DB's blocks are served over the wire by a reimplementation acting as a peer.
- **Test vector**: For the Cardano HFC block (multi-era, non-trivial dependency): a served header is CBOR `[<era-tag CBOR>, h'<raw header CBOR bytes>']` (list-len-2, second element a CBOR byte-string literal). For a single-era test block type: the served header is just the raw header CBOR with no wrapping list at all. Ground truth: compare against `ouroboros-consensus-cardano`'s `EncodeDiskDepIx`/`ReconstructNestedCtxt` instances (outside `Storage/**`) for the exact era-tag encoding.
- **Existing golden data**: NONE fixed in this directory; `ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/ImmutableDB/` and `VolatileDB/` test suites exercise `GetHeader` round-trips against a mock block type, not the real Cardano HFC block.

---

### STO-40: Storage-layer `Tip`/`Point`/`WithOrigin` are mostly *not* on-disk-serialized structures — only one legacy CBOR encoding of `WithOrigin (RealPoint blk)` exists within `Storage/**`, in the old ledger-snapshot format
- **Severity**: COSMETIC
- **Compatibility class**: scope-boundary clarification (mixed: the one concrete encoding found is BYTE-FORMAT; everything else is INTERNAL/out-of-scope)
- **Applies to**: all node versions
- **Behaviour**: `Ouroboros.Consensus.Storage.ImmutableDB.API`'s `Tip blk` (4 fields: `tipSlotNo`, `tipIsEBB`, `tipBlockNo`, `tipHash`) is a purely **in-memory** value — it has no `Serialise`/`EncodeDisk` instance anywhere in `Storage/**`, and is never itself written to disk; the ImmutableDB's notion of "current tip" is always reconstructed from the chunk files' actual contents on every open (see STO-07/STO-08), never persisted as a standalone marker file. The wire-protocol `Tip` triple the task description likely refers to (the one sent over ChainSync/NTC as part of the network handshake) is a *different*, `ouroboros-network`-owned type, entirely outside `Storage/**`. The **one** genuine on-disk CBOR encoding of a `WithOrigin`-wrapped point found within `Storage/**` is the legacy ledger-snapshot `state` file's discarded first field (STO-24): `WithOrigin (RealPoint blk)`, encoded/decoded via `Ouroboros.Consensus.Util.CBOR.encodeWithOrigin`/`decodeWithOrigin` (itself just outside `Storage/`, but directly imported into `LedgerDB/Snapshots.hs`), which wraps `Cardano.Binary`'s `encodeMaybe`/`decodeMaybe` (`Origin` ↦ `Nothing`, `NotOrigin x` ↦ `Just x`).
- **Naive-implementation trap**: Looking for a `Tip`/`Point` CBOR codec somewhere in the storage-format code and expecting it to matter for on-disk compatibility — for the ImmutableDB and VolatileDB, it doesn't exist because there's nothing to decode (the tip is always re-derived). Conversely, assuming the *legacy* `WithOrigin (RealPoint blk)` field in old snapshot files doesn't need a correct decoder just because its value is discarded (`decodeLBackwardsCompatible` still has to successfully consume exactly the right number of CBOR bytes to reach the ledger-state field that follows it, per STO-24).
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/API.hs:276-286` (`Tip` has only `Eq`/`Show`/`NoThunks`/`NFData` derived, no `Serialise`); `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/Snapshots.hs:496-501` (the legacy decoder consuming `decodeWithOrigin (decodeRealPoint @blk decodeHash)`); `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Util/CBOR.hs:344-348` (`encodeWithOrigin`/`decodeWithOrigin` definitions, **outside** `Storage/**`).
- **Consequence if wrong**: none for the ImmutableDB/VolatileDB (there's genuinely nothing to get wrong on disk); getting the legacy snapshot's discarded-`WithOrigin`-field decoder wrong desyncs the CBOR stream and corrupts reading of every field after it in that one legacy format (STO-24's consequence applies).
- **Test vector**: **Partially UNVERIFIED** — the exact byte-level `encodeMaybe`/`decodeMaybe` CBOR shape (from `Cardano.Binary`, a dependency outside all three named repos) was not independently confirmed in this pass; by the standard `cardano-ledger-binary` convention this is expected to be a CBOR list-of-length-0 for `Nothing`/`Origin` and length-1 (wrapping the payload) for `Just`/`NotOrigin`, but this specific claim should be verified against `cardano-ledger-binary`'s `Cardano.Binary`/`Cardano.Ledger.Binary.Plain` source before being relied on byte-for-byte.
- **Existing golden data**: NONE.

---

## Summary of version-sensitive items (recap)

- **STO-27**: Mithril/default snapshot interval+offset changed at ouroboros-consensus commit `4c27a8a4f` (2026-08-07): old = `432000`/`388800`, new = `40·k`/`0`. Must match the exact cardano-node release being targeted.
- **STO-31**: `"utxohd-lmdb"` backend tag is metadata-only in this tree (no LMDB code present); relevant if targeting older cardano-node releases that actually wrote/read LMDB-backed snapshots.
- Everything else documented here (ImmutableDB/VolatileDB on-disk formats, CRC placement, EBB slot arithmetic, chunk-size-frozen-at-Byron-epoch behaviour, snapshot CBOR envelope/checksum algorithm, ChainDB addBlock/invalid-block/iterator/follower semantics) has been stable across the node versions inspected in this pass (no changelog entries found indicating a break in these specific mechanisms), but this was not exhaustively cross-checked against every historical tag — only the current tree plus `changelog.d`/`CHANGELOG.md` entries actually present in this checkout.
