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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GenesisPParams;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * B1 T5: following enactments. Update maps are the shape RATIFY enacts; the epoch-24 live enactment
 * was keys 45 and 46 (308000 / 2000000).
 */
final class GenesisParamStateTest {

  private static List<byte[]> base() {
    List<byte[]> e = new ArrayList<>();
    for (int i = 0; i < GenesisPParams.WIDTH; i++) {
      e.add(new CborWriter().writeUInt(1000 + i).toByteArray());
    }
    e.set(12, new CborWriter().writeArrayHeader(2).writeUInt(12).writeUInt(0).toByteArray());
    e.set(15, new CostModels(Map.of(0, new long[] {1, 2}, 2, new long[] {3})).encodeCbor());
    return e;
  }

  /** WB-11: a Conway-width (31-entry) base — the first 31 slots of {@link #base()}. */
  private static List<byte[]> conwayBase() {
    List<byte[]> e = new ArrayList<>();
    for (int i = 0; i < GenesisPParams.CONWAY_WIDTH; i++) {
      e.add(new CborWriter().writeUInt(2000 + i).toByteArray());
    }
    e.set(12, new CborWriter().writeArrayHeader(2).writeUInt(8).writeUInt(0).toByteArray());
    e.set(15, new CostModels(Map.of(0, new long[] {1, 2}, 2, new long[] {3})).encodeCbor());
    return e;
  }

  private static byte[] update(long... keyValue) {
    CborWriter w = new CborWriter().writeMapHeader(keyValue.length / 2);
    for (int i = 0; i < keyValue.length; i += 2) {
      w.writeUInt(keyValue[i]).writeUInt(keyValue[i + 1]);
    }
    return w.toByteArray();
  }

  private static byte[] entry(byte[] array, int index) {
    return GenesisPParams.slots(array).get(index);
  }

  private static byte[] uint(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }

  /** Runs {@code r} under the ratify.enact posture {@code value} ({@code null} = unset = ON). */
  private static void withRatifyEnact(String value, Runnable r) {
    String previous = System.getProperty(Enact.RATIFY_ENACT_PROPERTY);
    if (value == null) {
      System.clearProperty(Enact.RATIFY_ENACT_PROPERTY);
    } else {
      System.setProperty(Enact.RATIFY_ENACT_PROPERTY, value);
    }
    try {
      r.run();
    } finally {
      if (previous == null) {
        System.clearProperty(Enact.RATIFY_ENACT_PROPERTY);
      } else {
        System.setProperty(Enact.RATIFY_ENACT_PROPERTY, previous);
      }
    }
  }

  @Test
  void beforeAnyEnactmentBothViewsAreTheBase() {
    GenesisParamState s = new GenesisParamState(base());
    byte[] want = GenesisPParams.toArray(base());
    assertArrayEquals(want, s.servedArrayFor(0));
    assertArrayEquals(want, s.enactedArrayFor(99));
  }

  @Test
  void followedKeysAreServedFromTheEnteringEpoch() {
    GenesisParamState s = new GenesisParamState(base());
    s.enact(24, List.of(update(45, 308_000, 46, 2_000_000)));
    assertArrayEquals(uint(1042), entry(s.servedArrayFor(23), 42));
    assertArrayEquals(uint(308_000), entry(s.servedArrayFor(24), 42));
    assertArrayEquals(uint(2_000_000), entry(s.servedArrayFor(30), 43));
    assertEquals(0, s.staleDistinctTotal());
    assertTrue(s.staleSince(30).isEmpty());
  }

  /**
   * The WS76 F2 deferral is the ratify.enact=OFF escape hatch: with the flag off the served view
   * keeps genesis values for keys outside FOLLOWED_KEYS and records them stale.
   */
  @Test
  void aDeferredKeyStaysAtItsGenesisValueAndLeavesAStaleRecord() {
    withRatifyEnact(
        "false",
        () -> {
          GenesisParamState s = new GenesisParamState(base());
          s.enact(31, List.of(update(17, 4_000, 8, 200, 34, 77)));
          assertArrayEquals(uint(1014), entry(s.servedArrayFor(40), 14), "coinsPerUTxOByte deferred");
          assertArrayEquals(uint(1008), entry(s.servedArrayFor(40), 8), "nOpt deferred");
          assertArrayEquals(uint(77), entry(s.servedArrayFor(40), 31), "key 34 followed");
          assertArrayEquals(uint(4_000), entry(s.enactedArrayFor(40), 14), "RATIFY's view has it");
          assertArrayEquals(uint(200), entry(s.enactedArrayFor(40), 8));
          assertEquals(Map.of(17, 31L, 8, 31L), s.staleSince(40));
          assertTrue(s.staleSince(30).isEmpty());
          assertEquals(2, s.staleDistinctTotal());
        });
  }

