---
type: Plan
title: "RocksDB follow-on backend policy"
---

# RocksDB Follow-On Backend Policy

Date: 2026-06-26

This note resolves the planning gates for the RocksDB backend listed in
[`configurable-backend-bean-index-todos.md`](configurable-backend-bean-index-todos.md).
It does not change the LSM rollout scope: the configurable backend plan keeps RocksDB as a future
backend-only addition behind the storage SPI.

## Decision

RocksDB may be added only as an explicitly experimental `bean-index` backend:

- `--backend=rocksdb --rocksdb-dir=<dir>` must also require `--experimental-rocksdb`.
- The dependency should be module-local to `bean-index`, not a shared convention or transitive
  dependency for lower modules.
- The first implementation should use the standard Maven artifact
  `org.rocksdb:rocksdbjni`, because this repository has no version catalog, dependency lockfile, or
  Gradle verification metadata to update.
- Do not add a Nix/system `librocksdb` dependency for the first implementation unless the JNI jar
  fails the supported Linux/Darwin runtime checks.
- Treat RocksDB as untrusted native storage plumbing. The SPI boundary must keep query and rollback
  semantics identical to `InMemoryIndex` and LSM.

## Dependency Policy

The repository normally builds its own storage and keeps runtime dependencies sparse. That policy is
recorded in [`CLAUDE.md`](../../CLAUDE.md), ADR-0022, and ADR-0025; both ADRs rejected RocksDB for
the current LSM storage path because it is a heavyweight native dependency. The configurable backend
SPI changes the shape of the risk: RocksDB can be isolated as an opt-in backend, not a dependency of
the production LSM path.

RocksDB licensing is compatible if the implementation selects the Apache-2.0 option. The upstream
repository states that RocksDB is dual-licensed under GPLv2 and Apache-2.0, and Maven Central lists
both licenses for `org.rocksdb:rocksdbjni`:

- <https://github.com/facebook/rocksdb>
- <https://central.sonatype.com/artifact/org.rocksdb/rocksdbjni>

No GPL-only artifact should be copied or vendored into this Apache-2.0 repository.

## Native Access

`bean-index` already carries `--enable-native-access=ALL-UNNAMED` for the application launcher and
test JVMs because its LSM/off-heap path uses storage mmap:

- [`bean-index/build.gradle.kts`](../../bean-index/build.gradle.kts)
- [`scripts/check-native-access.sh`](../../scripts/check-native-access.sh)

Adding RocksDB inside `bean-index` should not require expanding the native-access allow-list, because
the module is already listed. The implementation must still update comments and operator docs so the
native-access rationale mentions RocksDB JNI as well as storage mmap.

The custom Gradle `JavaExec` tasks in `bean-index/build.gradle.kts` should be audited when RocksDB
code lands. The packaged application launcher is covered by the `application` plugin defaults, but
the ad-hoc `indexServe`, `cntDexExport`, and `indexSoak` tasks should either inherit or explicitly
set the same native-access JVM argument before a RocksDB smoke test relies on them.

## Packaging

The first packaging target is the existing application distribution:

- `make dist-index`
- [`scripts/make-dist-index.sh`](../../scripts/make-dist-index.sh)

`installDist` already copies runtime jars into the bundle. If `rocksdbjni` carries the supported
native libraries inside the jar on Linux and Darwin, no extra `lib-native` copy step is needed. If
that check fails, the alternative is to add a Nix-provided RocksDB library and update
`scripts/make-dist-index.sh`, the launcher, and the dev-shell library path.

Before implementation, verify the chosen `rocksdbjni` version on every supported rollout platform:

- Linux x86_64
- Linux aarch64, if distribution builds target it
- Darwin arm64

## Artifact Check

Checked on 2026-06-26 against Maven Central `org.rocksdb:rocksdbjni:10.10.1`:

- `maven-metadata.xml` reports `10.10.1` as the current release.
- The jar contains native payloads for `librocksdbjni-linux64.so`,
  `librocksdbjni-linux-aarch64.so`, `librocksdbjni-linux64-musl.so`,
  `librocksdbjni-linux-aarch64-musl.so`, `librocksdbjni-osx-x86_64.jnilib`, and
  `librocksdbjni-osx-arm64.jnilib`.
- A Darwin arm64 smoke in the Nix dev shell successfully ran `RocksDB.loadLibrary()`.
- The same smoke emitted the expected JDK restricted-native-access warning without
  `--enable-native-access=ALL-UNNAMED`, confirming that the eventual RocksDB backend must run only
  through bean-index entrypoints that carry the native-access flag.

