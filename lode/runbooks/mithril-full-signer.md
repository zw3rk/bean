# Mithril full signer: operator runbook

Scope: the three optional entities (CardanoStakeDistribution `csd`, CardanoTransactions `ctx`,
CardanoDatabase `cdb`) next to the MithrilStakeDistribution (`msd`) signer. Plan:
`lode/plan/2026-10-04-mithril-full-signer-implementation.md` (sections 2, 8, 9, 10, 11).
Every statement below was checked against the code at the commit that added this file. File names
are under `node-app/src/main/java/com/zw3rk/bean/node/mithril/` unless a path is given.

Status: S2 code is merged; S2e adds the re-enable path, the store verifier and the backfill trust
check. Nothing here is deployed. S3 (the real backfill, shadow runs and
signing) needs separate owner authority. A shadow or sign run on node-1 is a deploy.

## 1. Modes and properties

Every property is a JVM system property (`-D...`), read once at signer start. A change needs a
restart. The signer itself still starts only with `--mithril-sign`, `--mithril-aggregator`,
`--mithril-party-id` and `--pool-keys` (`NodeConfig.java:589-591`, `MithrilSignerService.java:134-183`).

| Property | Values and default | Effect |
|---|---|---|
| `cardano.bean.mithril.msd.mode` | `sign` (default), `shadow`; `off` is logged at WARNING and forced to `sign` | `MithrilEntityFlags.java`. MSD cannot be turned off. `shadow` only suppresses the post. It gives NO comparison evidence (every verdict is MATCH, because the comparator copies the seed parts from the certificate). Do not use it as a gate. |
| `cardano.bean.mithril.csd.mode` | `off` (default), `shadow`, `sign` | `off`: nothing computed. `shadow`: compute and compare against sealed certificates, never post. `sign`: compute, post, then compare with the sealed certificate (post-seal check). |
| `cardano.bean.mithril.ctx.mode` | same | same. Needs `<db>/mithril/ctx-ranges.*`. |
| `cardano.bean.mithril.cdb.mode` | same | `off` keeps the legacy CardanoDatabase path of `MithrilSignerLoop` unchanged (plan section 10 item 1). `shadow`/`sign` use the digest cache. Needs `<db>/mithril/cdb-digests.bin*`. |
| `cardano.bean.mithril.<entity>.reenable` | `true` (trimmed, case-insensitive); anything else is false. `csd`, `ctx`, `cdb` only | One-shot: clears that entity's persisted disable at wiring (section 7). Remove it after the boot. |
| `cardano.bean.mithril.csd.guard-blocks` | integer, default `5` | CSD signs only when the tip is this many blocks past the first block of the new epoch (`CsdBoundaryGuard.java`). Negative or non-numeric: default. |
| `cardano.bean.mithril.metrics.timers.enabled` | `true`/`false`, default off | Turns on the phase timers, including the `BEACON_VISIBLE_TO_POST` timer the CTx latency gate reads (`MithrilMetrics.java`). |
| `cardano.bean.mithril.http.*`, `cardano.bean.mithril.extract.*` | see `lode/research/multi-network/system-properties.md` | HTTP timeouts and archive-extraction limits of the snapshot code. Not signer rollout flags. |

An unrecognised mode value is logged at ERROR (`mithril: unrecognised value '...' for
cardano.bean.mithril.<e>.mode`) and replaced by that entity's own default. It never changes another
entity. With every new entity `off` and MSD at `sign` nothing is wired and no store is opened
(`MithrilEntityWiring.wanted`, `MithrilEntityWiring.java`). The new entities need `/metrics`
reachable by your scraper. `/metrics` is loopback-only by default; set `--metrics-bind <addr>`
(`NodeConfig.java:532`) for an off-box scrape.

An entity wired for a store it cannot open reports `*_UNAVAILABLE` and logs one ERROR
`mithril: <Kind> is switched on but could NOT be wired (<why>)`. MSD and the node run on. If the
whole wiring fails: `mithril: the new entities could NOT be wired (MithrilStakeDistribution and the
node are unaffected)`. In that case MSD still signs, even with `msd.mode=shadow`.

## 2. Stores under `<db>/mithril`

`<db>` is `--db-dir` (`MithrilSignerService.java:231`). The signer key store is a separate
directory, `<db>/mithril-signer`.

| Path | Owner class | Holds | Bad or missing file |
|---|---|---|---|
| `ledger/entries.log` | `FileBeaconLedger` | per (kind, beacon) attempt records, so a restart does not re-sign | A torn final line (crash mid-write) is dropped at WARNING. A corrupt file is moved to `entries.log.corrupt-<UTC>` and the ledger starts empty (`CorruptFiles.java`). A long log is compacted at load. |
| `policy/state.log` | `EntityPolicy` | per kind: disabled flag, origin (`MANUAL`/`AUTOMATIC`), reason, consecutive-500 count, clean-match count | Written whole and renamed (atomic). Corrupt: moved to `state.log.corrupt-<UTC>` at WARNING; csd, ctx and cdb then start DISABLED (MANUAL) until `reenable=true`, MSD is unaffected. See section 7. |
| `held/<Kind>.held` | `MithrilEntityRuntime` | M7 hold: the beacon last answered 202 | Unreadable: ignored at WARNING (`ignoring an unreadable M7 hold`). |
| `ctx-ranges.bin`, `ctx-ranges.ckpt` | `TxRangeRootStoreFile` | CTx per-15-block range roots (v2 records) and the checkpoint (peaks, `settledEnd`) | Fail-closed. `open` refuses a missing checkpoint with data present (and the reverse), a record that does not decode, a checkpoint whose peaks disagree with the data, a `settledEnd` below the last record, a wrong network magic, a v1 or foreign header, or more than one uncommitted record past the checkpoint. At most one uncommitted tail record is truncated at WARNING. A refusal means CTx is not wired (ERROR, `CardanoTransactions_UNAVAILABLE`). Nothing is rewritten. |
| `cdb-digests.bin`, `cdb-digests.bin.crc` | `FileImmutableDigestCache` | one SHA-256 digest trio (chunk, primary, secondary) per immutable chunk, and a whole-region CRC32 sidecar | Fail-closed on open: missing sidecar with data present, bad sidecar self-CRC, fewer trios than committed, CRC mismatch over the committed prefix, header count more than one ahead of the sidecar. Nothing is rewritten. CDB is then not wired. |

Rebuild at HEAD: `TxRangeRootStoreFile.rebuild` and `FileImmutableDigestCache.rebuild` exist as API
only. No production code and no CLI calls them (grep `\.rebuild(` finds none for these two). The
operator recovery for a refused store is to stop the node, move the bad files aside, and copy the
two stores again from the off-box backfill work directory (section 4). The `rebuild` of the range
store keeps only a lower bound for `settledEnd` and its format has no per-record CRC; the check
that matters is the root comparison against a certificate (section 5).

