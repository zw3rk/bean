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
package com.kalxas.cut04;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.storage.BloomFilter;
import org.junit.jupiter.api.Test;

final class KalxasConsumerTest {

  @Test
  void publishedStorageApiHasNoBloomFalseNegative() {
    BloomFilter filter = BloomFilter.create(4, BloomFilter.DEFAULT_BITS_PER_KEY);
    filter.add(7L, 13L);
    assertTrue(filter.mightContain(7L, 13L));
  }

  @Test
  void ownerLocalPendingDexDomainIsInTheCleanClosure() {
    assertEquals("Minswap V2", Dex.MINSWAP_V2.displayName());
  }
}
