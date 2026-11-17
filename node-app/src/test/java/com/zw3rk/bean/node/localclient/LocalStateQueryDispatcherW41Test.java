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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.DijkstraW41Parameters;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * LF4 (w41 step 7a): {@code GetCurrentPParams} serves the 54-entry rc-2026w41 Dijkstra array only
 * when the armed Leios generation is rc-2026w41; the w36 array (46) and every earlier path are
 * served as before.
 *
 * <p>The rule, cardano-ledger {@code 505fa72260632fca6df33e18e18719730bf9a460}: {@code EncCBOR
 * (PParams era)} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:204-209}) over
 * Dijkstra's 54 {@code eraPParams} ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/
 * PParams.hs:741-795}). The goldens are ouroboros-consensus {@code
 * ouroboros-consensus-cardano/golden/cardano/QueryVersion3/CardanoNodeToClientVersion19/}: the
 * query {@code Query_Dijkstra_GetCurrentPParams} ({@code 820082078103}, the same at {@code
 * 5cc95f4c} and {@code cbd10033}) under the top-level {@code BlockQuery} {@code [0, …]}, and the
 * reply {@code Result_Dijkstra_EmptyPParams} at {@code 5cc95f4c} (206 bytes, sha256 {@code
 * 08b842dc…ce17810}) and at {@code cbd10033} (182 bytes, sha256 {@code 260a8e86…f58c2b}). The pin
 * {@code a8202cd7f3} and the relays' {@code cardano-ledger-conway-1.22.1.0} have no rc-2026w41
 * parameters.
 */
final class LocalStateQueryDispatcherW41Test {

  private static final HexFormat HEX = HexFormat.of();

  /** {@code [0, BlockQuery]} around {@code Query_Dijkstra_GetCurrentPParams}. */
  private static final byte[] QUERY = HEX.parseHex("8200" + "820082078103");

  private static final String W41_GOLDEN =
      "819836000000190800000000001864d81e820001d81e820001d81e820001820c000000a082d81e820001"
          + "d81e8200018200008200000018960585d81e820001d81e820001d81e820001d81e820001d81e820001"
          + "8ad81e820001d81e820001d81e820001d81e820001d81e820001d81e820001d81e820001d81e820001"
          + "d81e820001d81e820001000000000000d81e820001000001d81e82011b8ac7230489e80000f6d81e8200"
          + "0100000000d81e82000100008200000000d81e82011b8ac7230489e80000000080d81e8200010000";

  private static final String W36_GOLDEN =
      "81982e000000190800000000001864d81e820001d81e820001d81e820001820c000000a082d81e820001"
          + "d81e8200018200008200000018960585d81e820001d81e820001d81e820001d81e820001d81e820001"
          + "8ad81e820001d81e820001d81e820001d81e820001d81e820001d81e820001d81e820001d81e820001"
          + "d81e820001d81e820001000000000000d81e820001000001d81e82011b8ac7230489e80000f6d81e8200"
          + "0100000000d81e820001000082000000";

  /** The w41 golden's array as a decoder also accepts it (length head, integers, lists, ratio). */
  private static final String W41_NON_CANONICAL =
      "99003618000000190800000000001864d81e820001d81e820001d81e820001820c000000a082d81e820001"
          + "d81e8200018200008200000018960585d81e820001d81e820001d81e820001d81e820001d81e820001"
          + "8ad81e820001d81e820001d81e820001d81e820001d81e820001d81e820001d81e820001d81e820001"
          + "d81e820001d81e820001000000000000d81e820001000001d81e82011b8ac7230489e80000f6d81e8200"
          + "0100000000d81e82000100008200000000d81e9f011b8ac7230489e80000ff00009fffd81e820005001b"
          + "0000000000000000";

  private static byte[] array(String golden) {
    byte[] all = HEX.parseHex(golden);
    return Arrays.copyOfRange(all, 1, all.length);
  }

  private static String answer(byte[] held, Supplier<LeiosPrototype> generation) {
    NodeQueryState state =
        new NodeQueryState() {
          @Override
          public byte[] protocolParametersCbor() {
            return held;
          }
        };
    LocalStateQueryDispatcher d =
        new LocalStateQueryDispatcher(2, state, () -> Era.DIJKSTRA, null, null, generation);
    return HEX.formatHex(d.answer(QUERY));
  }

  /** (+) Under rc-2026w41 the reply is the upstream golden, from its own bytes. */
  @Test
  void underRc2026w41TheGoldenIsServedAsItself() {
    assertEquals(W41_GOLDEN, answer(array(W41_GOLDEN), () -> LeiosPrototype.W42));
  }

  /** (+) Under rc-2026w41 a non-canonical array is served in the stock form: the golden. */
  @Test
  void underRc2026w41ANonCanonicalArrayIsServedAsTheGolden() {
    assertEquals(W41_GOLDEN, answer(HEX.parseHex(W41_NON_CANONICAL), () -> LeiosPrototype.W42));
  }

  /** (+) Seeded from the genesis values, the widened array is served as built. */
  @Test
  void underRc2026w41AnArrayWidenedFromGenesisValuesIsServed() {
    byte[] w41 = DijkstraW41Parameters.appendTo(array(W36_GOLDEN), DijkstraW41Parameters.EMPTY);
    assertEquals(W41_GOLDEN, answer(w41, () -> LeiosPrototype.W42));
  }

  /** (-, below W42) Before rc-2026w41 a 54-entry array is served as held, as today. */
  @Test
  void beforeRc2026w41A54EntryArrayIsServedAsHeld() {
    for (LeiosPrototype generation : List.of(LeiosPrototype.NONE)) {
      assertEquals(
          "81" + W41_NON_CANONICAL,
          answer(HEX.parseHex(W41_NON_CANONICAL), () -> generation),
          generation.name());
    }
  }

  /**
   * (+, at every generation) The 46-entry golden is served as before at every generation, and the
   * generation is not even read for it: a Conway or pre-W42 Dijkstra array never consults it.
   */
  @Test
  void theW36GoldenIsServedWithoutReadingTheGeneration() {
    AtomicInteger reads = new AtomicInteger();
    assertEquals(
        W36_GOLDEN,
        answer(
            array(W36_GOLDEN),
            () -> {
              reads.incrementAndGet();
              throw new AssertionError("the generation is read for a w36 array");
            }));
    assertEquals(0, reads.get());
    for (LeiosPrototype generation : LeiosPrototype.values()) {
      assertEquals(W36_GOLDEN, answer(array(W36_GOLDEN), () -> generation), generation.name());
    }
  }

  /**
   * (+, C2) A W42 snapshot's 46-entry array is served as held even after a successful W42 arm has
   * stored the genesis tails: {@link DijkstraW41Parameters#installInitialEntries} never splices
   * them into the served array ("a 46-entry array stays 46 entries").
   */
  @Test
  void aStoredGenesisTailDoesNotWidenAServed46EntryArray() {
    DijkstraW41Parameters.installInitialEntries(DijkstraW41Parameters.EMPTY);
    try {
      assertEquals(
          W36_GOLDEN, answer(array(W36_GOLDEN), () -> LeiosPrototype.W42), "W42 generation");
    } finally {
      DijkstraW41Parameters.clearInitialEntries();
    }
  }
}