Maintenance on the producer (only when the entity is not `off`, `MithrilEntityRuntime.maintain`):
`SettledRangeAppender` appends the 15-block windows that settle in bean's own ImmutableDB to
`ctx-ranges.*`, at most 8 windows per run (`MithrilEntityWiring.APPENDER_WINDOWS_PER_RUN`).
`CdbCacheExtender` appends at most 2 chunks per run (`EXTENDER_CHUNKS_PER_RUN`). Together they get
a 2 s budget per run (`MAINTENANCE_BUDGET_NANOS`).

Appender and extender stay blocked (not fatal) in these cases. Each logs once per distinct reason:

- `settled-range-appender: blocked at settledEnd=<n>: block <b> cannot be decoded (...)`:
  the decoder reads Conway and Dijkstra only. A store whose `settledEnd` is still in earlier history
  needs the backfill to hand over.
- `... block <b> could not be read from the settled store (storage fault ...)`: a storage fault.
  The backfill does not help. It retries.
- `... the settled store does not hold block <b> of window [...)`: the node's ImmutableDB starts
  after `settledEnd` or was pruned. Backfill further.
- `cdb-cache-extender: store starts in chunk <F>, ...`: the seed ends before chunk F. See section 3.
  `... chunk <n> is not sealed yet` is the normal wait.

## 3. The off-box backfill tool

Class `com.zw3rk.bean.node.mithril.history.MithrilHistoryBackfillMain` (`history/`). Run it
OFF the producer, on a machine with network and disk. It is never started by the node. It
downloads Mithril's own immutable archives (`<n>.tar.zst`), up to `--fetch-threads` ahead of the chunk it is processing and processes them strictly in chain order, and keeps only digests
and range roots.

Build and invoke (no Gradle task exists for it at HEAD; run the class from the installed
distribution):

```
nix develop -c gradle :node-app:installDist -PbeanCutSha=<40-hex commit>   # see root build.gradle.kts
java -Xmx6g -cp 'node-app/build/install/node-app/lib/*' \
  com.zw3rk.bean.node.mithril.history.MithrilHistoryBackfillMain \
  --network mainnet --from-chunk 0 --to-chunk <N> --work-dir /path/to/work \
  --digests-file /path/to/digests.json
```

(`--digests-url <url>` instead of `--digests-file`; one of the two is required. The list is
`GET <aggregator>/artifact/cardano-database/digests`, openapi.yaml:253 at the pin.)

Run it INSIDE the Nix dev shell (`nix develop -c java ...`), or give the JVM the native libraries the
dev shell provides. The certificate-chain check needs `libblst`; without it the run stops after the
first download with `Cannot open library: libblst.dylib` (seen in the S3 sample run of 2026-10-06,
before any store record was written). Outside the shell, export
`DYLD_FALLBACK_LIBRARY_PATH` (`LD_LIBRARY_PATH` on Linux) with the three directories the shell exports
as `CARDANO_BEAN_LIBSODIUM`, `CARDANO_BEAN_LIBSECP256K1` and `CARDANO_BEAN_LIBBLST`, or pass
`-Dcardano.bean.libblst.path=<dir>/libblst.dylib` (`Bls12381.java:122`). Also pass
`--enable-native-access=ALL-UNNAMED`, and point `-Djava.io.tmpdir` at a directory that the system
does not clean (the archives are unpacked there).

Speed (S3a, 2026-10-07; development machine, public Mithril CDN, other jobs running, so read the
ratios, not the absolute seconds; logs `bean-agent-work/grok/logs/s3a-measure-*.log`). The
distribution of 3ed1a8468 fetched one archive at a time and made the range store durable
per 15-block range (three `fsync` calls per range). Measured with the phase timers
(`-Dcardano.bean.mithril.metrics.timers.enabled=true`):

| Run (mainnet chunks 0..24) | Wall | Where the time went |
|---|---|---|
| Sequential, per-range fsync (3ed1a8468 behaviour, chunks 7..24 of the resumed run) | 726 s for 18 chunks, about 40 s per chunk | `fsync` in the range store 413 s (57%), download 212 s (29%), certification 54 to 125 s in later runs (one-off; here it is inside fetch wait, 307 s minus 212 s); decode, SHA-256, reconstruction, cursor: under 3 s together |
| `--fetch-threads 8`, per-range fsync (fix A only) | 839 s for 25 chunks, about 34 s per chunk | `fsync` 614 s (73%); download hidden behind it (594 s summed over 8 threads). Parallel fetch alone does NOT speed up Byron: the run is fsync-bound |
| `--fetch-threads 8`, one commit per chunk (A + B, the default) | 181 s for 25 chunks (a one-off certification of roughly 100 s is inside it) | `fsync` 0.4 s; the run is download-bound (609 s summed over 8 threads). Output files byte-identical to both runs above (SHA-256 of `ctx-ranges.bin`, `ctx-ranges.ckpt`, `cdb-digests.bin(.crc)`, `backfill.cursor` equal; `logs/s3a-byte-identity-real-0-24.txt`) |

Whole early history with the default flags: chunks 0..260 (all of Byron plus the first Shelley chunks)
in 663 s including 54 s certification, 0.43 chunks/s on average, 4.9 GB of unpacked data; 98 s of that
is the consumer's own work (decode, SHA-256, reconstruction, append, commit, cursor), the rest is
download. Chunks 261..420 (early Shelley, about 1,060 blocks per chunk): 90 s for 160 chunks after the
certification, 0.56 s per chunk. The owner's sequential run measured 4.3 s per Shelley chunk on
chunks 225-253 (11 of 14 samples in the download), so 8 threads are about 7 times faster there
(a plain `curl` of 8 Shelley archives in parallel took 5 s against 4.2 s each one at a time:
`logs/s3a-shelley-download-scaling.txt`). Later chunks are larger; the remaining cost is the
download volume (about 56 GB) over the link, which this tool no longer serialises. The full-mainnet
time is measured (plan `2026-10-04-mithril-full-signer-implementation.md` section 13): about 2 h 21 min
of running time for chunks 0..9242 (99 min for 0..5378, 42 min for 5379..9242), instead of 11+ hours; the
last leg ran at 1,613 blocks/s and 24.7 MB/s uncompressed and is bound by download and unpack (15,985 s
summed over 8 threads against 915 s of block decode and 99 s of fsync). Read the progress line, whose rate is
the MARGINAL chunks/s over the last 60 s. If the progress line shows `fetch wait` dominating, raise
`--fetch-threads`; if the table shows decode or append dominating, the CDN is no longer the limit.

