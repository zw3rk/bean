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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * LF4 (w41 step 7a): the eight rc-2026w41 parameters as entries 46-53 of the Dijkstra {@code
 * PParams} array, from their genesis values.
 *
 * <p>The rule, cardano-ledger {@code 505fa72260632fca6df33e18e18719730bf9a460}: at the Conway to
 * Dijkstra translation the parameters are {@code upgradePParams dgUpgradePParams} ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Translation.hs:87-88}), and {@code
 * upgradeDijkstraPParams} takes each of the eight from the genesis as it is ({@code
 * Dijkstra/PParams.hs:593-599, :657-664}). The array writes them after the w36 entries in {@code
 * eraPParams} order ({@code :741-795}; {@code Core/PParams.hs:204-209}), each by its {@code
 * EncCBOR}: {@code SlotInterval}, {@code Word16} and {@code CoinPerByte} as an unsigned integer,
 * {@code PositiveInterval} and {@code UnitInterval} as tag 30 over the reduced terms, {@code
 * StrictMaybe Word32} as {@code []} / {@code [x]} ({@code Encoder.hs:331-334}), {@code Coin} as an
 * integer. Ranges are the types' ({@code BaseTypes.hs:489-510}: a positive interval is at least
 * {@code 1 % 10^19}). The pin {@code a8202cd7f3} and the relays' {@code
 * cardano-ledger-conway-1.22.1.0} have none of these parameters.
 *
 * <p>Second route: the values of {@code emptyDijkstraPParams} ({@code PParams.hs:1249-1256})
 * appended to the w36 golden give the rc-2026w41 golden ({@link StockShapesW41Test}).
 */
final class DijkstraW41ParametersTest {

  private static final HexFormat HEX = HexFormat.of();

  private static String entries(DijkstraW41Parameters.Values values) {
    StringBuilder sb = new StringBuilder();
    for (byte[] entry : DijkstraW41Parameters.arrayEntries(values)) {
      sb.append(HEX.formatHex(entry)).append(' ');
    }
    return sb.toString().trim();
  }

  private static DijkstraW41Parameters.Values values(
      long minAge,
      Ratio healing,
      int boost,
      int committee,
      OptionalLong round,
      Ratio margin,
      long policy,
      long datumByte) {
    return new DijkstraW41Parameters.Values(
        minAge, healing, boost, committee, round, margin, policy, datumByte);
  }

  /** (+) {@code emptyDijkstraPParams} gives the golden's last eight entries. */
  @Test
  void theEmptyValuesAreTheGoldensLastEightEntries() {
    assertEquals(
        "00 d81e82011b8ac7230489e80000 00 00 80 d81e820001 00 00",
        entries(DijkstraW41Parameters.EMPTY));
  }

  /** (+) Appended to the w36 golden, they are the rc-2026w41 golden (a second route). */
  @Test
  void appendedToTheW36GoldenTheyAreTheRc2026w41Golden() {
    byte[] w36 = StockShapesW41Test.array(StockShapesW41Test.W36_GOLDEN);
    byte[] w41 = StockShapesW41Test.array(StockShapesW41Test.W41_GOLDEN);
    assertArrayEquals(w41, DijkstraW41Parameters.appendTo(w36, DijkstraW41Parameters.EMPTY));
  }

  /**
   * (+) The two upstream w41 genesis documents: ouroboros-leios {@code rc-2026w41} {@code
   * demo/proto-devnet/config/genesis/dijkstra-genesis.json} (0, 1, 0, 0, null, 0, 0, 0) and
   * cardano-node {@code 715b8d2a} {@code
   * cardano-node/test/cardano-config-compare/config/dijkstra-genesis.json} (90, 0.5, 15, 800, 0,
   * 0.05, 0, 0).
   */
  @Test
  void theUpstreamGenesisValuesAreEncodedByType() {
    assertEquals(
        "00 d81e820101 00 00 80 d81e820001 00 00",
        entries(values(0, Ratio.ONE, 0, 0, OptionalLong.empty(), Ratio.ZERO, 0, 0)));
    assertEquals(
        "185a d81e820102 0f 190320 8100 d81e820114 00 00",
        entries(values(90, Ratio.of(1, 2), 15, 800, OptionalLong.of(0), Ratio.of(1, 20), 0, 0)));
  }

  /** (+) Each value at the top of its type. */
  @Test
  void eachValueAtTheTopOfItsType() {
    BigInteger word64 = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
    assertEquals(
        "1affffffff d81e821bffffffffffffffff01 19ffff 19ffff 811affffffff d81e820101"
            + " 1b7fffffffffffffff 1b7fffffffffffffff",
        entries(
            values(
                0xFFFF_FFFFL,
                new Ratio(word64, BigInteger.ONE),
                0xFFFF,
                0xFFFF,
                OptionalLong.of(0xFFFF_FFFFL),
                Ratio.ONE,
                Long.MAX_VALUE,
                Long.MAX_VALUE)));
  }

