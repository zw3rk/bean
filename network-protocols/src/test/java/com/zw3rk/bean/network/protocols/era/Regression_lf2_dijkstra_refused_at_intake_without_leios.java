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
package com.zw3rk.bean.network.protocols.era;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/**
 * LF2, step 7 (gate G2 of the Leios flag), as released by cardano-node 12.0.0: a peer's Dijkstra
 * header, block and transaction are admitted where they enter in every process — {@code #6822}
 * advertises PV12 without {@code ExperimentalHardForksEnabled}, so there is no flagless refusal
 * left to name or count. (Originally: a process without {@code --leios} refused each by name,
 * counted it and logged once per block hash; the counter still exists and stays at zero.)
 *
 * <p>The rule: a node whose ledger is in Conway refuses a header, block or transaction of another
 * era — ouroboros-consensus {@code release-ouroboros-consensus-3.0.1.0} {@code
 * Ouroboros/Consensus/HardFork/Combinator/Ledger.hs:336-354} ({@code HardForkEnvelopeErrWrongEra}),
 * {@code :246-258} ({@code HardForkLedgerErrorWrongEra}), {@code Protocol.hs:288-311}, {@code
 * Mempool.hs:61-66, 450-457}; and without {@code ExperimentalHardForksEnabled} the ledger never
 * leaves Conway, whose window ends at major 11 in both ledger trees (cardano-ledger {@code
 * a8202cd7f3} {@code
 * libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:127-141}; {@code
 * cardano-ledger-conway-1.22.1.0} {@code :126-140}).
 */
final class Regression_lf2_dijkstra_refused_at_intake_without_leios {

  // ----- hand-built inputs -------------------------------------------------------------------

