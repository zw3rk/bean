/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.index.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.backend.AccountingCheckpointStore;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (plan {@code from-genesis-accounting-and-checkpoint.md} §W2c): a settled
 * ledger-accounting checkpoint written to disk and read back must restore a σ that is <b>byte
 * identical</b> to the original — a persistent-backend restart must reproduce the exact stake
 * distribution used for leader validation / pool stats, not an approximation. The guard is the full
 * STORE path ({@link AccountingCheckpointStore#write} → {@link AccountingCheckpointStore#read} →
 * {@link LedgerState#restore}), so it catches a store-layer wrapper/tip/integrity regression the
 * W2a codec round-trip alone would miss.
 */
final class Regression_accounting_checkpoint_sigma_roundtrip {

  private static final HexFormat HEX = HexFormat.of();

  @TempDir Path dir;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Map<String, Long> byPool(PoolDistribution pd) {
    Map<String, Long> out = new HashMap<>();
    for (PoolDistribution.PoolStake p : pd.pools()) {
      out.put(HEX.formatHex(p.poolId()), p.totalStake());
    }
    return out;
  }

  private static LedgerState richSigmaState() {
    Credential c1 = Credential.keyHash(filled(28, 0x11));
    Credential c2 = Credential.scriptHash(filled(28, 0x22));
    byte[] poolA = filled(28, 0xAA);
    byte[] poolB = filled(28, 0xBB);
    LedgerState s = new LedgerState();
    StakeSnapshot go =
        new StakeSnapshot(
            new HashMap<>(Map.of(c1, 111L, c2, 222L)), new HashMap<>(Map.of(c1, poolA, c2, poolB)));
    StakeSnapshot set =
        new StakeSnapshot(
            new HashMap<>(Map.of(c1, 150L, c2, 250L)), new HashMap<>(Map.of(c1, poolA, c2, poolB)));
    StakeSnapshot mark =
        new StakeSnapshot(new HashMap<>(Map.of(c1, 160L)), new HashMap<>(Map.of(c1, poolA)));
    s.seedSnapshots(mark, set, go, 1337);
    s.seedPoolVrfKeys(
        new HashMap<>(
            Map.of(
                HEX.formatHex(poolA), filled(32, 0xA0), HEX.formatHex(poolB), filled(32, 0xB0))));
    s.seedRewards(new HashMap<>(Map.of(c1, 7L)));
    s.seedPots(new Pots(1_000L, 45_000_000_000_000_000L, 5L));
    s.seedRewardParams(
        new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500L, Ratio.of(1, 4)));
    return s;
  }

  @Test
  void checkpointRestoresByteIdenticalSigma() throws Exception {
    LedgerState orig = richSigmaState();
    IndexPoint tip = new IndexPoint(4_411_744L, filled(32, 0x5c));

    AccountingCheckpointStore.write(dir, tip, orig.snapshot());
    Optional<AccountingCheckpointStore.Loaded> loaded = AccountingCheckpointStore.read(dir);
    assertTrue(loaded.isPresent(), "the checkpoint reads back");

    LedgerState restored = new LedgerState();
    restored.restore(loaded.get().snapshot());

    // Byte-identical checkpoint encoding across the store round-trip.
    assertArrayEquals(
        LedgerStateCheckpointCodec.encode(orig.snapshot()),
        LedgerStateCheckpointCodec.encode(restored.snapshot()),
        "the restored state re-encodes byte-identically");

    // …and the σ the accounting surface serves is identical for both operating epochs.
    assertEquals(
        byPool(orig.poolDistributionForEpoch(1337).orElseThrow()),
        byPool(restored.poolDistributionForEpoch(1337).orElseThrow()),
        "set-snapshot σ (epoch 1337) is byte-identical");
    assertEquals(
        byPool(orig.poolDistributionForEpoch(1338).orElseThrow()),
        byPool(restored.poolDistributionForEpoch(1338).orElseThrow()),
        "mark-snapshot σ (epoch 1338) is byte-identical");
  }
}
