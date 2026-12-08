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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link WitnessVerificationCache}: the bounded Ed25519-verdict memo the vote-time EB pre-verify
 * consults.
 *
 * <ul>
 *   <li>a verified triple hits; anything else (a tampered signature, another tx id, another key)
 *       misses, so a tampered witness on an already-seen tx id still fails verification;
 *   <li>the cache is bounded: over-capacity inserts evict the eldest, and eviction only loses a
 *       remembered verdict (a re-verify), never a verdict;
 *   <li>inserts copy the byte arrays, so later caller mutation cannot corrupt a remembered entry.
 * </ul>
 */
final class WitnessVerificationCacheTest {

  private WitnessVerificationCache installed;

  @BeforeEach
  void installFresh() {
    installed = WitnessVerificationCache.installed();
    WitnessVerificationCache.install(new WitnessVerificationCache(8));
  }

  @AfterEach
  void restore() {
    WitnessVerificationCache.install(installed);
  }

  @Test
  void verifiedTripleHits() {
    WitnessVerificationCache cache = WitnessVerificationCache.installed();
    byte[] vkey = filled(32, 0x01);
    byte[] txId = filled(32, 0x02);
    byte[] sig = filled(64, 0x03);
    assertFalse(cache.isVerified(vkey, txId, sig));
    cache.noteVerified(vkey, txId, sig);
    assertTrue(cache.isVerified(vkey, txId, sig));
    assertEquals(2, cache.lookupCount());
    assertEquals(1, cache.hitCount());
  }

  @Test
  void tamperedSignatureMissesOnTheSameTxId() {
    WitnessVerificationCache cache = WitnessVerificationCache.installed();
    byte[] vkey = filled(32, 0x01);
    byte[] txId = filled(32, 0x02);
    cache.noteVerified(vkey, txId, filled(64, 0x03));
    // The CRITICAL safety property: same key, same tx id, one flipped signature bit — a
    // different triple, so it misses and the caller verifies (and rejects) it for real.
    byte[] tampered = filled(64, 0x03);
    tampered[0] ^= 0x01;
    assertFalse(cache.isVerified(vkey, txId, tampered));
    // And the neighbours miss too: another tx id, another key.
    assertFalse(cache.isVerified(vkey, filled(32, 0xFF), filled(64, 0x03)));
    assertFalse(cache.isVerified(filled(32, 0xFF), txId, filled(64, 0x03)));
  }

  @Test
  void overCapacityEvictsEldestOnly() {
    WitnessVerificationCache cache = WitnessVerificationCache.installed();
    for (int i = 0; i < 8; i++) {
      cache.noteVerified(filled(32, i), filled(32, 0x42), filled(64, 0x24));
    }
    assertEquals(8, cache.size());
    cache.noteVerified(filled(32, 100), filled(32, 0x42), filled(64, 0x24));
    cache.noteVerified(filled(32, 101), filled(32, 0x42), filled(64, 0x24));
    assertEquals(8, cache.size());
    assertFalse(cache.isVerified(filled(32, 0), filled(32, 0x42), filled(64, 0x24)));
    assertFalse(cache.isVerified(filled(32, 1), filled(32, 0x42), filled(64, 0x24)));
    assertTrue(cache.isVerified(filled(32, 100), filled(32, 0x42), filled(64, 0x24)));
    assertTrue(cache.isVerified(filled(32, 101), filled(32, 0x42), filled(64, 0x24)));
  }

  @Test
  void insertCopiesSoCallerMutationCannotCorrupt() {
    WitnessVerificationCache cache = WitnessVerificationCache.installed();
    byte[] vkey = filled(32, 0x01);
    byte[] txId = filled(32, 0x02);
    byte[] sig = filled(64, 0x03);
    cache.noteVerified(vkey, txId, sig);
    Arrays.fill(vkey, (byte) 0xFF);
    Arrays.fill(txId, (byte) 0xFF);
    Arrays.fill(sig, (byte) 0xFF);
    // The remembered entry was copied at insert: pristine bytes still hit.
    assertTrue(cache.isVerified(filled(32, 0x01), filled(32, 0x02), filled(64, 0x03)));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
