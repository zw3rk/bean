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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The live NonMyopic fold ({@link NonMyopicFold}): seeded once from the snapshot's decoded {@code
 * esNonMyopic}, advanced at every reward boundary with the update's fresh likelihoods and pot.
 * Positive: seed then advance folds 0.9-decay histories and stores the new pot. Negative: advancing
 * an unseeded fold throws (fail-closed, never a fabricated chain). Regression: pool ids are
 * canonicalised by content — advancing with fresh arrays that are equal but not identical to the
 * seeded ones must still hit the decay chain (a {@code byte[]} identity-keyed map would silently
 * restart every history each epoch); a dropped pool leaves the fold and restarts from zero on
 * return (upstream's {@code VMap.mapWithKey} semantics).
 */
final class NonMyopicFoldTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] pool(int b) {
    byte[] id = new byte[28];
    java.util.Arrays.fill(id, (byte) b);
    return id;
  }

  private static NonMyopicLikelihoods.Decoded decoded(long pot, Map<byte[], List<Float>> m) {
    return new NonMyopicLikelihoods.Decoded(m, pot);
  }

  /** Independent reimplementation of the fold step (upstream {@code performance}): min-shifted. */
  private static List<Float> expected(List<Float> old, List<Float> fresh) {
    List<Float> sum = new ArrayList<>(old.size());
    for (int i = 0; i < old.size(); i++) {
      sum.add(0.9f * old.get(i) + fresh.get(i));
    }
    float min = Float.MAX_VALUE;
    for (float v : sum) {
      min = Math.min(min, v);
    }
    List<Float> out = new ArrayList<>(sum.size());
    for (float v : sum) {
      out.add(v - min);
    }
    return out;
  }

  @Test
  void seedThenAdvanceFoldsDecayAndStoresThePot() {
    byte[] a = pool(0xAA);
    List<Float> oldA = NonMyopicLikelihoods.makeLikelihood(3, 0.001, 0.05, 0.0, 432000L);
    List<Float> freshA = NonMyopicLikelihoods.makeLikelihood(1, 0.0012, 0.05, 0.0, 432000L);
    NonMyopicFold fold = new NonMyopicFold();
    assertFalse(fold.seeded(), "unseeded until the snapshot seeds it");

    fold.seed(decoded(1_000_000L, Map.of(a, oldA)));
    assertTrue(fold.seeded());
    assertEquals(1_000_000L, fold.rewardPot());

    // Fresh arrays are equal-but-not-identical instances (hex-decoded, as the boundary builds
    // them): the decay chain must still hit.
    Map<String, List<Float>> fresh = Map.of(HEX.formatHex(a), new ArrayList<>(freshA));
    fold.advance(fresh, 2_000_000L);
    assertEquals(2_000_000L, fold.rewardPot(), "the pot is the update's availableRewards");
    List<Float> got = null;
    for (Map.Entry<byte[], List<Float>> e : fold.histories().entrySet()) {
      if (java.util.Arrays.equals(e.getKey(), a)) {
        got = e.getValue();
      }
    }
    assertTrue(got != null, "pool A survives its own advance");
    assertEquals(expected(oldA, freshA), got, "0.9 * old + fresh, min-shifted");
  }

  @Test
  void droppedPoolsLeaveAndRestartFromZeroOnReturn() {
    byte[] a = pool(0xAA);
    byte[] b = pool(0xBB);
    List<Float> oldA = NonMyopicLikelihoods.makeLikelihood(2, 0.001, 0.05, 0.0, 432000L);
    List<Float> oldB = NonMyopicLikelihoods.makeLikelihood(0, 0.002, 0.05, 0.0, 432000L);
    NonMyopicFold fold = new NonMyopicFold();
    fold.seed(decoded(0L, Map.of(a, oldA, b, oldB)));

    List<Float> freshA = NonMyopicLikelihoods.makeLikelihood(1, 0.0011, 0.05, 0.0, 432000L);
    fold.advance(Map.of(HEX.formatHex(a), freshA), 5L);
    assertEquals(1, fold.histories().size(), "the dropped pool leaves the fold");
    assertEquals(expected(oldA, freshA), byId(fold, a));

    List<Float> returnedB = NonMyopicLikelihoods.makeLikelihood(4, 0.0021, 0.05, 0.0, 432000L);
    Map<String, List<Float>> both = new LinkedHashMap<>();
    both.put(HEX.formatHex(a), NonMyopicLikelihoods.makeLikelihood(0, 0.0011, 0.05, 0.0, 432000L));
    both.put(HEX.formatHex(b), returnedB);
    fold.advance(both, 6L);
    assertEquals(
        expected(NonMyopicLikelihoods.zeroHistory(), returnedB),
        byId(fold, b),
        "a returning pool restarts from the zero history");
  }

  @Test
  void advancingUnseededThrowsAndSeedReplaces() {
    NonMyopicFold fold = new NonMyopicFold();
    assertThrows(
        IllegalStateException.class,
        () -> fold.advance(Map.of(), 0L),
        "no fabricated decay chain");
    byte[] a = pool(0xAA);
    fold.seed(decoded(1L, Map.of(a, NonMyopicLikelihoods.zeroHistory())));
    fold.seed(decoded(2L, Map.of()));
    assertEquals(2L, fold.rewardPot(), "a resume re-seeds from its own point");
    assertTrue(fold.histories().isEmpty(), "the old seed is replaced, not merged");
  }

  @Test
  void historiesAreCopies() {
    byte[] a = pool(0xAA);
    NonMyopicFold fold = new NonMyopicFold();
    fold.seed(decoded(9L, Map.of(a, NonMyopicLikelihoods.zeroHistory())));
    fold.histories().values().iterator().next().set(0, 12345.0f);
    assertEquals(
        0.0f, byId(fold, a).get(0), "mutating the served map must not alias the fold");
  }

  private static List<Float> byId(NonMyopicFold fold, byte[] id) {
    for (Map.Entry<byte[], List<Float>> e : fold.histories().entrySet()) {
      if (java.util.Arrays.equals(e.getKey(), id)) {
        return e.getValue();
      }
    }
    throw new AssertionError("missing pool " + HEX.formatHex(id));
  }
}