  /**
   * With ratify.enact ON (the default) the served view IS the enacted view: keys 0-39 (the
   * QuantumDingo epoch-10 {@code maxTxExUnits} case) are served as enacted, nothing is stale,
   * and a rollback across the boundary restores the prior epoch's served array exactly.
   */
  @Test
  void withRatifyEnactOnTheServedViewIsTheEnactedViewAndRollbackRestoresIt() {
    withRatifyEnact(
        null,
        () -> {
          GenesisParamState s = new GenesisParamState(base());
          // key 2 maxBBSize -> slot 2, key 3 maxTxSize -> slot 3, key 17 -> slot 14,
          // key 20 maxTxExUnits -> slot 17 (indexOfUpdateKey shifts by the version slot)
          s.enact(10, List.of(update(2, 262_144, 3, 65_536, 17, 4_000, 20, 16_500_000)));
          assertArrayEquals(s.enactedArrayFor(10), s.servedArrayFor(10));
          assertArrayEquals(uint(262_144), entry(s.servedArrayFor(10), 2));
          assertArrayEquals(uint(65_536), entry(s.servedArrayFor(10), 3));
          assertArrayEquals(uint(4_000), entry(s.servedArrayFor(10), 14));
          assertArrayEquals(uint(16_500_000), entry(s.servedArrayFor(10), 17));
          assertEquals(0, s.staleDistinctTotal(), "nothing deferred, nothing stale");
          assertTrue(s.staleSince(40).isEmpty());
          assertArrayEquals(GenesisPParams.toArray(base()), s.servedArrayFor(9));
          s.discardAfter(9);
          assertArrayEquals(GenesisPParams.toArray(base()), s.servedArrayFor(10));
          assertArrayEquals(s.enactedArrayFor(10), s.servedArrayFor(10));
        });
  }

  @Test
  void theProtocolVersionIsFollowed() {
    GenesisParamState s = new GenesisParamState(base());
    s.enactVersion(25, 13, 0);
    assertArrayEquals(entry(GenesisPParams.toArray(base()), 12), entry(s.servedArrayFor(24), 12));
    assertArrayEquals(
        new CborWriter().writeArrayHeader(2).writeUInt(13).writeUInt(0).toByteArray(),
        entry(s.servedArrayFor(25), 12));
    assertArrayEquals(entry(s.servedArrayFor(30), 12), entry(s.enactedArrayFor(30), 12));
  }

  /**
   * Key 53 ({@code perasBootstrapRound}) is a StrictMaybe: the update encodes {@code null}/uint,
   * the full array slot is {@code []}/{@code [uint]}. The fold must convert (as {@code Enact}'s own
   * overlay does), or the served slot is undecodable and StockShapes throws normalizing it at W42+.
   */
  @Test
  void perasBootstrapRoundIsServedInSlotFormAndNormalizesAtW42() throws Exception {
    byte[] empty = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] just7 = new CborWriter().writeArrayHeader(1).writeUInt(7).toByteArray();
    byte[] nullUpdate =
        new CborWriter().writeMapHeader(1).writeUInt(53).writeNull().toByteArray();
    // On the synthetic base the slot conversion is pinned directly (slot 50 = key 53).
    GenesisParamState s = new GenesisParamState(base(), null, null, true);
    s.enact(5, List.of(nullUpdate));
    assertArrayEquals(empty, entry(s.servedArrayFor(5), 50), "null update -> [] slot");
    assertArrayEquals(empty, entry(s.enactedArrayFor(5), 50));
    s.enact(6, List.of(update(53, 7)));
    assertArrayEquals(just7, entry(s.servedArrayFor(6), 50), "uint update -> [uint] slot");
    assertArrayEquals(just7, entry(s.enactedArrayFor(6), 50));