Memory and disk bound of the parallel fetch (`PrefetchingChunkSource`): at most `2 x
--fetch-threads` chunks are in flight or buffered (16 at the default), and a chunk other than the
next one is not started while 512 MiB of completed chunks wait (`PREFETCH_BUFFER_BYTES`). The byte
bound is soft: the size of a chunk is known only when it completes, so up to `threads - 1` fetches
already running can add to it. Heap use, typical mainnet chunk (25 MB unpacked): the buffer plus 8
fetches that each hold their three files twice for a moment, plus the consumer's copies, about 1.2
GiB. Worst case, every running fetch at the documented 128 MiB chunk bound: about 4.5 GiB. MEASURED on the full
mainnet backfill (plan section 13): the live set after GC reached 2.9 GB and the heap peaked at the 6 GB limit
that was set, so `-Xmx3g` is too low for chunks 2,500 to 4,500. Run BOTH tools (backfill and decode scan) with
`-Xmx6g` at the default 8 threads, and lower `--fetch-threads` only if the heap must be smaller. Temporary disk: each running fetch unpacks its
archive under `java.io.tmpdir` and removes it at once, so the pre-flight asks for `--fetch-threads`
times 128 MiB (1 GiB at the default). Every temporary directory is removed on success, on failure and
on close (`PrefetchingChunkSourceTest.everyTempDirIsRemovedOnSuccessFailureAndClose`).

