#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)

consumers=(
  bean-index/src/main/java/com/zw3rk/bean/index/InMemoryIndex.java
  bean-index/src/main/java/com/zw3rk/bean/index/IndexCodecs.java
  bean-index/src/main/java/com/zw3rk/bean/index/IndexMutation.java
  bean-index/src/main/java/com/zw3rk/bean/index/LayeredLsmIndex.java
  bean-index/src/main/java/com/zw3rk/bean/index/OffHeapIndex.java
  bean-index/src/main/java/com/zw3rk/bean/index/OutputRef.java
  bean-index/src/main/java/com/zw3rk/bean/index/Pattern.java
  bean-index/src/main/java/com/zw3rk/bean/index/QueryIndex.java
  bean-index/src/main/java/com/zw3rk/bean/index/RocksDbIndex.java
  bean-index/src/main/java/com/zw3rk/bean/index/RocksDbReadView.java
  bean-index/src/main/java/com/zw3rk/bean/index/http/EntityApi.java
  bean-index/src/main/java/com/zw3rk/bean/index/http/KupoPattern.java
  bean-index/src/main/java/com/zw3rk/bean/index/http/scan/ScanAddressApi.java
  bean-index/src/main/java/com/zw3rk/bean/index/storage/IndexSegment.java
  bean-index/src/main/java/com/zw3rk/bean/index/storage/LsmSortedStore.java
  bean-index/src/main/java/com/zw3rk/bean/index/storage/SortedRun.java
  bean-index/src/main/java/com/zw3rk/bean/index/rollback/SyntheticRollbackFixtureMain.java
)

for path in "${consumers[@]}"; do
  [[ -f "$ROOT/$path" ]] || {
    printf 'missing K6 consumer: %s\n' "$path" >&2
    exit 1
  }
done

private_import='^import com[.]zw3rk[.]bean[.](ledger[.]conway[.](Addresses|Credential|Transaction)|storage[.](BloomFilter|StorageException|RawUtxoStore|UtxoRun|ImmutableDb));'
if grep -En "$private_import" "${consumers[@]/#/$ROOT/}"; then
  printf 'K6 consumers still import a provider-private ledger/storage type\n' >&2
  exit 1
fi

address_adapter="$ROOT/kalxas-chain-adapter/src/main/java/com/zw3rk/bean/kalxas/adapter/LedgerAddressAdapter.java"
grep -Fq 'paymentCredentialOf(byte[] address)' "$address_adapter"
grep -Fq 'stakeCredentialOf(byte[] address)' "$address_adapter"
if grep -Eq 'com[.]zw3rk[.]bean[.]ledger[.]conway[.](Addresses|Credential)' "$address_adapter"; then
  printf 'LedgerAddressAdapter must operate on neutral bytes and Kalxas Credential\n' >&2
  exit 1
fi

output_ref="$ROOT/bean-index/src/main/java/com/zw3rk/bean/index/OutputRef.java"
grep -Fq 'record OutputRef(byte[] txId, long index)' "$output_ref"
grep -Fq 'projected(byte[] txId, long index)' "$output_ref"

for helper in BloomFilter.java StorageException.java; do
  [[ -f "$ROOT/bean-index/src/main/java/com/zw3rk/bean/index/storage/$helper" ]] || {
    printf 'missing Kalxas-owned index storage helper: %s\n' "$helper" >&2
    exit 1
  }
done

grep -Fq 'com.zw3rk.bean.storage.api.SettledBlockWriter' \
  "$ROOT/bean-index/src/main/java/com/zw3rk/bean/index/rollback/SyntheticRollbackFixtureMain.java"

for path in \
  bean-index/src/main/java/com/zw3rk/bean/index/QueryIndex.java \
  bean-index/src/main/java/com/zw3rk/bean/index/Pattern.java \
  bean-index/src/main/java/com/zw3rk/bean/index/IndexMutation.java; do
  grep -Fq 'com.zw3rk.bean.kalxas.model.Credential' "$ROOT/$path"
done

printf 'PASS: K6 Kalxas-owned index domain is source-closed over owner-local values and helpers\n'
