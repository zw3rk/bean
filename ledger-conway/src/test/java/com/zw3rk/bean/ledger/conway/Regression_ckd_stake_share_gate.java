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
import org.junit.jupiter.api.Test;

/**
 * CKD gate on {@link LedgerState#shareIncrementalStakeFrom}: like {@code credentialSeedEquals} for
 * the credential maps (C2), the per-output stake aggregate and index are shared only when this
 * state already holds the same contents. A mismatch overwrites nothing and returns {@code false},
 * so the caller falls back to its own UTxO scan.
 */
final class Regression_ckd_stake_share_gate {

  private static byte[] txid(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    return h;
  }

  private static byte[] baseAddress(int pay, int stake) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 29, (byte) pay);
    Arrays.fill(a, 29, 57, (byte) stake);
    return a;
  }

  private static LedgerState seeded(long extraCoin) {
    LedgerState ls = new LedgerState();
    for (int i = 0; i < 20; i++) {
      ls.seedUtxo(
          new Transaction.Input(txid(i), 0),
          baseAddress(0x10 + i, 0x40 + i % 5),
          1_000_000L + i + (i == 3 ? extraCoin : 0L));
    }
    return ls;
  }

  /** Regression (red on 131913682): differing seeds, nothing of the target is overwritten. */
  @Test
  void differingSeedOverwritesNothing() {
    LedgerState live = seeded(777L);
    LedgerState settled = seeded(0L);
    var byCredBefore = new java.util.HashMap<>(settled.incrementalStakeByCredential());
    var indexBefore = new java.util.HashMap<>(settled.incrementalStakeIndex());

    settled.shareIncrementalStakeFrom(live);

    assertEquals(byCredBefore, settled.incrementalStakeByCredential(), "aggregate untouched");
    assertEquals(indexBefore, settled.incrementalStakeIndex(), "index untouched");
    assertFalse(
        settled.incrementalStakeByCredential().equals(live.incrementalStakeByCredential()),
        "the fixture really differs");
  }

  /** (-) The mismatch is reported, so the tracker falls back. */
  @Test
  void differingSeedReturnsFalse() {
    assertFalse(seeded(0L).shareIncrementalStakeFrom(seeded(777L)));
  }

  /** (+) Identical seeds still share: true, and the entries are the live state's instances. */
  @Test
  void identicalSeedStillShares() {
    LedgerState live = seeded(0L);
    live.makeIncrementalStakeIndexConcurrent();
    LedgerState settled = seeded(0L);

    assertTrue(settled.shareIncrementalStakeFrom(live));
    settled.internIncrementalStakeAgainst(live);

    assertEquals(live.incrementalStakeByCredential(), settled.incrementalStakeByCredential());
    assertEquals(
        settled.incrementalStakeIndexedOutputs(), settled.incrementalStakeEntriesSharedWith(live));
  }

  /** (+) An unseeded (empty) target loses nothing and takes the share, as the tracker's tests do. */
  @Test
  void emptyTargetTakesTheShare() {
    LedgerState live = seeded(0L);
    live.makeIncrementalStakeIndexConcurrent();
    LedgerState settled = new LedgerState();

    assertTrue(settled.shareIncrementalStakeFrom(live));
    assertEquals(live.incrementalStakeIndex(), settled.incrementalStakeIndex());
  }
}
