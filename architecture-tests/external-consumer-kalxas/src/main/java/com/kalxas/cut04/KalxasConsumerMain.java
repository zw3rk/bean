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

import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationType;
import com.zw3rk.bean.storage.BloomFilter;
import java.time.Instant;

/** Minimal indexer/sentry-shaped consumer of the provisional zw3rk artifact family. */
public final class KalxasConsumerMain {

  private KalxasConsumerMain() {}

  public static void main(String[] args) {
    BloomFilter filter = BloomFilter.create(8, BloomFilter.DEFAULT_BITS_PER_KEY);
    filter.add(11L, 29L);
    if (!filter.mightContain(11L, 29L)) {
      throw new IllegalStateException("published storage artifact produced a false negative");
    }
    Ratio threshold = Ratio.of(2, 4);
    ProtocolViolation violation =
        new ProtocolViolation(
            "sentry-fixture", ProtocolViolationType.MALFORMED_CBOR, "deterministic", Instant.EPOCH);
    if (!threshold.equals(Ratio.of(1, 2)) || !violation.logLine().contains("type=MALFORMED_CBOR")) {
      throw new IllegalStateException("published ledger/protocol artifacts disagree");
    }
    if (!"Minswap V2".equals(Dex.MINSWAP_V2.displayName())) {
      throw new IllegalStateException("owner-local pending DEX domain disagrees");
    }
    System.out.println("KALXAS_CONSUMER_OK");
  }
}
