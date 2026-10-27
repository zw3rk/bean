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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Transaction.Input;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * T136: an indefinite-length assets array inside a UTxO entry is refused up front, mirroring the
 * entries-array bound — a {@code 0x9f} asset count fails the load instead of decoding to an entry
 * with silently empty assets.
 */
final class Regression_t136_snapshot_indefinite_assets_refused {

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void anIndefiniteAssetsArrayIsRefused() {
    AssetId asset = new AssetId(fill(28, 0x22), new byte[] {0x42});
    Map<Input, UtxoEntry> one = new HashMap<>();
    one.put(
        new Input(fill(32, 0x0A), 0),
        new UtxoEntry(
            2000,
            Credential.scriptHash(fill(28, 0x33)),
            new MultiAsset(Map.of(asset, BigInteger.valueOf(5)))));
    Map<Input, UtxoEntry> none = new HashMap<>();
    none.put(
        new Input(fill(32, 0x0A), 0),
        new UtxoEntry(2000, Credential.scriptHash(fill(28, 0x33)), MultiAsset.EMPTY));
    LedgerPoint tip = new LedgerPoint(100, fill(32, 0xAB));

    byte[] withAssets = LedgerSnapshot.encode(tip, one);
    byte[] withoutAssets = LedgerSnapshot.encode(tip, none);
    // The first differing byte is the assets-array header (0x81 vs 0x80); the triple that
    // follows is [policy, name, quantity] = 1 + (2 + 28) + (1 + 1) + 1 bytes here.
    int at = -1;
    for (int i = 0; i < Math.min(withAssets.length, withoutAssets.length); i++) {
      if (withAssets[i] != withoutAssets[i]) {
        at = i;
        break;
      }
    }
    assertTrue(at >= 0, "the two encodings must differ at the assets header");
    assertEquals((byte) 0x81, withAssets[at]);
    assertEquals((byte) 0x80, withoutAssets[at]);
    int tripleLen = 1 + 30 + 2 + 1;

    byte[] evil = new byte[withAssets.length + 1];
    System.arraycopy(withAssets, 0, evil, 0, at);
    evil[at] = (byte) 0x9F;
    System.arraycopy(withAssets, at + 1, evil, at + 1, tripleLen);
    evil[at + 1 + tripleLen] = (byte) 0xFF;
    System.arraycopy(
        withAssets,
        at + 1 + tripleLen,
        evil,
        at + 2 + tripleLen,
        withAssets.length - at - 1 - tripleLen);

    IllegalStateException refused =
        assertThrows(IllegalStateException.class, () -> LedgerSnapshot.decode(evil));
    assertTrue(
        refused.getMessage().contains("definite-length"),
        "the refusal names the bound, was: " + refused.getMessage());
  }
}