Fast path is the default (owner directive, 2026-10-07: "the fast path is always the default, the slow path only a
backup"). Both tools start with 8 fetch threads and, in the backfill, one range-store commit per chunk
(`MithrilHistoryBackfillMain.DEFAULT_FETCH_THREADS`; `perRangeFsync` is false unless `--per-range-fsync` is given;
`RetryingChunkSourceTest.bothToolsDefaultToTheFastPathAndTheRetryIsOnByDefault`). `--fetch-threads 1` and
`--per-range-fsync` are a BACKUP for diagnosis: use them only to isolate a fault, never for a real run.

Bounded retry of a fetch failure: `MithrilCdnClient` retries a few times with a short backoff. A failure that
outlasts that (the live run stopped for 5.5 h on one `Connection reset`) is retried by `RetryingChunkSource`, in
both tools, for up to `--fetch-retry-minutes` of wall-clock time per chunk (default 30; 0 turns it off), with a
doubling backoff from 5 s to 60 s and a `WARNING` line on every attempt. Only network-class failures are retried:
socket errors (reset, refused, timeout), HTTP timeouts, name resolution, a stream cut short, a TLS transport error
that is not a certificate rejection, and an HTTP 5xx. A 4xx, a corrupt archive, a digest mismatch and a
verification failure of the digest list are never retried (the retry sits below the certified-digests gate).

Crash safety of the batch commit (default; `--per-range-fsync` turns it off): the range store is
made durable once per chunk, after that chunk's appends and digest append and before the cursor is
saved. The data file is forced first and the checkpoint is then replaced atomically, so a kill at any
step leaves the store at its last commit (a half-written batch past the checkpoint is discarded when
the tool opens the store again) and the cursor at or behind it. The resume steps that the per-append
tool already had absorb that. The on-disk formats did not change: a work directory begun by 3ed1a8468
resumes with this tool, and a committed work directory opens with the node's own `open()`. The node's
`SettledRangeAppender` is unchanged (per-append durability, refusal of more than one uncommitted
record). A work directory killed mid-batch and then opened by the OLD tool (or by the node) is
refused because of the longer uncommitted tail; open it once with this tool, or rebuild it.

Arguments (`MithrilHistoryBackfillMain.parseArgs`):

| Flag | Meaning |
|---|---|
| `--network` | `mainnet` (default), `preprod`, `preview`. Selects the chunk geometry and the network magic. |
| `--from-chunk` | First chunk, default 0. A saved cursor overrides it upward (resume). |
| `--to-chunk` | Last chunk, INCLUSIVE. Required. |
| `--work-dir` | Output and cursor directory. Required. The run holds a single-writer lock on it (`work.lock`, `FileChannel.tryLock`, shared with the decode scan, section 3.1); a second process on the same directory stops at once. The kernel frees the lock when the process dies. |
| `--digests-file` / `--digests-url` | The certified digests list (JSON). Fetched with a 2 min timeout and a 64 MiB cap, no redirects. About 3.2 MB on mainnet. |
| `--cdn-template` | Archive URL with `{immutable_file_number}`. Default is built in for mainnet only (`MithrilCdnClient.MAINNET_URL_TEMPLATE`). Other networks need it explicitly. |
| `--genesis-hash` | Hex of the configured genesis hash. Default built in for mainnet only (`GenesisAnchors`). Other networks need it explicitly. |
| `--fetch-threads` | Archives fetched in parallel, 1 to 64, default 8 (the fast path). 1 is the old one-at-a-time behaviour, a BACKUP for diagnosis. Use `-Xmx6g` at 8 (see the bound above). |
| `--per-range-fsync` | BACKUP, for diagnosis: make every 15-block range durable on its own (the behaviour before S3a). Default: one durable commit per chunk. |
| `--fetch-retry-minutes` | Wall-clock window for retrying one chunk's network-class fetch failure, 0 to 1440, default 30; 0 = off. A verification failure is never retried. |
| `--aggregator` | The Mithril aggregator that certifies the digest list. Default: the public aggregator of `--network` (`CertifiedRoots.defaultAggregator`: `release-mainnet`, `release-preprod`, `pre-release-preview`). |

Inputs and trust: the digests list must be the certified one, and the tool now checks it
(`CertifiedDigestsSource`, `CertifiedRoots.requireDigestListCertified`). Before the FIRST archive is
requested (S3a: with parallel fetch no archive may run ahead of the check), the tool computes
the Merkle root over the list (`CardanoDatabaseDigests.rootHex`) and looks for a CardanoDatabase
certificate among the aggregator's newest 20 (`SignerAggregatorClient.LIST_MAX_ITEMS`) whose
`cardano_database_merkle_root` equals it. It then verifies that certificate's chain down to the
bundled genesis verification key (`MithrilCertificateChain.verifyChain`,
`node-app/src/main/resources/mithril/vkeys/<network>/genesis.vkey`). It prints
`digest list certified: root <hex> = certificate <hash> (immutable file <n>, chain of <c> certificates verified to the genesis key)`.
If no listed certificate carries the root, or the chain fails, the run stops with `backfill
stopped: ... not the certified list ...` or `... does not verify to the bundled genesis ...` and
a non-zero exit. Nothing was downloaded and no store was written. The check runs once per process, so a resumed run needs a list that is still among the 20
newest. Fetch a fresh list with `--digests-url` for every run or resume (a newer list has the same
digests for the older chunks).

The chain check accepts STM lottery index 0. Commit 0c7124a82 applied that fix (upstream signers
draw `for index in 0..m`, `mithril-stm` `proof_system/concatenation/signer.rs:82`, and the
verifier bound is `index > m`, `single_signature.rs:64`, both at `3f6cb73f`). A live mainnet chain
of 122 certificates verifies with the production verifier. After the chain check the verified tip's
`cardano_database_merkle_root` must equal the list's root again, so an aggregator that answers the
same hash differently on two fetches cannot pass a forged list.

What it verifies per chunk (`HistoryBackfillRunner.run`):

1. SHA-256 of `<nnnnn>.chunk`, `.primary` and `.secondary` equals the digest in the list.
2. Every block's `prevHash` links to the previous block. The first block links to the configured
   genesis hash. A resumed run links to the hash saved in the cursor.
3. `.primary` and `.secondary` are reconstructed from the chunk's blocks and must equal the
   downloaded bytes exactly (every chunk, not only Byron).
4. The digest trio is appended to `cdb-digests.bin` (an existing entry must be equal) and the
   block transaction hashes are folded into `ctx-ranges.bin` through `TxRangeAccumulator`.

Any failure stops the run with `backfill stopped: <reason>` on stderr and a non-zero exit. Nothing
is skipped or guessed. The cursor is saved last, so a crash leaves the cursor one chunk behind the
stores and the idempotent steps absorb it.

Resume: run the same command again (same `--work-dir`). `backfill.cursor` carries the last chunk,
its last block hash and number, and the open 15-block range, so a resumed run commits the same roots
as an unbroken one. A cursor written before the ZD203/ZD204 cursor checks is refused (exit 2):
use a fresh `--work-dir` for it. A cursor ahead of the range store fails closed
(`backfill.cursor is ahead of the range store`): rebuild the work directory.

Output files in `--work-dir`: `ctx-ranges.bin`, `ctx-ranges.ckpt`, `cdb-digests.bin`,
`cdb-digests.bin.crc`, `backfill.cursor`, and the empty lock file `work.lock`. The final lines are `chunksProcessed=... blocksProcessed=...
txHashesExtracted=... bytesProcessed=... elapsed=...`, `throughput: ... blocks/s, ... MB/s` and
`rangeStore.settledEnd()=... digestCache.contiguousFrom0()=...`. The throughput of a real run is
not measured yet (plan section 11, S3 step 1).

Disk and bandwidth: one archive is held at a time and deleted before the next download. The
pre-flight (`HistoryBackfillRunner.diskPreflight`) aborts before downloading if the work
filesystem has less than 64 MiB free or `java.io.tmpdir` has less than 128 MiB (a floor sized on
the documented worst-case chunk, not a measured maximum). Mainnet needs about 56 GB download for
chunks 0..N (plan section 11). Peak memory is a few times the chunk size (follow-up, not
measured); give the JVM headroom (`-Xmx2g` above is a starting point, not a measured value).
Archive downloads retry 5xx and I/O errors with doubling backoff and never retry a 4xx
(`MithrilCdnClient.sendWithRetry`).

The seed must include `chunkNoOfSlot(db.firstSlot())` INCLUSIVE, where `db` is the producer's
ImmutableDB. Choose `--to-chunk` at or above the chunk holding the producer's first retained
block. A seed that ends one chunk earlier leaves the CDB gate closed for good:
`IncrementalTrioDigester.gateState` reports `STORE_STARTS_AT_OR_AFTER_NEXT_CHUNK` and the extender
logs `cdb-cache-extender: store starts in chunk <F> ...` (`IncrementalTrioDigester.java:83-90`).
For CTx, the backfill must reach a `settledEnd` at or after the producer's first retained block, on
a 15-block boundary, and in Conway or later where the producer decodes (section 2).

### 3.1 The history decode scan (deploy gate for decoder changes)

Class `com.zw3rk.bean.node.mithril.history.MithrilHistoryDecodeScanMain` (`history/`). The
owner's gate for a decoder change is "fix, replay history, then deploy": a decoder that newly
refuses bytes the chain already holds wedges a node. This tool replays the stored history against
the decoders in the build and counts what they refuse. Run it OFF the producer, like the backfill,
and from the same distribution. It keeps no block data and changes no decoder.

```
nix develop -c gradle :node-app:installDist -PbeanCutSha=<40-hex commit>
nix develop -c java -Xmx6g -XX:-OmitStackTraceInFastThrow --enable-native-access=ALL-UNNAMED \
  -Djava.io.tmpdir=<dir not cleaned> -cp 'node-app/build/install/node-app/lib/*' \
  com.zw3rk.bean.node.mithril.history.MithrilHistoryDecodeScanMain \
  --network mainnet --from-chunk 0 --to-chunk <N> --work-dir <dir> \
  --digests-url https://aggregator.release-mainnet.api.mithril.network/aggregator/artifact/cardano-database/digests
```

Keep `-XX:-OmitStackTraceInFastThrow`: HotSpot otherwise drops the message and stack trace of a
repeated implicit exception (an `ArrayIndexOutOfBoundsException` finding then shows frame `-`).
Run it inside the Nix dev shell: the certificate check needs `libblst` (section 3). The arguments are
the backfill's (`--network`, `--from-chunk`, `--to-chunk`, `--work-dir`, `--digests-file` /
`--digests-url`, `--cdn-template`, `--fetch-threads`, `--aggregator`, `--genesis-hash`) except
`--per-range-fsync`, which is refused. `--genesis-hash` is the hash the span's first block must link
to; without it a span starting at chunk 0 uses the built-in anchor (mainnet) and any other span does
not check the first block's link (every later link is checked). The tool takes the same
single-writer lock on `--work-dir` as the backfill (`work.lock`, `FileChannel.tryLock`): a second
process on that directory stops at once with exit code 2.

Trust is the backfill's: the digest list must equal a chain-verified certified root before the first
archive is requested, and the SHA-256 of every `.chunk`, `.primary` and `.secondary` must equal the
list. Blocks must hash-chain-link. The scan does not reconstruct the index files (the backfill's
OQ-1a check): it asks a different question.

What it decodes, per block (`HistoryBlockDecode`), with containment OFF for counting:

