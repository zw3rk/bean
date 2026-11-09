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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * ZD125: {@code LedgerSnapshot.encode} writes each outpoint, and each asset of an entry, once, so a
 * repeat on the wire is corruption. {@code decode} {@code put} each into a map, the later silently
 * replacing the earlier, and resumed into a UTxO that is not the one that was saved. The load now
 * fails, as it does for the other shapes the decoder refuses.
 */
final class Regression_zd125_ledger_snapshot_refuses_duplicate_entries {

  private static final LedgerPoint TIP = new LedgerPoint(7L, filled(32, 0x77));

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** Replace the one occurrence of the run {@code from} in {@code bytes} with {@code to}. */
  private static byte[] patch(byte[] bytes, byte[] from, byte[] to) {
    byte[] out = bytes.clone();
    int found = -1;
    for (int i = 0; i + from.length <= out.length; i++) {
      if (Arrays.equals(out, i, i + from.length, from, 0, from.length)) {
        if (found >= 0) {
          throw new AssertionError("the run to patch is not unique");
        }
        found = i;
      }
    }
    if (found < 0) {
      throw new AssertionError("the run to patch is absent");
    }
    System.arraycopy(to, 0, out, found, to.length);
    return out;
  }

  private static byte[] twoOutpoints() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(new Transaction.Input(filled(32, 0x11), 0), UtxoEntry.ofCoin(1_000_000L));
    utxo.put(new Transaction.Input(filled(32, 0x22), 0), UtxoEntry.ofCoin(2_000_000L));
    return LedgerSnapshot.encode(TIP, utxo);
  }

  private static byte[] twoAssets() {
    Map<AssetId, BigInteger> assets = new HashMap<>();
    assets.put(new AssetId(filled(28, 0x33), filled(8, 0x44)), BigInteger.ONE);
    assets.put(new AssetId(filled(28, 0x33), filled(8, 0x55)), BigInteger.TWO);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(filled(32, 0x11), 0),
        new UtxoEntry(1_000_000L, null, new MultiAsset(assets)));
    return LedgerSnapshot.encode(TIP, utxo);
  }

  /** (−) Two entries for one outpoint fail the load. */
  @Test
  void aRepeatedOutpointFailsTheLoad() {
    byte[] corrupt = patch(twoOutpoints(), filled(32, 0x22), filled(32, 0x11));
    assertThrows(IllegalStateException.class, () -> LedgerSnapshot.decode(corrupt));
  }

  /** (−) Two quantities for one asset id fail the load. */
  @Test
  void aRepeatedAssetIdFailsTheLoad() {
    byte[] corrupt = patch(twoAssets(), filled(8, 0x55), filled(8, 0x44));
    assertThrows(IllegalStateException.class, () -> LedgerSnapshot.decode(corrupt));
  }

  /** (+) The snapshots as written load, entry for entry. */
  @Test
  void aSnapshotAsWrittenLoads() {
    assertEquals(2, LedgerSnapshot.decode(twoOutpoints()).utxo().size());
    assertEquals(
        2,
        LedgerSnapshot.decode(twoAssets())
            .utxo()
            .get(new Transaction.Input(filled(32, 0x11), 0))
            .assets()
            .quantities()
            .size());
  }
}
