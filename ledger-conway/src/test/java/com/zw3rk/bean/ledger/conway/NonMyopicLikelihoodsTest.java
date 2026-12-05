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

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The NonMyopic likelihood port against independent oracles: the expected float32 words below were
 * produced by CPython's libm ({@code math.log} + {@code struct.pack('>f')}), not by this code, so
 * they pin Java's transcendental path to the C library's on these inputs. Structural tests pin the
 * decay/normalize algebra.
 */
final class NonMyopicLikelihoodsTest {

  private static final HexFormat HEX = HexFormat.of();

  /**
   * (+) one pool's likelihood for blocks=3, f=0.05, sigma=0.001, d=0, 100 slots: first four and
   * last two float32 words match the C-libm oracle.
   */
  @Test
  void likelihoodMatchesIndependentOracle() {
    List<Float> weights = NonMyopicLikelihoods.makeLikelihood(3L, 0.001, 0.05, 0.0, 100L);
    assertEquals(100, weights.size());
    List<String> head = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      head.add(HEX.formatHex(intToBytes(Float.floatToIntBits(weights.get(i)))));
    }
    assertEquals(List.of("c17e51d3", "c1499648", "c1311176", "c120eb18"), head);
    List<String> tail = new ArrayList<>();
    for (int i = 98; i < 100; i++) {
      tail.add(HEX.formatHex(intToBytes(Float.floatToIntBits(weights.get(i)))));
    }
    assertEquals(List.of("bd4dca46", "bca3be4a"), tail);
  }

  /** (+) a pool with no stake never leads: the chance is exactly zero. */
  @Test
  void zeroStakeNeverLeads() {
    assertEquals(0.0, NonMyopicLikelihoods.leaderProbability(0.05, 0.0, 0.0));
    assertEquals(0.0, NonMyopicLikelihoods.leaderProbability(0.05, 0.001, 1.0));
  }

  /**
   * (+) a constant fresh history normalizes to all zeros (min-shift), so a new pool starts flat
   * regardless of the constant level.
   */
  @Test
  void constantFreshNormalizesToZeros() {
    List<Float> constant = new ArrayList<>();
    for (int i = 0; i < 100; i++) {
      constant.add(-3.5f);
    }
    byte[] pool = new byte[28];
    Map<byte[], List<Float>> updated =
        NonMyopicLikelihoods.updateHistories(Map.of(), Map.of(pool, constant));
    assertEquals(NonMyopicLikelihoods.zeroHistory(), updated.get(pool));
  }

  /** (+) the update keeps 100 weights per pool and only touches pools with fresh values. */
  @Test
  void updateKeepsShapeAndScope() {
    byte[] pool = new byte[28];
    byte[] stale = new byte[] {0x01};
    List<Float> fresh = NonMyopicLikelihoods.likelihood(1L, 0.001, 100L);
    Map<byte[], List<Float>> history = Map.of(stale, NonMyopicLikelihoods.zeroHistory());
    Map<byte[], List<Float>> updated =
        NonMyopicLikelihoods.updateHistories(history, Map.of(pool, fresh));
    assertEquals(100, updated.get(pool).size());
    assertEquals(List.of(pool), new ArrayList<>(updated.keySet()).stream().map(b -> b).toList());
  }

  /**
   * (+) the seed decoder inverts the encoder shape: one pool with two float32 words plus the
   * pot. A float16 word refuses (only {@code 0xFA} is the likelihood width).
   */
  @Test
  void seedDecoderInvertsEncoderShape() {
    byte[] item =
        HEX.parseHex(
            "82" + "a1" + "581c" + "aa".repeat(28) + "82" + "fa3f000000" + "fabfa00000" + "1a000f4240");
    NonMyopicLikelihoods.Decoded decoded = NonMyopicLikelihoods.decodeItem(item);
    assertEquals(1_000_000L, decoded.rewardPot());
    assertEquals(List.of(0.5f, -1.25f), decoded.likelihoods().values().iterator().next());

    byte[] wrongWidth = HEX.parseHex("82a1" + "581c" + "aa".repeat(28) + "81f93c00" + "00");
    assertThrows(
        IllegalArgumentException.class, () -> NonMyopicLikelihoods.decodeItem(wrongWidth));
  }

  /**
   * (+) the seed decoder reads the snapshot's indefinite shape: the live mainnet seed is
   * {@code [indefinite-map{pool28: indefinite-array[float32]}, pot]} (2885 pools × 100
   * weights on the Nov-21 snapshot). The old definite-only loop skipped the map and failed
   * the pot read against the first pool key.
   */
  @Test
  void seedDecoderReadsIndefiniteSnapshotShape() {
    byte[] item =
        HEX.parseHex(
            "82"
                + "bf"
                + "581c"
                + "aa".repeat(28)
                + "9f"
                + "fa3f000000"
                + "fabfa00000"
                + "ff"
                + "581c"
                + "bb".repeat(28)
                + "9f"
                + "ff"
                + "ff"
                + "1a000f4240");
    NonMyopicLikelihoods.Decoded decoded = NonMyopicLikelihoods.decodeItem(item);
    assertEquals(1_000_000L, decoded.rewardPot());
    List<String> pools =
        decoded.likelihoods().keySet().stream().map(HEX::formatHex).toList();
    assertEquals(List.of("aa".repeat(28), "bb".repeat(28)), pools);
    assertEquals(
        List.of(0.5f, -1.25f),
        decoded.likelihoods().values().iterator().next());
    assertEquals(
        List.of(),
        new ArrayList<>(decoded.likelihoods().values()).get(1));
  }

  /** (-) a truncated indefinite map refuses instead of decoding a prefix silently. */
  @Test
  void seedDecoderRefusesTruncatedIndefiniteMap() {
    byte[] truncated =
        HEX.parseHex("82" + "bf" + "581c" + "aa".repeat(28) + "9f" + "fa3f000000" + "ff");
    assertThrows(
        RuntimeException.class, () -> NonMyopicLikelihoods.decodeItem(truncated));
  }

  /** (-) a short history refuses: every history holds exactly 100 weights. */
  @Test
  void shortHistoryRefuses() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            NonMyopicLikelihoods.updateHistories(
                Map.of(), Map.of(new byte[28], List.of(1.0f))));
  }

  private static byte[] intToBytes(int v) {
    return new byte[] {
      (byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v
    };
  }
}