| Era (`eraIdx`) | Decode |
|---|---|
| Byron (0 EBB, 1 main) | `ByronBlock.decode` (header) and `ByronTx.decodeBlockTxs`. Counted as `byron`, apart from the others. |
| Conway (7), Dijkstra (8) | The follow path's own calls: `BlockView.decode` (envelope, header, transaction-part grammar at the era's decoder version) and `ConwayShapedBody.of` (typed decode of every transaction). A transaction the block decoder keeps as undecoded (`BlockTransaction.decoded()` false) is a finding. |
| Shelley to Babbage (2 to 6) | `BlockView` does not parse these. The follow-path decoder set is run: the same envelope split at `TxPartGrammar.decoderVersionOfBlockArm` (segment index clamped as the node does), then `ConwayBlockBody.decode(segments, true, version)`. This is stricter than the from-genesis fold (`MultiEraReplay.decodeOne`): it also runs the strict block-vector check and the auxiliary-data grammar, so a pre-Conway finding may be one the fold would not raise (a false finding, never a false clean). |
| Shelley to Dijkstra (2 to 8), header | After the body, `HeaderFacts.decodeBlockArm` runs the consensus-side header decoder the follow path and the sinks run (`TPraosHeader` for 2 to 5, `PraosHeader` for 6 to 8). `HeaderValidator.verify` (VRF and KES, which need ledger state) and the package-private `HeaderValidator.readHeaderFields` are NOT covered: a header-decoder fix that changes which header fields are read or checked still needs its own guard before merge (the triage finding: the typed header reader skips fields the upstream decoder reads). |
| Shelley to Dijkstra (2 to 8), the fold's readers | On every transaction that decoded and is valid (the node folds only those), the typed re-readers of the body: `StakeDelegationCerts.fromTxBody` (arms 2 to 8; consensus `LedgerStateTracker.applyTxBody`, from-genesis `MultiEraStakingReplay`) and `DelegationCerts.fromTxBody` (arms 7 and 8; `GovernanceTracker`). A throw is a finding on that transaction: on the node it is a sigma fold failure that vetoes leadership. `Governance.fromTxBody` already runs inside `ConwayTx.decodeBody`. A Dijkstra `sub_transactions` hierarchy is refused by the block decoder and so is already a finding; its levels are NOT read one by one as `LedgerStateTracker` does. |
| Conway, Dijkstra (7, 8), body hash | `BlockView.bodyHashMatches` against the header's body hash, as the fetch verifier does; a mismatch is a block finding. The hash depends on where the grammar ends each segment, so a decoder change that moves a segment end shows here. For arms 2 to 6 the same check runs through `SegwitBlock.computedBodyHash` against `HeaderFacts.blockBodyHash`. |
| Arm above 8 | A block finding "unparsed era", as the node refuses an unparsed era. |

The pre-Conway envelope split is `SegwitBlock.decode`, the node's own call (no private copy), so the
segment index clamp and an indefinite-length era block behave as on the node.

Coverage limit: the scan is a decode gate, not a fold replay. It does not run the other typed body
re-readers the node runs: `UpdateProposals.fromTxBody` (pre-Conway; `LedgerAccountingProvider`),
`LedgerTransactionProjection.fromBody` and `LedgerStateEventProjection.fromBody`
(`LedgerAccountingProvider`), and `Governance.fromTxBodyWithRaw` (`GovernanceTracker`). A change to
the protocol-parameter-update or governance readers needs a fold replay as well.

A block the decoder refuses is a finding on the block (`txIndex` = `block`); the scan goes on with
the next block. A chunk whose framing the grammar refuses is re-framed item by item so that the
refused block is named; a remainder that cannot be framed even structurally is one finding that
carries the framing refusal ("chunk remainder cannot be framed ... the grammar refused it").
After the first refused item in a chunk the structural re-framing can end an item at a different
place than the grammar does, so findings after the first one in the same chunk may be framing
fallout. Fix and re-run the first one before trusting the rest.

A finding line reports the ROOT cause: the decoders wrap a refusal (`SegwitBlock.decode` as
"malformed era block", `PraosHeader`/`TPraosHeader` decode as "malformed ... header"), so the
exception column is the class of the deepest cause, the message column is the wrapper message,
then ` <- `, then the root message, and the frame column is the first bean frame of the root.

Strict-wire posture: the scan reads `-Dcardano.bean.strict-wire.enforce` from its own JVM and
prints it in the startup line (`strictWireEnforce=...`). Run the scan with the same
`-Dcardano.bean.strict-wire.enforce` value as the deployed producer, or it under-reports.

If a full scan from chunk 0 stops at the Byron-to-Shelley boundary with a hash-chain break (exit
2), compare `ByronBlock.hash()` of the last Byron block with the `prev_hash` of the first Shelley
block first.

Output in `--work-dir`: `scan-chunks.tsv` (chunk, era, blocks, transactions, findings),
`scan-findings.tsv` (one line per finding: chunk, slot, block hash, transaction index, exception
class, message, first bean stack frame), `scan-summary.json` (totals, per-era first and last chunk,
blocks, transactions and findings, and the per-chunk rows), `scan.cursor`. Progress lines show the
marginal blocks per second since the previous line (every 30 s). The last lines are one per era and
`TOTAL blocks=... transactions=... findings=...`.

Exit code: 0 only if the scan finished with zero findings; 1 if it finished with findings; 2 if it
stopped on a trust or I/O failure (digest mismatch, hash-chain break, CDN error, directory in use) or
on any unexpected crash (the stack trace goes to stderr). Exit 1 is only ever "finished with findings".
Resume: run the same command again. The cursor holds the last finished chunk, its last block hash and
the lengths of the two `.tsv` files; a resumed run cuts both files back to those lengths first, so a
crash cannot duplicate or lose a chunk's lines. A cursor of another network or another
`--from-chunk` is refused: use a fresh work directory for a different span. A cursor written
before the ZD203/ZD204 cursor checks (a missing network line, or fields that no longer agree) is
also refused (exit 2): start those runs again with a fresh `--work-dir`.

Pre-flight before a long scan: run chunks 207 to 208 (the Byron-to-Shelley boundary) and one chunk at
each era start (768, 1068, 1848, 3348, 6188) with a fresh `--work-dir` each; every one must exit 0.
The span's first block link is unchecked unless `--genesis-hash` is given.

## 4. Copy the two stores to a producer

1. Finish the backfill. Note the final `rangeStore.settledEnd()` and `digestCache.contiguousFrom0()`.
2. Set the entities to `off` (the default) or stop the node. The stores are opened at signer
   start only. No two processes may write one store.
3. Copy `ctx-ranges.bin`, `ctx-ranges.ckpt`, `cdb-digests.bin`, `cdb-digests.bin.crc` into
   `<db>/mithril/`. Do not copy `backfill.cursor`. Copy each pair as a pair, and the `.ckpt` and
   `.crc` files with their data file. Same user and mode as the node.
4. Run `MithrilStoreVerifyMain` on the copied directory (section 5). The CDB store verifies
   against a listed certificate when one is covered. The CTx store needs `--ctx-certificate <hash>`
   (a listed CTx certificate is always above `settledEnd`; section 5 Limits). Do not delete a
   refused file in place. On the producer, check B is the CTx check.
