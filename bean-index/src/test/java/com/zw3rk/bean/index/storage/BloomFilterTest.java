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
package com.zw3rk.bean.index.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/** Pins the owner-local filter's behavior and compatibility with existing sorted-run bytes. */
final class BloomFilterTest {

  @Test
  void retainsTheExistingStorageEncodingAndHasNoFalseNegatives() throws Exception {
    BloomFilter local = BloomFilter.create(100, BloomFilter.DEFAULT_BITS_PER_KEY);
    com.zw3rk.bean.storage.BloomFilter provider =
        com.zw3rk.bean.storage.BloomFilter.create(
            100, com.zw3rk.bean.storage.BloomFilter.DEFAULT_BITS_PER_KEY);
    for (long first = 1; first <= 10; first++) {
      long second = first * 17;
      local.add(first, second);
      provider.add(first, second);
    }

    byte[] localBytes = bytes(local);
    byte[] providerBytes = bytes(provider);
    assertArrayEquals(providerBytes, localBytes);

    BloomFilter reopened = BloomFilter.open(MemorySegment.ofArray(providerBytes));
    for (long first = 1; first <= 10; first++) {
      assertTrue(reopened.mightContain(first, first * 17));
    }
  }

  @Test
  void rejectsTruncatedOrInvalidMetadataWithTheOwnerLocalException() {
    assertThrows(
        StorageException.class, () -> BloomFilter.open(MemorySegment.ofArray(new byte[27])));
    byte[] zeroBits = new byte[28];
    java.nio.ByteBuffer.wrap(zeroBits).putInt(0x42424C4D).putInt(1).putLong(0).putInt(1).putLong(0);
    assertThrows(StorageException.class, () -> BloomFilter.open(MemorySegment.ofArray(zeroBits)));
  }

  private static byte[] bytes(BloomFilter filter) throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    filter.writeTo(new DataOutputStream(out));
    return out.toByteArray();
  }

  private static byte[] bytes(com.zw3rk.bean.storage.BloomFilter filter) throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    filter.writeTo(new DataOutputStream(out));
    return out.toByteArray();
  }
}