This verifies native library availability in the artifact for the supported Linux/Darwin rollout
families, but it does not replace a packaged-distribution smoke on the actual production hosts.

## Physical Schema

RocksDB must preserve the same read surface as `QueryIndex`. Use fixed binary keys with unsigned
big-endian numeric components so range scans stay stable across restarts.

Common keys:

- `refKey = txId(32) || outputIndex(u64be)`
- `pointKey = slot(u64be) || hashLen(u32be) || hash`
- `assetKey = policyId(28) || assetNameLen(u32be) || assetName`
- credential keys use the existing ledger `Credential` shape encoded with an explicit type tag.

Column families:

- `meta`: schema version, backend name, current tip, retained rollback floor, configured rollback
  depth, and codec versions.
- `matches`: `refKey -> Match` create record without spend data.
- `spentAt`: `refKey -> Match.Spend`.
- `byAddress`: `address || refKey -> empty`.
- `byPaymentCred`: `credentialKey || refKey -> empty`.
- `byStakeCred`: `credentialKey || refKey -> empty`.
- `byAsset`: `assetKey || refKey -> empty`.
- `byPolicy`: `policyId || refKey -> empty`.
- `byCreatingTx`: `txId || refKey -> empty`.
- `bySpendingTx`: `spendingTxId || refKey -> empty`.
- `txById`: `txId -> TxRecord`.
- `datumByHash`: `datumHash -> datumBytes`.
- `scriptByHash`: `scriptHash -> ScriptEntry`.
- `metadataBySlot`: `slot(u64be) || txId -> MetadataEntry`.
- `assetSupply`: `assetKey -> signed BigInteger`.
- `assetFirstMint`: `assetKey -> slot(u64be)`.
- `rollbackJournal`: `pointKey -> BlockUndo`, where the value stores inverse ops in application
  order so rollback can replay them in reverse.

Query mapping:

- `getMatch` reads `matches`, then patches `spentAt` when present.
- Address/payment/stake/asset/policy/created/spent queries range-scan the relevant secondary family,
  decode the trailing `refKey`, then resolve through `getMatch`.
- `spentBy` scans `bySpendingTx`.
- `metadata(slot)` scans the slot prefix in `metadataBySlot`.
- `mintedAssets()` scans keys in `assetSupply`.

## Mutation Mapping

Each applied block builds one RocksDB `WriteBatch`. The batch includes the rollback journal entry and
all state mutations, then updates `meta.currentTip` atomically.

- `PutTx`: journal the previous `txById[txId]` value or absence; put the new `TxRecord`.
- `PutMetadata`: journal absence for `metadataBySlot[slot || txId]`; put the metadata entry.
- `PutDatum`: if absent, journal absence and put `datumByHash[hash]`; if present, no-op.
- `PutScript`: if absent, journal absence and put `scriptByHash[hash]`; if present, no-op.
- `CreateOutput`: journal absence and put `matches[refKey]`; add rows to `byCreatingTx`,
  `byAddress`, optional payment/stake credential families, and all asset/policy families.
- `SpendOutput`: if `matches[refKey]` exists and `spentAt[refKey]` is absent, journal absence and
  put `spentAt[refKey]`; add `bySpendingTx[spendingTxId || refKey]`. If the created output is not in
  this index or is already spent, no-op, matching `InMemoryIndex`.
- `ApplyMint`: read and journal previous `assetSupply[assetKey]`; write the new supply or delete the
  key if it returns to zero. If the quantity is positive and first mint is absent, journal absence and
  put `assetFirstMint[assetKey]`.

Rollback loads journal entries after the target point and applies inverse ops in reverse point order.
Rollback below the retained journal floor fails closed. Crash recovery opens `meta.currentTip`,
verifies the journal contains the current tip unless the database is at origin, and refuses to serve
if metadata and journal state disagree.

## Production-Readiness Gate

Remove `--experimental-rocksdb` only after all of these are true:

- Query parity against `InMemoryIndex` covers address, payment, stake, asset, policy, tx-created,
  tx-spent, metadata, datum, script, supply, first-mint, and minted-assets surfaces.
- Rollback parity against `InMemoryIndex` covers rollback inside the retained window and fail-closed
  behavior below it.
- Restart tests prove RocksDB preserves tip, manifests, rollback journal, and all query state.
- Corrupt or missing manifest tests fail closed before any server binds.
- Distribution smoke tests prove the bundled application can load RocksDB on supported Linux and
  Darwin hosts.
- LSM and snapshot CLI regression tests stay green.
- A preview soak runs side by side with LSM, with restart and rollback-window checks recorded in
  `lode/reports/`.