5. Start with the entities in `shadow`. A refusal shows as the ERROR line of section 1. Do not
   delete a refused file in place. Move it aside and copy again.

## 5. Verify the stores against certified roots

Class `MithrilStoreVerifyMain` (`MithrilStoreVerifyMain.java`, `CertifiedRoots.java`). Read-only:
it copies the store files to a scratch directory under `java.io.tmpdir` and opens the copies, so
nothing in `--dir` changes and a running node's files are not locked.

```
java -Xmx2g -cp 'node-app/build/install/node-app/lib/*' \
  com.zw3rk.bean.node.mithril.MithrilStoreVerifyMain \
  --network mainnet --dir <directory holding ctx-ranges.bin(+.ckpt) and cdb-digests.bin(+.crc)> \
  [--aggregator <url>] [--ctx-certificate <hash>] [--cdb-certificate <hash>]
```

`--network` is `mainnet` (default), `preprod` or `preview`. `--aggregator` defaults to the public
aggregator of the network. `--ctx-certificate` and `--cdb-certificate` name the certificate to use
(see Limits below; a CTx store needs `--ctx-certificate`). Per store the tool:

1. Takes the certificate named by the flag, or else the newest of the aggregator's 20 listed
   artifacts of the kind (`/artifact/cardano-database`, `/artifact/cardano-transactions`) that the
   store covers. CDB: immutable file number below `contiguousFrom0`. CTx: block number `bn` with
   `bn + 1 <= settledEnd`.
2. Fetches that certificate and its whole chain, and verifies it with the existing
   `MithrilCertificateChain.verifyChain` down to the bundled genesis key. No new crypto.
3. Compares the store's root with the certified one. CDB: `merkleRoot(<immutable file number>)`
   against `cardano_database_merkle_root`. CTx: `CtxMessageBuilder.rootCoveredBySettled` (below the
   frontier, `bn + 1 < settledEnd`, the bagged `rebuildPeaksAt(bn)`; at it, `bn + 1 == settledEnd`,
   the bagged peaks) against `cardano_transactions_merkle_root`. The CTx certificate's signed
   `latest_block_number` must equal the listed `bn`.

Output, one verdict line per store, then a `RESULT` line:

```
CardanoDatabase: VERIFIED at immutable file <n> (epoch <e>): root <hex> equals the certified root of certificate <hash> (chain of <c> certificates verified to the genesis key)
CardanoDatabase: MISMATCH at immutable file <n>: store root <hex> but certified root <hex> (certificate <hash>)
CardanoDatabase: NOT VERIFIED: <reason>
CardanoTransactions: (the same three shapes, "block <bn>")
RESULT: VERIFIED            (or: RESULT: NOT VERIFIED)
```

Exit code: 0 only if both roots match. 1 for any MISMATCH or NOT VERIFIED: an absent store file
(`... not found in <dir>`), a store refused on open (the message is the open refusal, section 2),
no listed certificate covered, an aggregator error, or a chain that fails
(`NOT VERIFIED: certificate check failed: ... does not verify to the bundled genesis ...`). 2 for
bad arguments. A MISMATCH names the store root and the certified root.

Limits, stated plainly:

