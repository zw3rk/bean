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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.node.replay.PreConwayPParamUpdate.Proposals;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression for CON10-2: {@code PreConwayPParamUpdate.quorumWinner} grouped proposals by their
 * verbatim wire bytes, so two genesis keys proposing the same parameter map with different CBOR key
 * orders (or integer widths) split the quorum and no winner was found.
 *
 * <p>(+) identical encodings still elect a winner, distinct maps still elect none, and malformed
 * bytes fall back to verbatim grouping. (-) the same map in different key orders (or integer
 * widths) now forms one quorum.
 */
final class Regression_con10_2_preconway_quorum_canonical_map_order {

  private static byte[] map(int[] keys, long[] values) {
    CborWriter w = new CborWriter().writeMapHeader(keys.length);
    for (int i = 0; i < keys.length; i++) {
      w.writeUInt(keys[i]).writeUInt(values[i]);
    }
    return w.toByteArray();
  }

  private static Proposals proposals(Map<String, byte[]> byGenesisKey, long voteEpoch) {
    return new Proposals(byGenesisKey, voteEpoch);
  }

  @Test
  void identicalEncodingsElectAWinner() {
    byte[] update = map(new int[] {2, 3}, new long[] {100L, 200L});
    Map<String, byte[]> byKey = new LinkedHashMap<>();
    byKey.put("aa", update);
    byKey.put("bb", update.clone());
    Optional<byte[]> winner = PreConwayPParamUpdate.quorumWinner(proposals(byKey, 1L), 2L);
    assertTrue(winner.isPresent(), "a unanimous verbatim update still wins");
    assertArrayEquals(update, winner.get());
  }

  @Test
  void distinctMapsElectNoWinner() {
    Map<String, byte[]> byKey = new LinkedHashMap<>();
    byKey.put("aa", map(new int[] {2}, new long[] {100L}));
    byKey.put("bb", map(new int[] {2}, new long[] {101L}));
    assertEquals(
        Optional.empty(),
        PreConwayPParamUpdate.quorumWinner(proposals(byKey, 1L), 2L),
        "different parameter maps must not be grouped together");
  }

  @Test
  void sameMapInDifferentKeyOrderFormsOneQuorum() {
    byte[] ascending = map(new int[] {2, 3}, new long[] {100L, 200L});
    byte[] descending = map(new int[] {3, 2}, new long[] {200L, 100L});
    byte[] other = map(new int[] {2}, new long[] {100L});
    Map<String, byte[]> byKey = new LinkedHashMap<>();
    byKey.put("aa", ascending);
    byKey.put("bb", descending);
    byKey.put("cc", other);
    Optional<byte[]> winner = PreConwayPParamUpdate.quorumWinner(proposals(byKey, 1L), 2L);
    assertTrue(winner.isPresent(), "the same map in another key order votes for the same update");
    assertArrayEquals(
        PreConwayPParamUpdate.canonicalizeCbor(ascending),
        PreConwayPParamUpdate.canonicalizeCbor(winner.get()),
        "the winner is the same parameter map");
  }

  @Test
  void sameMapInDifferentIntegerWidthsFormsOneQuorum() {
    // {2: 100} with a minimal 1-byte head vs a non-minimal 2-byte head (0x19 0x00 0x64).
    byte[] minimal = new byte[] {(byte) 0xa1, 0x02, (byte) 0x18, 0x64};
    byte[] wideMap = new byte[] {(byte) 0xa1, 0x02, 0x19, 0x00, 0x64};
    Map<String, byte[]> byKey = new LinkedHashMap<>();
    byKey.put("aa", minimal);
    byKey.put("bb", wideMap);
    Optional<byte[]> winner = PreConwayPParamUpdate.quorumWinner(proposals(byKey, 1L), 2L);
    assertTrue(winner.isPresent(), "the same map in another integer width votes identically");
    assertArrayEquals(
        minimal,
        PreConwayPParamUpdate.canonicalizeCbor(winner.get()),
        "canonical form uses the minimal integer encoding");
  }

  @Test
  void indefiniteMapsCanonicalizeToDefiniteSortedForm() {
    CborWriter w =
        new CborWriter()
            .beginIndefiniteMap()
            .writeUInt(3)
            .writeUInt(200L)
            .writeUInt(2)
            .writeUInt(100L)
            .writeBreak();
    byte[] canonical = PreConwayPParamUpdate.canonicalizeCbor(w.toByteArray());
    assertArrayEquals(
        map(new int[] {2, 3}, new long[] {100L, 200L}),
        canonical,
        "an indefinite map canonicalizes to the definite sorted form");
  }

  @Test
  void malformedBytesFallBackToVerbatimGrouping() {
    byte[] malformed = new byte[] {(byte) 0xa1, 0x02}; // truncated map
    Map<String, byte[]> byKey = new LinkedHashMap<>();
    byKey.put("aa", malformed);
    byKey.put("bb", malformed.clone());
    Optional<byte[]> winner = PreConwayPParamUpdate.quorumWinner(proposals(byKey, 1L), 2L);
    assertTrue(winner.isPresent(), "identical malformed proposals still group verbatim");
    assertArrayEquals(malformed, winner.get());
    assertArrayEquals(
        malformed,
        PreConwayPParamUpdate.canonicalizeCbor(malformed),
        "malformed input canonicalizes to itself");
  }

  @Test
  void canonicalHexIsStableAcrossOrders() {
    byte[] ascending = map(new int[] {2, 3}, new long[] {100L, 200L});
    byte[] descending = map(new int[] {3, 2}, new long[] {200L, 100L});
    assertEquals(
        HexFormat.of().formatHex(PreConwayPParamUpdate.canonicalizeCbor(ascending)),
        HexFormat.of().formatHex(PreConwayPParamUpdate.canonicalizeCbor(descending)));
  }
}
