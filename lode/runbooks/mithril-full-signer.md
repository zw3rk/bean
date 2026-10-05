# Mithril full signer: operator runbook

Scope: the three optional entities (CardanoStakeDistribution `csd`, CardanoTransactions `ctx`,
CardanoDatabase `cdb`) next to the MithrilStakeDistribution (`msd`) signer. Plan:
`lode/plan/2026-10-04-mithril-full-signer-implementation.md` (sections 2, 8, 9, 10, 11).
Every statement below was checked against the code at the commit that added this file. File names
are under `node-app/src/main/java/com/zw3rk/bean/node/mithril/` unless a path is given.

Status: S2 code is merged. Nothing here is deployed. S3 (the real backfill, shadow runs and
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
| `policy/state.log` | `EntityPolicy` | per kind: disabled flag, origin (`MANUAL`/`AUTOMATIC`), reason, consecutive-500 count, clean-match count | Written whole and renamed (atomic). Corrupt: moved to `state.log.corrupt-<UTC>` at WARNING and the policy starts EMPTY, so every kind is ENABLED, including one that had been disabled. See section 7. |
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
downloads Mithril's own immutable archives (`<n>.tar.zst`), one at a time, and keeps only digests
and range roots.

Build and invoke (no Gradle task exists for it at HEAD; run the class from the installed
distribution):

```
nix develop -c gradle :node-app:installDist -PbeanCutSha=<40-hex commit>   # see root build.gradle.kts
java -Xmx2g -cp 'node-app/build/install/node-app/lib/*' \
  com.zw3rk.bean.node.mithril.history.MithrilHistoryBackfillMain \
  --network mainnet --from-chunk 0 --to-chunk <N> --work-dir /path/to/work \
  --digests-file /path/to/digests.json
```

(`--digests-url <url>` instead of `--digests-file`; one of the two is required.) The classpath form
is the standard one for the `application` plugin; it was not run for this runbook. Check it before
the S3 run.

Arguments (`MithrilHistoryBackfillMain.parseArgs`):

| Flag | Meaning |
|---|---|
| `--network` | `mainnet` (default), `preprod`, `preview`. Selects the chunk geometry and the network magic. |
| `--from-chunk` | First chunk, default 0. A saved cursor overrides it upward (resume). |
| `--to-chunk` | Last chunk, INCLUSIVE. Required. |
| `--work-dir` | Output and cursor directory. Required. |
| `--digests-file` / `--digests-url` | The certified digests list (JSON). Fetched with a 2 min timeout and a 64 MiB cap, no redirects. About 3.2 MB on mainnet. |
| `--cdn-template` | Archive URL with `{immutable_file_number}`. Default is built in for mainnet only (`MithrilCdnClient.MAINNET_URL_TEMPLATE`). Other networks need it explicitly. |
| `--genesis-hash` | Hex of the configured genesis hash. Default built in for mainnet only (`GenesisAnchors`). Other networks need it explicitly. |

Inputs and trust: the digests list must be the certified one. The off-box operator must check its
Merkle root against the `cardano_database_merkle_root` of a sealed CardanoDatabase certificate
before the run (section 5, check A). The tool verifies each chunk against the list but cannot
know the list is the certified one.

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
as an unbroken one. A cursor ahead of the range store fails closed
(`backfill.cursor is ahead of the range store`): rebuild the work directory.

Output files in `--work-dir`: `ctx-ranges.bin`, `ctx-ranges.ckpt`, `cdb-digests.bin`,
`cdb-digests.bin.crc`, `backfill.cursor`. The final lines are `chunksProcessed=... blocksProcessed=...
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

## 4. Copy the two stores to a producer

1. Finish the backfill. Note the final `rangeStore.settledEnd()` and `digestCache.contiguousFrom0()`.
2. Set the entities to `off` (the default) or stop the node. The stores are opened at signer
   start only. No two processes may write one store.
3. Copy `ctx-ranges.bin`, `ctx-ranges.ckpt`, `cdb-digests.bin`, `cdb-digests.bin.crc` into
   `<db>/mithril/`. Do not copy `backfill.cursor`. Copy each pair as a pair, and the `.ckpt` and
   `.crc` files with their data file. Same user and mode as the node.
4. Start with the entities in `shadow`. A refusal shows as the ERROR line of section 1. Do not
   delete a refused file in place. Move it aside and copy again.

## 5. Verify the stores against certified roots

There is no standalone verify command at HEAD. These checks exist:

A. Digest list vs certificate (off-box, before copying). Opt-in test
   `CardanoDatabaseDigestsTest.liveDigestsRootMatchesCertificate`
   (`-Dbean.mithril.digests=<file> -Dbean.mithril.cert.root=<hex>`;
   `node-app/build.gradle.kts` does not forward these two properties at HEAD, per the S2d
   follow-up, so run it with the JUnit console or add the forwarding). It recomputes the MMR root of
   the list and compares it with the certificate's signed root.
B. On the producer, in `shadow` mode, with the real stores: the node recomputes the CDB and CTx
   message for each sealed artifact and compares it with the certificate
   (`ShadowComparator`). `mithril: shadow MATCH <Kind> <beacon>` on the first beacons after the
   copy is the check that the copied stores reproduce the certified roots. A
   `mithril: shadow MISMATCH <Kind> <beacon> first differing part: <part>` means the store or
   the code is wrong. The entity auto-disables (section 6). Do not sign.
C. The rollout gates of section 6.

`TxRangeRootStoreFile` has no per-record CRC (class Javadoc of `rebuild`): a torn root inside a
full-length record is accepted on open. Check B is the only guard for that. The CDB cache has the
CRC sidecar, so it detects such damage on open.

## 6. Rollout gates and the series that measure them

Gates (plan section 2.4). Preprod first, then mainnet. Zero MSD and forge-path regressions
throughout.

| Gate | Pass condition | Series and log lines |
|---|---|---|
| CSD preprod | at least 2 epochs of byte-exact shadow | `bean_mithril_shadow_total{kind="CardanoStakeDistribution",verdict="MATCH"}` rises, `verdict="MISMATCH"` stays 0. Log `mithril: shadow MATCH CardanoStakeDistribution <epoch>`. |
| CTx preprod | at least 48 h (about 300 certificates), at least 99 % MATCH, `BEACON_VISIBLE_TO_POST` p95 at most 30 s | MATCH/(MATCH+MISMATCH) from `bean_mithril_shadow_total{kind="CardanoTransactions",...}`. Latency: `bean_mithril_timer_seconds{kind="CardanoTransactions",timer="BEACON_VISIBLE_TO_POST",quantile="0.95"}` (seconds; needs `cardano.bean.mithril.metrics.timers.enabled=true`; the timer exists in `sign` mode only, because `markVisible` runs on the sign path). |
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

Corrupt `state.log` at HEAD: the file is moved to `state.log.corrupt-<UTC>` and every kind starts
ENABLED. A disable that was in the file is lost. Read the quarantined file (it keeps the old
content) to see what had been disabled, and set the modes of those entities to `off` or `shadow`
before the node posts again. A fail-closed change (every non-MSD kind starts disabled after a
quarantine, kept off until `reenable=true`) is written and tested but NOT committed: it needs an
owner-approved edit of the existing `EntityPolicyQuarantineTest` (S2e report). Until then, treat
this paragraph as the rule.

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
- Backfill stopped: `hash-chain break`, `does not reconstruct byte-exact (OQ-1a check failed)`,
  digest mismatch, `disk pre-flight failed`, `HTTP <n>` from the CDN. Fix the cause. Never edit the
  stores. Run again for a resume.
