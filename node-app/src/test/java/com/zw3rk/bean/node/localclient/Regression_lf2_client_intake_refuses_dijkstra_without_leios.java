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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.era.DijkstraIntake;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.HexFormat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * LF2, step 7 (gate G2 of the Leios flag), the client side: a node that does not run the Dijkstra
 * era refuses a client's Dijkstra submission ({@code GenTx} era 7) and a Dijkstra-era state query
 * ({@code QueryIfCurrent} era 7) by name, and labels the transactions it serves with the era it
 * runs. With the flag both are served as before; Conway ones are served either way.
 *
 * <p>The rule: a node whose ledger is in Conway refuses a transaction of another era ({@code
 * HardForkApplyTxErrWrongEra}, ouroboros-consensus {@code release-ouroboros-consensus-3.0.1.0}
 * {@code Ouroboros/Consensus/HardFork/Combinator/Mempool.hs:61-66, 450-457}) and answers no query
 * of another era ({@code Ledger/Query.hs:365-387}); without {@code ExperimentalHardForksEnabled}
 * its ledger never leaves Conway (Conway 9..11, Dijkstra 12..12 in cardano-ledger {@code
 * a8202cd7f3} {@code
 * libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:127-141} and {@code
 * cardano-ledger-conway-1.22.1.0} {@code :126-140}).
 */
final class Regression_lf2_client_intake_refuses_dijkstra_without_leios {

  /** A standalone transaction in the three-element form ({@code [body, wits, aux]}). */
  private static final byte[] TX3 = {(byte) 0x83, (byte) 0xa0, (byte) 0xa0, (byte) 0xf6};

  /** BlockQuery → QueryIfCurrent → [era, [3] GetCurrentPParams]. */
  private static final byte[] PPARAMS_ERA6 =
      HexFormat.ofDelimiter(" ").parseHex("82 00 82 00 82 06 81 03");

  private static final byte[] PPARAMS_ERA7 =
      HexFormat.ofDelimiter(" ").parseHex("82 00 82 00 82 07 81 03");

  @AfterEach
  void restore() {
    Era.enableDijkstra(true);
  }

  private static byte[] genTx(int era) {
    return new CborWriter().writeArrayHeader(2).writeUInt(era).writeCborInCbor(TX3).toByteArray();
  }

  private static LocalStateQueryDispatcher dispatcher() {
    return dispatcher(Era.CONWAY);
  }

  private static LocalStateQueryDispatcher dispatcher(Era ledger) {
    NodeQueryState withPparams =
        new NodeQueryState() {
          @Override
          public byte[] protocolParametersCbor() {
            return new byte[] {(byte) 0xa0};
          }
        };
    return new LocalStateQueryDispatcher(2, withPparams, () -> ledger);
  }

  /** (−) A client's Dijkstra submission is refused by name and counted. */
  @Test
  void withoutLeiosAClientsDijkstraSubmissionIsRefusedByName() {
    Era.enableDijkstra(false);
    long before = DijkstraIntake.refused(DijkstraIntake.Intake.CLIENT_TX);
    DijkstraIntake.Refused refused =
        assertThrows(
            DijkstraIntake.Refused.class,
            () -> GenTx.extractStandaloneTx(genTx(GenTx.DIJKSTRA_ERA_INDEX)));
    assertEquals(DijkstraIntake.Intake.CLIENT_TX, refused.intake());
    assertEquals(before + 1, DijkstraIntake.refused(DijkstraIntake.Intake.CLIENT_TX));
  }

  /** (+) With the flag it is taken; a Conway submission is taken either way. */
  @Test
  void withLeiosAClientsDijkstraSubmissionIsTakenAndAConwayOneAlways() {
    Era.enableDijkstra(true);
    assertArrayEquals(TX3, GenTx.extractStandaloneTx(genTx(GenTx.DIJKSTRA_ERA_INDEX)));
    Era.enableDijkstra(false);
    assertArrayEquals(TX3, GenTx.extractStandaloneTx(genTx(GenTx.CONWAY_ERA_INDEX)));
  }

  /** (−) A node that runs no Dijkstra era serves a held transaction under Conway's arm. */
  @Test
  void withoutLeiosAThreeElementTransactionIsServedAsConway() {
    Era.enableDijkstra(false);
    assertEquals(GenTx.CONWAY_ERA_INDEX, GenTx.eraIndexOf(TX3));
  }

  /** (+) With the flag the three-element form is labelled Dijkstra, as before. */
  @Test
  void withLeiosAThreeElementTransactionIsServedAsDijkstra() {
    Era.enableDijkstra(true);
    assertEquals(GenTx.DIJKSTRA_ERA_INDEX, GenTx.eraIndexOf(TX3));
  }

  /**
   * (−) A Dijkstra-era state query is refused by name and counted. HC4: the refusal is the upstream
   * era-mismatch reply [[7, "Dijkstra"], [6, "Conway"]], in band, not a closed connection.
   */
  @Test
  void withoutLeiosADijkstraEraQueryIsRefusedByName() {
    Era.enableDijkstra(false);
    long before = DijkstraIntake.refused(DijkstraIntake.Intake.LOCAL_STATE_QUERY);
    assertArrayEquals(
        HexFormat.of().parseHex("828207" + "6844696a6b73747261" + "820666436f6e776179"),
        dispatcher().answer(PPARAMS_ERA7));
    assertEquals(before + 1, DijkstraIntake.refused(DijkstraIntake.Intake.LOCAL_STATE_QUERY));
  }

  /**
   * (+) With the flag it is served; a Conway-era query is served either way. HC4b: each in its own
   * ledger's era — the era-7 query on a Dijkstra ledger. A Dijkstra query on a Conway ledger is an
   * era mismatch by default (HC4b, OWNER 2026-11-16); this test asked it there before.
   */
  @Test
  void withLeiosADijkstraEraQueryIsServedAndAConwayOneAlways() {
    Era.enableDijkstra(true);
    assertArrayEquals(
        new byte[] {(byte) 0x81, (byte) 0xa0}, dispatcher(Era.DIJKSTRA).answer(PPARAMS_ERA7));
    Era.enableDijkstra(false);
    assertArrayEquals(new byte[] {(byte) 0x81, (byte) 0xa0}, dispatcher().answer(PPARAMS_ERA6));
  }
}