- A store settles at most at the ImmutableDb tip (`SettledRangeAppender.SettledBlocks.of` uses
  `db.tipNumber()`, and `storage/ChainDb.java` keeps the newest k blocks volatile), so
  `settledEnd <= tip - k` (k = 2160 on mainnet and preprod). The aggregator lists only its 20
  newest artifacts per kind (`SignerAggregatorClient.LIST_MAX_ITEMS`). Measured on mainnet on
  2026-10-05: the 20 listed CTx certificates span about 570 blocks (about 3 h 17 min), the 20
  listed CDB certificates about 4.5 days. The listed CTx certificates are therefore ALWAYS above a
  store's `settledEnd`. Without `--ctx-certificate`, the CardanoTransactions line is `NOT
  VERIFIED: ... (the listed ones are newer than any settled store; pass --ctx-certificate <hash>
  ...)` for a fresh backfill and for a caught-up producer store alike. That is expected, not a
  store defect. Re-measure the spans: save `GET <aggregator>/artifact/cardano-transactions` and
  read the block numbers and `created_at` values.
- `--ctx-certificate <hash>` (and `--cdb-certificate <hash>`) fetch that certificate by hash. The
  aggregator still serves old certificates by hash (a 2-day-old mainnet CTx certificate returned
  200). The tool verifies its chain to the bundled genesis key, takes `bn` from the SIGNED
  `latest_block_number`, and requires `bn + 1 <= settledEnd` (CDB: immutable file number below
  `contiguousFrom0`). A certificate of the other kind is refused. A certificate above the store
  prints `NOT VERIFIED: ... the signed block number of certificate <hash> is above that`.
- How to get a hash for a CTx store. Save `GET <aggregator>/artifact/cardano-transactions` when
  you start the backfill (or use any earlier saved listing); each row has `certificate_hash` and
  `beacon.block_number`. Pick a row whose `block_number + 1 <= settledEnd` of the finished store.
  A row from the start of the backfill passes once the store has settled beyond that block, about
  12 h of chain on mainnet. Run the tool again with that hash.
- For a producer copy, check B (shadow `MATCH` on the producer, below) stays the CTx check: the
  node compares each new sealed artifact itself.
- The existing verifier does not recompute a certificate's `hash`, and a CardanoDatabase beacon is
  not in the signed message. A wrong beacon can only make a good store look wrong. It cannot make a
  wrong store look right.
- A `does not verify to the bundled genesis verification key` result is real evidence, not a tool
  defect. The index-0 verifier bug is fixed (commit 0c7124a82; upstream `signer.rs:82` and
  `single_signature.rs:64` at `3f6cb73f`). Likely causes: the wrong `--network` or `--aggregator`,
  a wrong genesis key, or a forged or incomplete chain. Stop. Do not use the list or the stores
  until the cause is known.

Other checks:

A. Digest list vs certificate (off-box): the backfill tool does it itself (section 3). The opt-in
   test `CardanoDatabaseDigestsTest.liveDigestsRootMatchesCertificate` is the older, manual form.
B. On the producer, in `shadow` mode, with the real stores: the node recomputes the CDB and CTx
   message for each sealed artifact and compares it with the certificate (`ShadowComparator`).
   `mithril: shadow MATCH <Kind> <beacon>` on the first beacons after the copy is the check that
   the copied stores reproduce the certified roots. A `mithril: shadow MISMATCH <Kind> <beacon>
   first differing part: <part>` means the store or the code is wrong. The entity auto-disables
   (section 7). Do not sign.
C. The rollout gates of section 6.

`TxRangeRootStoreFile` has no per-record CRC (class Javadoc of `rebuild`): a torn root inside a
full-length record is accepted on open. `MithrilStoreVerifyMain` and check B are the guards for
that. The CDB cache has the CRC sidecar, so it detects such damage on open.

## 6. Rollout gates and the series that measure them

Gates (plan section 2.4). Preprod first, then mainnet. Zero MSD and forge-path regressions
throughout.

| Gate | Pass condition | Series and log lines |
|---|---|---|
| CSD preprod | at least 2 epochs of byte-exact shadow | `bean_mithril_shadow_total{kind="CardanoStakeDistribution",verdict="MATCH"}` rises, `verdict="MISMATCH"` stays 0. Log `mithril: shadow MATCH CardanoStakeDistribution <epoch>`. |
| CTx preprod | at least 48 h (about 300 certificates), at least 99 % MATCH, `BEACON_VISIBLE_TO_POST` p95 at most 30 s | MATCH/(MATCH+MISMATCH) from `bean_mithril_shadow_total{kind="CardanoTransactions",...}`. Latency: `bean_mithril_timer_seconds{kind="CardanoTransactions",timer="BEACON_VISIBLE_TO_POST",quantile="0.95"}` (seconds; needs `cardano.bean.mithril.metrics.timers.enabled=true`; the timer exists in `sign` mode only, because `markVisible` runs on the sign path, so the p95 gate cannot be measured in the preprod shadow phase: measure it in preprod `sign` mode, or add a shadow-side timer; S3 decides). |
| CDB preprod | at least 4 beacons MATCH | `bean_mithril_shadow_total{kind="CardanoDatabase",...}` |
| Mainnet | one full epoch of byte-exact shadow per entity before it is enabled to sign | same series on the mainnet node |

All series come from `MithrilPrometheus.java` and appear on `/metrics`:

- `bean_mithril_shadow_total{kind,verdict}`: kind is the wire tag (`MithrilStakeDistribution`,
  `CardanoStakeDistribution`, `CardanoDatabase`, `CardanoTransactions`), verdict `MATCH` or
  `MISMATCH`. In `sign` mode it also counts the post-seal comparisons (`postSealCheck` calls
  `recordShadowResult`), so a `sign` run mixes both. Judge a gate in `shadow` mode.
- `bean_mithril_responses_total{kind,bucket}`: bucket is `ACCEPTED_201`, `QUEUED_202`,
  `ALREADY_CERTIFIED_410`, `BAD_REQUEST_400`, `NOT_FOUND_404`, `SERVER_ERROR_5XX`, `OTHER`.
- `bean_mithril_entity_enabled{kind}`: 1 enabled, 0 disabled by the policy. MSD is always 1.
- `bean_mithril_timer_seconds{kind,timer,quantile}` and `_count`: timers `TAIL_BUILD`,
  `MAP_ROOT`, `DIGEST`, `MARK_READ`, `BEACON_VISIBLE_TO_POST`; quantiles 0.5, 0.95, 1.
- `bean_mithril_entity_events_total{name}`: runtime counters. Names that exist: `runs_full`,
  `runs_ctx`, `run_errors`, `summary_errors`, `entity_faults`, `maintenance_errors`,
  `ctx_appender_blocked`, `csd_guard_waits`, `epoch_skew_waits`, `held_persist_errors`, and per
  kind `kind_errors_<Kind>`, `unavailable_<Kind>`, `shadow_unavailable_<Kind>`,
  `post_seal_match_<Kind>`, `post_seal_mismatch_<Kind>`, `post_seal_unavailable_<Kind>`,
  `post_seal_errors`, `m7_held_<Kind>`, `m7_window_expired_<Kind>`. A counter appears after its
  first increment.

Every 5 minutes the runtime logs one INFO line `mithril: entity counters name=value ...` with the
same counters, the response buckets (`<Kind>.<BUCKET>=n`), shadow verdicts (`<Kind>.shadow_<V>=n`)
and, when timers are on, `<Kind>.<TIMER>{n= p50= p95= max=}`. The loop logs
`mithril: state <OLD> -> <NEW> (epoch <E>)` only when the best outcome changes.

## 7. Disable and re-enable

States (`EntityPolicy.java`):

- Automatic disable: a shadow or post-seal MISMATCH (`mithril: disabling <Kind> (AUTOMATIC): shadow
  MISMATCH (REVIEW M8)`), or two CONSECUTIVE HTTP 500 responses. 3 consecutive clean shadow MATCHes
  lift an AUTOMATIC disable (`DEFAULT_CLEAN_MATCHES_TO_REENABLE`). The seed parts of a shadow
  comparison come from the certificate, so those matches are no evidence that a seed-part fault is
  gone (follow-up, plan section 10).
- MANUAL disable: a Throwable in entity code disables csd, ctx and cdb together (`mithril:
  ENTITIES DISABLED after <Class> in <where>`, ERROR; counter `entity_faults`). Clean matches NEVER
  lift it. It survives restarts.
- MSD is never disabled by any of this.

Manual stop without a restart is not available. To stop an entity: set its mode to `off` and
restart, or leave it `shadow` (never posts).

Re-enable: restart the node with `-Dcardano.bean.mithril.<entity>.reenable=true` for exactly that
entity (`csd`, `ctx`, `cdb`). At wiring it clears the persisted disable, whatever its origin, resets
that entity's counters, persists the result, and logs at WARNING
`mithril: cardano.bean.mithril.<e>.reenable=true: <Kind> was disabled (<ORIGIN>): <reason> -- cleared; remove the property after this boot so a later fault is not cleared again`
(or `... was not disabled`). Other entities are untouched. `msd` is ignored. Remove the property
after that boot: if it stays, the next restart clears the next fault too. Without it a disable
survives restarts (`MithrilEntityReenableTest`).

Corrupt `state.log` (owner decision 2026-10-06, `EntityPolicy.loadPersistedState`): the file is
moved to `state.log.corrupt-<UTC>` at WARNING, nothing from it is applied, and every non-MSD kind
(csd, ctx, cdb) starts DISABLED with origin MANUAL and the reason `policy state.log was corrupt and
quarantined: disable flags unknown, kept off until the operator re-enables`. One WARNING `mithril:
disabling <Kind> (MANUAL): ...` per kind, and the state is written once. Clean shadow matches never
lift it. It survives restarts. Read the quarantined file to see what had been disabled, then
re-enable each entity you want with `-Dcardano.bean.mithril.<e>.reenable=true` for one boot. MSD
is never affected (`EntityPolicyQuarantineFailClosedTest`).

## 8. The wrong-message policy

A signature over a wrong message is accepted for authentication, then either rejected with HTTP 500
or buffered (202) and silently dropped. Bean therefore:

- Posts at most 3 attempts per (kind, beacon) (`FileBeaconLedger.MAX_ATTEMPTS_BEFORE_EXHAUSTED`).
  Only a real POST counts as an attempt.
- Waits between attempts: CTx 5/10/20 s, CDB 10/20/40 s, CSD and MSD 60/300/900 s
  (`EntityPolicy.backoffSeconds`). For scale, upstream open-message timeouts at `3f6cb73f` are CTx
  600 s, CDB 600 s, CSD 1800 s, MSD 3600 s (`signed_entity_type.rs:146-154`).
- Counts 500 only. 502/503/504 are inert (neither counted nor a reset). Any non-5xx resets the
  count. Two consecutive 500s auto-disable that kind.
- Holds a second beacon of a kind while the first answer was 202 and the first is not yet sealed,
  up to the open window (10 min CTx/CDB, 30 min CSD, 60 min MSD): `m7_held_<Kind>`,
  `m7_window_expired_<Kind>`.
- In `sign` mode, compares what it signed with the sealed certificate (`postSealCheck`, polled every
  30 s, at most 16 pending). A MISMATCH logs ERROR `mithril: post-seal MISMATCH ...; the entity is
  disabled` and disables the kind (AUTOMATIC). The pending set is in memory only: a beacon signed just
  before a restart is not compared afterwards (plan section 10 item 9(b), accepted).

## 9. Troubleshooting

Per `TickOutcome` (`MithrilSignerLoop.TickOutcome`; the loop reports the most significant outcome of
the tick):

| Outcome | Meaning | Look at / do |
|---|---|---|
| `INIT` | no epoch known yet | wait for the node to sync. |
| `REGISTERED` | key registered for the epoch | normal, once per epoch. |
| `ENTITY_NOT_ADVERTISED` | the aggregator does not allow the kind for this epoch (protocol-configuration of E-1) | nothing to do. For a new kind, check the aggregator `/protocol-configuration/{E-1}`. |
| `REGISTRATION_BLOCKED` | the sigma gate refused registration (bean's stake does not credit the pool) | log `mithril: NOT registering signer for epoch ...`. |
| `NO_OPEN_MESSAGE` | nothing to sign now, or one of: in backoff, M7 hold, aggregator epoch skew (`epoch_skew_waits`), loop not registered yet, seed parts not ready, another kind posted this run | normal. Persistent: check `epoch_skew_waits`, `m7_held_*`. |
| `CARDANO_DATABASE_UNAVAILABLE` | the CDB digest cache is not wired, the gate is closed, or the beacon cannot be built | `cdb-cache-extender: ...` WARNING (section 2/3), `unavailable_CardanoDatabase`. |
| `CARDANO_STAKE_DISTRIBUTION_UNAVAILABLE` | not wired (no ledger gate), the 5-block guard has not passed (`csd_guard_waits`), or the mark is missing (`bean's mark entering epoch N is not available`) | WARNING `mithril: CardanoStakeDistribution <key> cannot be built now`. |
| `CARDANO_TRANSACTIONS_UNAVAILABLE` | store not wired, store `settledEnd` below the beacon, or a root cannot be built | `ctx_appender_blocked`, `settled-range-appender: blocked ...`, `CtxMessageBuilder: cannot build the root for bn=...`. |
| `*_DISABLED` | mode is `sign` but the policy disabled the kind | section 7. A disabled kind in `sign` mode still compares in shadow, so it can recover when the disable was AUTOMATIC. |
| `ALREADY_SIGNED` | beacon already handled, exhausted (3 attempts), or answered 4xx (terminal) | normal. |
| `NOT_ELIGIBLE` | bean's key is not in the epoch signer set | the epoch's signer set does not hold the key yet (warm-up after registration). Compare `mithril: registered signer for epoch`. |
| `LOTTERY_LOST` | signed, won no lottery index | normal. |
| `SIGNED` | posted | `mithril: submitted single signature for <Kind> <key> (201|202)`. |
| `SHADOW_ONLY` | shadow compared, nothing posted | `mithril: shadow MATCH/MISMATCH ...`. |
| `ERROR` | recoverable error, retried next tick | WARNING lines `mithril: signer tick failed`, `entity run failed`, `<Kind> step failed (other entities unaffected)`, `POST failed`. |

