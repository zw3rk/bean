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
package com.zw3rk.bean.index;

import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/** Small deterministic builders shared across bean-index tests. */
final class Fixtures {

  private Fixtures() {}

  static byte[] bytes(int len, int fill) {
    byte[] b = new byte[len];
    Arrays.fill(b, (byte) fill);
    return b;
  }

  /** A 32-byte transaction id / block hash filled with {@code fill}. */
  static byte[] txId(int fill) {
    return bytes(32, fill);
  }

  /** A 32-byte hash. */
  static byte[] hash32(int fill) {
    return bytes(32, fill);
  }

  /** A 28-byte credential / policy / script hash. */
  static byte[] hash28(int fill) {
    return bytes(28, fill);
  }

  static IndexPoint point(long slot, int hashFill) {
    return new IndexPoint(slot, hash32(hashFill));
  }

  /** An asset under a one-byte-repeated policy id with a UTF-8 asset name. */
  static AssetId asset(int policyFill, String name) {
    return new AssetId(hash28(policyFill), name.getBytes(StandardCharsets.UTF_8));
  }

  /** A single-asset bundle of {@code qty}. */
  static MultiAsset oneAsset(AssetId id, long qty) {
    Map<AssetId, BigInteger> m = new LinkedHashMap<>();
    m.put(id, BigInteger.valueOf(qty));
    return new MultiAsset(m);
  }

  /** A fake but well-formed Shelley base-address byte string (header + payment + stake). */
  static byte[] baseAddress(int paymentFill, int stakeFill) {
    byte[] a = new byte[1 + 28 + 28];
    a[0] = 0x00; // type 0: payment key-hash + stake key-hash, testnet
    System.arraycopy(hash28(paymentFill), 0, a, 1, 28);
    System.arraycopy(hash28(stakeFill), 0, a, 29, 28);
    return a;
  }
}