  private static byte[] bstr(int n, int seed) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (i + seed);
    }
    return new CborWriter().writeBytes(a).toByteArray();
  }

  private static byte[] uint(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }

  private static byte[] arrayOf(byte[]... items) {
    CborWriter w = new CborWriter().writeArrayHeader(items.length);
    for (byte[] i : items) {
      w.writeEncoded(i);
    }
    return w.toByteArray();
  }

  /** A 10-field Praos {@code [header_body, body_signature]}; {@code slot} varies the hash. */
  private static byte[] header(long slot, int major) {
    byte[] body =
        arrayOf(
            uint(1),
            uint(slot),
            bstr(32, 1),
            bstr(32, 2),
            bstr(32, 3),
            arrayOf(bstr(64, 4), bstr(80, 5)),
            uint(4),
            bstr(32, 6),
            arrayOf(bstr(32, 7), uint(0), uint(0), bstr(64, 8)),
            arrayOf(uint(major), uint(0)));
    return arrayOf(body, bstr(448, 9));
  }

  /** The ChainSync {@code ns8} form, {@code [eraIndex, #6.24(header)]}. */
  private static byte[] ns8(int eraIndex, byte[] header) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(eraIndex)
        .writeCborInCbor(header)
        .toByteArray();
  }

  /** A Dijkstra block in the CIP-176 shape: {@code [8, [header, block_body]]}. */
  private static byte[] dijkstraBlock(byte[] header) {
    byte[] blockBody = arrayOf(new byte[] {(byte) 0x80}, new byte[] {(byte) 0xf6});
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.DIJKSTRA_BLOCK)
        .writeEncoded(arrayOf(header, blockBody))
        .toByteArray();
  }

  /** A Conway block: {@code [7, [header, bodies, witness sets, aux map, invalid]]}. */
  private static byte[] conwayBlock(byte[] header) {
    byte[] empty = {(byte) 0x80};
    byte[] emptyMap = {(byte) 0xa0};
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeEncoded(arrayOf(header, empty, empty, emptyMap, empty))
        .toByteArray();
  }

  private static TxSubmission2Message decodeTxSubmission(byte[] wire) {
    return TxSubmission2.decode(new CborReader(MemorySegment.ofArray(wire)));
  }

  private static byte[] replyTxs(int era) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(3)
        .beginIndefiniteArray()
        .writeArrayHeader(2)
        .writeUInt(era)
        .writeCborInCbor(new byte[] {(byte) 0x83, 0x01, 0x02, 0x03})
        .writeBreak()
        .toByteArray();
  }

  private static byte[] replyTxIds(int era) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1)
        .beginIndefiniteArray()
        .writeArrayHeader(2)
        .writeArrayHeader(2)
        .writeUInt(era)
        .writeBytes(new byte[32])
        .writeUInt(100)
        .writeBreak()
        .toByteArray();
  }

  // ----- header --------------------------------------------------------------------------------

  /** (+) A peer's Dijkstra header decodes, flag or none; nothing is refused or counted. */
  @Test
  void aDijkstraHeaderIsAdmittedAndDecodes() {
    byte[] hdr = header(5001, 12);
    long before = DijkstraIntake.refused(DijkstraIntake.Intake.HEADER);
    assertTrue(BlockHeader.decode(ns8(7, hdr)).isDijkstra());
    assertTrue(BlockHeader.decode(ns8(7, hdr)).isDijkstra(), "again, still admitted");
    assertEquals(before, DijkstraIntake.refused(DijkstraIntake.Intake.HEADER));
    assertTrue(BlockHeader.tryDecode(ns8(7, hdr)).isPresent());
  }

  /** (+) A Conway header decodes either way, as before. */
  @Test
  void aConwayHeaderAlwaysDecodes() {
    BlockHeader conway = BlockHeader.decode(ns8(6, header(5003, 10)));
    assertTrue(conway.isConway());
    assertTrue(BlockHeader.tryDecode(ns8(6, header(5003, 10))).isPresent());
  }

  // ----- block ---------------------------------------------------------------------------------

  /** (+) A fetched Dijkstra block (arm 8) decodes, flag or none; nothing is counted. */
  @Test
  void aDijkstraBlockIsAdmittedAndDecodes() {
    byte[] hdr = header(6001, 12);
    long before = DijkstraIntake.refused(DijkstraIntake.Intake.BLOCK);
    assertEquals(BlockView.DIJKSTRA_BLOCK, BlockView.decode(dijkstraBlock(hdr)).eraIndex());
    assertEquals(before, DijkstraIntake.refused(DijkstraIntake.Intake.BLOCK));
  }

  /** (+) A Conway block decodes either way, as before. */
  @Test
  void aConwayBlockAlwaysDecodes() {
    assertEquals(
        BlockView.CONWAY_BLOCK, BlockView.decode(conwayBlock(header(6003, 10))).eraIndex());
  }

  // ----- peer transactions ---------------------------------------------------------------------

  /** (+) A peer's Dijkstra transaction and id decode, flag or none; nothing is counted. */
  @Test
  void aPeersDijkstraTransactionIsAdmitted() {
    long before = DijkstraIntake.refused(DijkstraIntake.Intake.PEER_TX);
    assertEquals(
        java.util.List.of(TxSubmission2.DIJKSTRA_ERA),
        ((TxSubmission2Message.ReplyTxs) decodeTxSubmission(replyTxs(TxSubmission2.DIJKSTRA_ERA)))
            .eras());
    assertEquals(
        1,
        ((TxSubmission2Message.ReplyTxIds)
                decodeTxSubmission(replyTxIds(TxSubmission2.DIJKSTRA_ERA)))
            .txIds()
            .size());
    assertEquals(before, DijkstraIntake.refused(DijkstraIntake.Intake.PEER_TX));
  }

  /** (+) The Conway arm decodes either way, as before. */
  @Test
  void aPeersConwayTransactionAlwaysDecodes() {
    assertEquals(
        java.util.List.of(TxSubmission2.CONWAY_ERA),
        ((TxSubmission2Message.ReplyTxs) decodeTxSubmission(replyTxs(TxSubmission2.CONWAY_ERA)))
            .eras());
    assertEquals(
        1,
        ((TxSubmission2Message.ReplyTxIds) decodeTxSubmission(replyTxIds(TxSubmission2.CONWAY_ERA)))
            .txIds()
            .size());
  }

  // ----- the counter -------------------------------------------------------------------------

  /** The refusals are exported as one counter family, one series per intake. */
  @Test
  void theCounterIsExportedPerIntake() {
    String text = DijkstraIntake.prometheus();
    assertTrue(text.contains("# TYPE bean_dijkstra_intake_refused_total counter"), text);
    for (DijkstraIntake.Intake i : DijkstraIntake.Intake.values()) {
      assertTrue(
          text.contains("bean_dijkstra_intake_refused_total{intake=\"" + i.label() + "\"} "), text);
    }
  }
}