Per HTTP status of the signature POST (`MithrilEntityRuntime.sign`, `AggregatorHttpException`):

| Status | Treatment |
|---|---|
| 201 | accepted. Ledger `SIGNED`. Resets the consecutive-500 count. |
| 202 | queued (message not yet open or buffered). Ledger `SIGNED`. Starts the M7 hold. A silent drop shows only in the post-seal check. |
| 410 | already certified or expired. Terminal, recorded as handled, no retry (success upstream). Bucket `ALREADY_CERTIFIED_410`. |
| 400, 404, any other 4xx | terminal, no retry, log `answered HTTP <n> -- terminal, not retrying`. Buckets `BAD_REQUEST_400`, `NOT_FOUND_404`, `OTHER`. Many 400s on one kind mean a message-format fault: stop signing that kind. |
| 500 | counted. The second in a row disables the kind (AUTOMATIC). Ledger `ERROR`, retried with backoff, 3 attempts per beacon. |
| 502, 503, 504 | inert for the policy (no count, no reset). Retried with backoff. |
| other 5xx (501, 505, ...) | bucket `SERVER_ERROR_5XX`. Inert for the policy, like 502/503/504: only exactly 500 counts, only a status below 500 or at or above 600 resets (`EntityPolicy.onHttpStatus`). Retried with backoff. |
| I/O failure (no status) | `POST failed (<exception>, attempt n)`, ledger `ERROR`, retried. |

Other symptoms:

- Entity disabled and nobody knows why: `grep 'mithril: disabling\|ENTITIES DISABLED'` in the node
  log, and read `<db>/mithril/policy/state.log` (space separated: kind, disabled, origin,
  consecutive500, cleanMatches, base64 reason).
- Store refused at boot: section 2. Move the files aside, copy again, restart.
- `mithril: ... is corrupt (...); moved to ...corrupt-<UTC> and starting empty`: a quarantine. For
  `state.log` see section 7.
- Backfill stopped: `not the certified list` (the list is stale or tampered: fetch a fresh one with
  `--digests-url`), `does not verify to the bundled genesis verification key` (real evidence: wrong network or key,
  or a forged or incomplete chain; stop and do not use the list or the stores, section 5),
  `hash-chain break`, `does not reconstruct byte-exact (OQ-1a check failed)`,
  digest mismatch, `disk pre-flight failed`, `HTTP <n>` from the CDN. Fix the cause. Never edit the
  stores. Run again for a resume.