  /** (+) The widened array is a fixed point of the served rc-2026w41 shape (a third route). */
  @Test
  void theWidenedArrayIsAFixedPointOfTheServedShape() {
    byte[] w41 =
        DijkstraW41Parameters.appendTo(
            StockShapesW41Test.array(StockShapesW41Test.W36_GOLDEN),
            values(90, Ratio.of(1, 2), 15, 800, OptionalLong.of(0), Ratio.of(1, 20), 0, 0));
    assertArrayEquals(w41, StockShapes.protocolParameters(w41, LeiosPrototype.W42));
  }

  /** (-) Only a 46-entry w36 Dijkstra array is widened. */
  @Test
  void onlyAW36DijkstraArrayIsWidened() {
    byte[] conway = ConwayProtocolParams.pparams();
    byte[] w41 = StockShapesW41Test.array(StockShapesW41Test.W41_GOLDEN);
    for (byte[] notW36 : List.of(conway, w41)) {
      assertThrows(
          IllegalArgumentException.class,
          () -> DijkstraW41Parameters.appendTo(notW36, DijkstraW41Parameters.EMPTY));
    }
  }

  /** (-) A value outside its upstream type is refused. */
  @Test
  void aValueOutsideItsTypeIsRefused() {
    BigInteger word64 = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
    BigInteger tenTo19 = BigInteger.TEN.pow(19);
    Map<String, Supplier<DijkstraW41Parameters.Values>> m = new LinkedHashMap<>();
    m.put(
        "minAge 2^32",
        () -> values(1L << 32, Ratio.ONE, 0, 0, OptionalLong.empty(), Ratio.ZERO, 0, 0));
    m.put("minAge -1", () -> values(-1, Ratio.ONE, 0, 0, OptionalLong.empty(), Ratio.ZERO, 0, 0));
    m.put("healing 0", () -> values(0, Ratio.ZERO, 0, 0, OptionalLong.empty(), Ratio.ZERO, 0, 0));
    m.put(
        "healing 1/(10^19+1)",
        () ->
            values(
                0,
                new Ratio(BigInteger.ONE, tenTo19.add(BigInteger.ONE)),
                0,
                0,
                OptionalLong.empty(),
                Ratio.ZERO,
                0,
                0));
    m.put(
        "healing 2^64",
        () ->
            values(
                0,
                new Ratio(word64.add(BigInteger.ONE), BigInteger.ONE),
                0,
                0,
                OptionalLong.empty(),
                Ratio.ZERO,
                0,
                0));
    m.put("healing null", () -> values(0, null, 0, 0, OptionalLong.empty(), Ratio.ZERO, 0, 0));
    m.put(
        "boost 65536",
        () -> values(0, Ratio.ONE, 65536, 0, OptionalLong.empty(), Ratio.ZERO, 0, 0));
    m.put("boost -1", () -> values(0, Ratio.ONE, -1, 0, OptionalLong.empty(), Ratio.ZERO, 0, 0));
    m.put(
        "committee 65536",
        () -> values(0, Ratio.ONE, 0, 65536, OptionalLong.empty(), Ratio.ZERO, 0, 0));
    m.put(
        "round 2^32",
        () -> values(0, Ratio.ONE, 0, 0, OptionalLong.of(1L << 32), Ratio.ZERO, 0, 0));
    m.put("round null", () -> values(0, Ratio.ONE, 0, 0, null, Ratio.ZERO, 0, 0));
    m.put(
        "margin 5/4", () -> values(0, Ratio.ONE, 0, 0, OptionalLong.empty(), Ratio.of(5, 4), 0, 0));
    m.put(
        "margin -1/4",
        () -> values(0, Ratio.ONE, 0, 0, OptionalLong.empty(), Ratio.of(-1, 4), 0, 0));
    m.put("policy -1", () -> values(0, Ratio.ONE, 0, 0, OptionalLong.empty(), Ratio.ZERO, -1, 0));
    m.put(
        "datum byte -1", () -> values(0, Ratio.ONE, 0, 0, OptionalLong.empty(), Ratio.ZERO, 0, -1));
    for (Map.Entry<String, Supplier<DijkstraW41Parameters.Values>> e : m.entrySet()) {
      assertThrows(RuntimeException.class, () -> e.getValue().get(), e.getKey());
    }
  }
}