    // On a real stock array the served form normalizes at W42 without throwing.
    GenesisParamState live = B4Rig.b1State();
    live.enact(5, List.of(nullUpdate));
    live.enact(6, List.of(update(53, 7)));
    byte[] normalized =
        com.zw3rk.bean.ledger.conway.StockShapes.protocolParameters(
            live.servedArrayFor(6), com.zw3rk.bean.ledger.conway.LeiosPrototype.W42);
    assertArrayEquals(just7, entry(normalized, 50), "the normalized slot keeps [7]");
    byte[] normalizedNull =
        com.zw3rk.bean.ledger.conway.StockShapes.protocolParameters(
            live.servedArrayFor(5), com.zw3rk.bean.ledger.conway.LeiosPrototype.W42);
    assertArrayEquals(empty, entry(normalizedNull, 50), "the normalized slot keeps []");
  }

  /**
   * A Conway-born state entering Dijkstra widens 31 -> 54 fields at the translation: the staged
   * tail (or the empty tail when none is staged), with Dijkstra-only updates applying from the
   * fork epoch on — never a 31-field array under era 7. A rollback behind the fork undoes the
   * widening exactly.
   */
  @Test
  void conwayBornWidensTo54AtTheDijkstraForkAndAppliesDijkstraKeys() {
    List<byte[]> tail = new ArrayList<>(GenesisPParams.emptyDijkstraTail());
    tail.set(0, uint(4242)); // key 34's staged genesis value, to prove the tail is the staged one
    GenesisParamState s = new GenesisParamState(conwayBase(), cm -> cm, tail, true);
    assertEquals(31, GenesisPParams.slots(s.servedArrayFor(8)).size(), "Conway width before the fork");
    assertTrue(s.enactVersion(9, 12, 0), "the fork into Dijkstra moves the translation");
    s.enact(9, List.of(update(34, 777))); // Dijkstra-only key entering the fork epoch itself
    s.enact(11, List.of(update(49, 55))); // and a W41 key after it
    byte[] at9 = s.servedArrayFor(9);
    assertEquals(GenesisPParams.WIDTH, GenesisPParams.slots(at9).size(), "54-wide from the fork");
    assertArrayEquals(uint(777), entry(at9, 31), "the boundary's key 34 overrides the staged tail");
    assertArrayEquals(uint(55), entry(s.servedArrayFor(11), 46), "key 49 lands at slot 46");
    assertArrayEquals(
        new CborWriter().writeArrayHeader(2).writeUInt(12).writeUInt(0).toByteArray(),
        entry(at9, 12),
        "the enacted version is served");
    assertEquals(GenesisPParams.WIDTH, GenesisPParams.slots(s.enactedArrayFor(11)).size());
    s.discardAfter(8);
    assertEquals(31, GenesisPParams.slots(s.servedArrayFor(20)).size(), "rollback undoes the widening");

    // Without a staged tail or cost-model translator the widening still happens, with the empty
    // Dijkstra tail.
    GenesisParamState bare = new GenesisParamState(conwayBase(), null, null, true);
    bare.enactVersion(9, 12, 0);
    assertEquals(GenesisPParams.WIDTH, GenesisPParams.slots(bare.servedArrayFor(9)).size());
    assertArrayEquals(uint(0), entry(bare.servedArrayFor(9), 31), "the empty tail's key 34 is 0");
  }

  @Test
  void conwayWidthStateServesItsBase() {
    GenesisParamState s = new GenesisParamState(conwayBase());
    byte[] want = GenesisPParams.toArray(conwayBase());
    assertArrayEquals(want, s.servedArrayFor(0));
    assertArrayEquals(want, s.enactedArrayFor(99));
  }

  @Test
  void dijkstraKeyedUpdateOnConwayWidthStateKeepsTheBase() {
    GenesisParamState s = new GenesisParamState(conwayBase());
    // Key 34 (maxRefScriptSizePerBlock) lands on slot 31: no slot on a 31-entry state. The fold
    // keeps the base instead of throwing (fail-closed by position), with no stale record (a
    // followed key is served, never deferred) and no fold failure (the update decodes).
    s.enact(5, List.of(update(34, 77)));
    assertArrayEquals(GenesisPParams.toArray(conwayBase()), s.servedArrayFor(9));
    assertArrayEquals(GenesisPParams.toArray(conwayBase()), s.enactedArrayFor(9));
    assertTrue(s.staleSince(9).isEmpty());
    assertEquals(0, s.foldFailureTotal());
    assertEquals(0, s.staleDistinctTotal());
  }

  /**
   * AD17: the distinct count survives more pairs than the old 4096 backstop: a pair re-enacted
   * after a rollback is still counted once, however many distinct pairs came between.
   */
  @Test
  void ad17ADistinctCountSurvivesThousandsOfPairsAndARecrossing() {
    // The stale accounting this pins exists only in the ratify.enact=OFF (WS76 F2) posture.
    withRatifyEnact(
        "false",
        () -> {
          GenesisParamState s = new GenesisParamState(base());
          for (long epoch = 10; epoch < 10 + 5_000; epoch++) {
            s.enact(epoch, List.of(update(17, 4_000)));
          }
          assertEquals(5_000, s.staleDistinctTotal(), "one distinct (epoch, key) per epoch");
          s.discardAfter(9);
          s.enact(10, List.of(update(17, 4_000))); // the oldest pair, re-enacted after a rollback
          assertEquals(5_000, s.staleDistinctTotal(), "AD17: a re-enacted pair is not counted again");
          s.enact(10, List.of(update(8, 200))); // a genuinely new pair is
          assertEquals(5_001, s.staleDistinctTotal());
        });
  }

  @Test
  void rollbackIsExactAndARecrossingIsIdempotent() {
    // The stale count pinned here is the ratify.enact=OFF (WS76 F2) accounting.
    withRatifyEnact(
        "false",
        () -> {
          GenesisParamState s = new GenesisParamState(base());
          s.enact(24, List.of(update(45, 5, 17, 6)));
          s.enactVersion(24, 13, 0);
          byte[] servedAfter = s.servedArrayFor(30);
          byte[] enactedAfter = s.enactedArrayFor(30);
          s.discardAfter(23);
          assertArrayEquals(GenesisPParams.toArray(base()), s.servedArrayFor(30));
          assertArrayEquals(GenesisPParams.toArray(base()), s.enactedArrayFor(30));
          assertTrue(s.staleSince(30).isEmpty());
          s.enact(24, List.of(update(45, 5, 17, 6)));
          s.enactVersion(24, 13, 0);
          s.enact(24, List.of(update(45, 5, 17, 6)));
          assertArrayEquals(servedAfter, s.servedArrayFor(30));
          assertArrayEquals(enactedAfter, s.enactedArrayFor(30));
          assertEquals(1, s.staleDistinctTotal(), "the same (epoch, key) is counted once");
        });
  }

  @Test
  void anEmptyRecrossingClearsTheEpochAndLaterUpdatesWin() {
    GenesisParamState s = new GenesisParamState(base());
    s.enact(24, List.of(update(45, 1), update(45, 2)));
    assertArrayEquals(uint(2), entry(s.servedArrayFor(24), 42));
    s.enact(24, List.of());
    assertArrayEquals(uint(1042), entry(s.servedArrayFor(24), 42));
  }

  @Test
  void aCostModelUpdateReplacesOneLanguageInTheEnactedView() {
    // The served-keeps-base half is the ratify.enact=OFF (WS76 F2) posture; the enacted view
    // is the same either way.
    withRatifyEnact(
        "false",
        () -> {
          GenesisParamState s = new GenesisParamState(base());
          byte[] models = new CostModels(Map.of(0, new long[] {9, 9, 9})).encodeCbor();
          byte[] update =
              new CborWriter().writeMapHeader(1).writeUInt(18).writeEncoded(models).toByteArray();
          s.enact(5, List.of(update));
          CostModels enacted =
              CostModels.decode(
                  new com.zw3rk.bean.cbor.CborReader(
                      java.lang.foreign.MemorySegment.ofArray(entry(s.enactedArrayFor(5), 15))));
          assertEquals(3, enacted.forLanguage(0).orElseThrow().length);
          assertEquals(1, enacted.forLanguage(2).orElseThrow().length, "other languages are kept");
          assertArrayEquals(entry(GenesisPParams.toArray(base()), 15), entry(s.servedArrayFor(5), 15));
          assertEquals(Map.of(18, 5L), s.staleSince(5));
        });
  }

  @Test
  void anUndecodableUpdateIsCountedAndDoesNotThrow() {
    GenesisParamState s = new GenesisParamState(base());
    s.enact(7, List.of(new byte[] {(byte) 0xff}));
    assertEquals(1, s.foldFailureTotal());
    assertArrayEquals(GenesisPParams.toArray(base()), s.servedArrayFor(7));
    assertFalse(s.changeEpochs().isEmpty());
  }

  @Test
  void keysOutsideTheArrayAreIgnored() {
    GenesisParamState s = new GenesisParamState(base());
    s.enact(3, List.of(update(14, 1, 57, 2)));
    assertArrayEquals(GenesisPParams.toArray(base()), s.enactedArrayFor(3));
    assertEquals(0, s.staleDistinctTotal());
  }

  /**
   * B1-F 7: a key-18 update whose vector holds a non-int element does not decode as CostModels:
   * it is counted as a fold failure at enact time. A well-formed one is not counted.
   */
  @Test
  void aCostModelUpdateWithNonIntElementsCountsAsAFoldFailure() {
    GenesisParamState s = new GenesisParamState(base());
    s.enact(5, List.of(costModelUpdate(2, 4)));
    assertEquals(0, s.foldFailureTotal(), "a well-formed vector is not a failure");
    byte[] bad =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(18)
            .writeMapHeader(1)
            .writeUInt(2)
            .writeArrayHeader(2)
            .writeUInt(7)
            .writeText("not an int")
            .toByteArray();
    s.enact(6, List.of(bad));
    assertEquals(1, s.foldFailureTotal(), "the bad vector is counted, not served silently");
  }

  /** A key-18 update naming one language, its vector written definite-length of any size. */
  private static byte[] costModelUpdate(int language, int size) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(18).writeMapHeader(1);
    w.writeUInt(language).writeArrayHeader(size);
    for (int i = 0; i < size; i++) {
      w.writeUInt(7);
    }
    return w.toByteArray();
  }

  /**
   * Upstream re-encodes the decoded CostModels when it serves them (cardano-ledger 9df9f98c {@code
   * CostModels.hs:470-471}, {@code Encoder.hs:499-508}): a definite vector of 24 in the update is
   * served indefinite; the language the update does not name keeps its upstream form.
   */
  @Test
  void aKey18UpdateWithALongDefiniteVectorIsServedIndefinite() {
    GenesisParamState s = new GenesisParamState(base());
    s.enact(24, List.of(costModelUpdate(2, 24)));
    byte[] want =
        GenesisPParams.upstreamCostModels(
            Map.of(
                0,
                new long[] {1, 2},
                2,
                new long[] {
                  7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7
                }));
    byte[] got = entry(s.enactedArrayFor(24), 15);
    assertArrayEquals(want, got);
    // map a2, language 0 definite (82 01 02), language 2 as 9f ... ff
    assertEquals(0x9f, got[6] & 0xff, "language 2's vector header");
    assertEquals(0xff, got[got.length - 1] & 0xff);
  }

  @Test
  void aKey18UpdateWithAShortVectorStaysDefinite() {
    GenesisParamState s = new GenesisParamState(base());
    s.enact(24, List.of(costModelUpdate(2, 23)));
    byte[] got = entry(s.enactedArrayFor(24), 15);
    long[] v = new long[23];
    java.util.Arrays.fill(v, 7);
    assertArrayEquals(GenesisPParams.upstreamCostModels(Map.of(0, new long[] {1, 2}, 2, v)), got);
    assertEquals(0x97, got[6] & 0xff, "definite array of 23");
  }

  @Test
  void aFoldWithoutAKey18ChangeKeepsTheBaseCostModelsBytes() {
    GenesisParamState s = new GenesisParamState(base());
    s.enact(24, List.of(update(45, 308_000)));
    assertArrayEquals(base().get(15), entry(s.enactedArrayFor(24), 15));
  }
}
