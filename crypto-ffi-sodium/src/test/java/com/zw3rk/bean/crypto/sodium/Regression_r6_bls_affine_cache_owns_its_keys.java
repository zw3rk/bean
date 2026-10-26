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
package com.zw3rk.bean.crypto.sodium;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * T85 (S1-R6-C2) — the affine caches key on the compressed bytes, so every cached key must own its
 * backing array: several write sites hand back the same array they return to the caller, and an
 * in-place caller mutation would otherwise corrupt the cached key (a later decode of that point
 * then misses, and in a 2^-32 hash collision would resolve to the wrong affine).
 */
final class Regression_r6_bls_affine_cache_owns_its_keys {

  @Test
  void mutatingAReturnedG1PointDoesNotCorruptTheCacheEntry() throws Exception {
    byte[] gen = Bls12381.g1Generator();
    byte[] canonical = Bls12381.g1Uncompress(gen);
    byte[] returned = Bls12381.g1Uncompress(gen.clone());
    returned[0] ^= 0x01; // caller-side in-place mutation of the handed-out array

    assertNotNull(
        affineCache("G1_AFFINE_CACHE").get(ByteBuffer.wrap(gen)),
        "the cache entry for the point survives mutation of the returned array");
    assertArrayEquals(
        canonical, Bls12381.g1Uncompress(gen), "the point still decodes to its canonical bytes");
  }

  @Test
  void mutatingAReturnedG2PointDoesNotCorruptTheCacheEntry() throws Exception {
    byte[] gen = Bls12381.g2Generator();
    byte[] returned = Bls12381.g2Uncompress(gen);
    returned[returned.length - 1] ^= 0x01;

    assertNotNull(
        affineCache("G2_AFFINE_CACHE").get(ByteBuffer.wrap(gen)),
        "the cache entry for the point survives mutation of the returned array");
  }

  @Test
  void mutatingAG1AddResultDoesNotCorruptTheCacheEntry() throws Exception {
    byte[] gen = Bls12381.g1Generator();
    byte[] sum = Bls12381.g1Add(gen, gen);
    byte[] key = sum.clone();
    sum[0] ^= 0x01;

    assertNotNull(
        affineCache("G1_AFFINE_CACHE").get(ByteBuffer.wrap(key)),
        "the cache entry for a group-op output survives mutation of the returned array");
  }

  @SuppressWarnings("unchecked")
  private static Map<ByteBuffer, byte[]> affineCache(String field) throws Exception {
    Field f = Bls12381.class.getDeclaredField(field);
    f.setAccessible(true);
    return ((ThreadLocal<Map<ByteBuffer, byte[]>>) f.get(null)).get();
  }
}
