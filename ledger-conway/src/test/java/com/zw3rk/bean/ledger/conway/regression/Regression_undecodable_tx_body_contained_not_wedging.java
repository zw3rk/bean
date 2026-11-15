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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression: <b>one undecodable transaction must never wedge chain adoption</b>.
 *
 * <p>The magic-164 producer went out of consensus at 21:06:45Z on 2026-09-16 with its tip frozen at
 * slot 853590 and 490+ {@code [reorg] sink apply FAILED at slot 853600} retries. A ranking block at
 * 853600 carried a transaction whose {@code transaction_body} declares the Dijkstra {@code
 * sub_transactions} key (23). bean's DECIDE path understands key 23 ({@code DijkstraTx}); every
 * APPLY path is Conway-only, and {@code ConwayTx.decodeBody} ends its key switch with {@code
 * default -> throw new IllegalStateException("unknown transaction_body key " + key)}.
 *
 * <p>The <b>same</b> payload had already arrived 2 hours earlier inside an Endorser Block and did
 * <em>no</em> harm: {@code LedgerStateTracker.applyTxBody} has a per-transaction catch, so the
 * transaction was dropped, counted in the {@code SigmaFoldCensus}, and forging was quarantined
 * while the node kept following. The ranking-block path had no such catch — {@link
 * ConwayBlockBody#decodeNonSegregated} and {@link ConwayBlockBody#decode} called {@code
 * ConwayTx.decodeBody} bare, so the throw escaped to {@code ReorgCoordinator}, which rolled the
 * chain and every sink back and retried the same block forever.
 *
 * <p>This pins the containment: the block <b>decodes</b>, the poisoned entry stays <b>in place</b>
 * (so the positional {@code invalid_transactions} indices of every later transaction still line
 * up), it is marked {@link ConwayBlockBody.BlockTransaction#decoded() not decoded} with the
 * decoder's own failure retained, and its verbatim {@code bodyBytes} survive — which is what lets
 * the σ fold count it as a σ divergence from the stored exception (it does not re-attempt the
 * body) so leadership stays vetoed.
 *
 * <p>This is containment only. Actually <em>folding</em> sub-transactions is a separate change.
 *
 * <p><b>Owner's ruling, 2026-10-13: a transaction that fails to decode refuses the whole block.</b>
 * What this regression protects is unchanged: a Dijkstra block that carries a {@code
 * sub_transactions} body the Dijkstra decoder reads must be adopted, the entry in place. What
 * changed is who decides. The block decoder now asks the era's decoder ({@link
 * TxLevelProjection#requireEraDecodes}) about a transaction the Conway decoder refuses, and keeps
 * it only on its yes; these tests give it a judge that says yes. With no Dijkstra decoder in the
 * process, and in a Conway block, the same body refuses the block ({@link
 * #withoutADijkstraDecoderTheBlockIsRefused}, {@link #aConwayBlockCarryingTheKeyIsRefused}).
 */
final class Regression_undecodable_tx_body_contained_not_wedging {

  /** A Dijkstra era judge that reads every transaction it is asked about. */
  private static final TxLevelProjection DIJKSTRA_READS_IT =
      new TxLevelProjection() {
        @Override
        public boolean isHierarchy(byte[] rawBody) {
          return false;
        }

        @Override
        public List<TxLevel> levelsOf(byte[] rawBody) {
          throw new UnsupportedOperationException();
        }

        @Override
        public void requireEraDecodes(
            byte[] rawBody, byte[] rawWitnessSet, RuntimeException conwayRefusal) {}
      };

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final byte[] ADDRESS = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);

  /** A Conway-shaped, fully decodable {@code transaction_body} {0: inputs, 1: outputs, 2: fee}. */
  private static byte[] plainBody(int inputTag) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, inputTag))
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(ADDRESS)
        .writeUInt(1)
        .writeUInt(1_000_000)
        .writeUInt(2)
        .writeUInt(170_000)
        .toByteArray();
  }

  /** A {@code sub_transaction_body} {0: inputs, 1: outputs} — a sub-tx carries no fee (key 2). */
  private static byte[] subTransactionBody() {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x44))
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(ADDRESS)
        .writeUInt(1)
        .writeUInt(500_000)
        .toByteArray();
  }

  /**
   * The real shape that wedged slot 853600: a top-level {@code transaction_body} {0: inputs, 1:
   * outputs, 2: fee, 23: sub_transactions} whose key 23 is the {@code
   * nonempty_oset<sub_transaction>} the Dijkstra CDDL defines and Conway's strict body decoder has
   * never heard of. Mirrors {@code DijkstraTestWire.bodyWithSubTransactions} / {@code
   * DijkstraTx.KEY_SUB_TRANSACTIONS}.
   */
  private static byte[] bodyWithSubTransactions() {
    byte[] sub = subTransactionBody();
    byte[] subTx =
        new CborWriter()
            .writeArrayHeader(3) // sub_transaction = [sub_transaction_body, wits, aux/nil]
            .writeEncoded(sub)
            .writeEncoded(emptyWitnessSet())
            .writeNull()
            .toByteArray();
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x33))
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(ADDRESS)
        .writeUInt(1)
        .writeUInt(900_000)
        .writeUInt(2)
        .writeUInt(170_000)
        .writeUInt(23) // sub_transactions — TOP-level Dijkstra only; Conway rejects it
        .writeTag(258)
        .writeArrayHeader(1)
        .writeEncoded(subTx)
        .toByteArray();
  }

  private static byte[] emptyWitnessSet() {
    return new CborWriter().writeMapHeader(0).toByteArray();
  }

  private static byte[] witnessSet(int vkeyTag) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, vkeyTag))
        .writeBytes(filled(64, 0x22))
        .toByteArray();
  }

  private static CborWriter writeTransaction3(CborWriter w, byte[] body, byte[] wits) {
    return w.writeArrayHeader(3).writeEncoded(body).writeEncoded(wits).writeNull();
  }

  private static CborWriter writeBlockTransaction4(
      CborWriter w, byte[] body, byte[] wits, boolean valid) {
    return w.writeArrayHeader(4).writeEncoded(body).writeEncoded(wits).writeNull().writeBool(valid);
  }

  /**
   * The precise proof the RCA asked for: the {@code sub_transactions} body is what throws out of
   * {@code ConwayTx.decodeBody}, so the containment below is guarding against the real cause and
   * not an artificial one.
   */
  @Test
  void conwayBodyDecoderStillRefusesTheSubTransactionsKeyOnItsOwn() {
    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class, () -> ConwayTx.decodeBody(bodyWithSubTransactions()));
    assertTrue(
        refused.getMessage().contains("unknown transaction_body key 23"),
        "the standalone body decoder must keep refusing key 23 — containment is a BLOCK-level"
            + " posture, not a silent acceptance of sub_transactions: "
            + refused.getMessage());
  }

  /**
   * prototype-2026w35 non-segregated body — validity is carried OUT OF BAND, as a set of
   * block-relative indices. This is the positional hazard: the poisoned transaction sits at index 1
   * and {@code invalid_transactions = {2}} marks the one AFTER it, so any containment that drops
   * the entry from the list slides transaction 2 into position 1 and silently hands a later
   * consumer the wrong validity for both.
   */
  @Test
  void w35NonSegregatedBlockWithAnUndecodableTransactionAdoptsWithIndicesIntact() {
    byte[] good0 = plainBody(0x01);
    byte[] poison = bodyWithSubTransactions();
    byte[] good2 = plainBody(0x02);

    CborWriter w = new CborWriter().writeArrayHeader(4);
    w.writeTag(258).writeArrayHeader(1).writeUInt(2); // invalid_transactions = {2}
    w.writeArrayHeader(3);
    writeTransaction3(w, good0, witnessSet(0x11));
    writeTransaction3(w, poison, witnessSet(0x12));
    writeTransaction3(w, good2, witnessSet(0x13));
    w.writeNull().writeNull(); // leios_certificate, peras_certificate

    ConwayBlockBody body =
        ConwayBlockBody.decodeNonSegregated(w.toByteArray(), 9, DIJKSTRA_READS_IT);

    assertEquals(3, body.transactions().size(), "the poisoned entry is KEPT, never dropped");
    assertPositionalValidity(body, poison);
    assertContained(body.transactions().get(1), poison);
  }

  /**
   * prototype-2026w36 non-segregated body — validity is per transaction, read off the trailing
   * bool. The containment must consume that bool for the poisoned transaction too, or every
   * transaction after it is misparsed.
   */
  @Test
  void w36NonSegregatedBlockWithAnUndecodableTransactionAdoptsWithIndicesIntact() {
    byte[] good0 = plainBody(0x01);
    byte[] poison = bodyWithSubTransactions();
    byte[] good2 = plainBody(0x02);

    CborWriter w = new CborWriter().writeArrayHeader(3); // w36: no invalid_transactions field
    w.writeArrayHeader(3);
    writeBlockTransaction4(w, good0, witnessSet(0x11), true);
    writeBlockTransaction4(w, poison, witnessSet(0x12), true);
    writeBlockTransaction4(w, good2, witnessSet(0x13), false);
    w.writeNull().writeNull();

    ConwayBlockBody body =
        ConwayBlockBody.decodeNonSegregated(w.toByteArray(), 9, DIJKSTRA_READS_IT);

    assertEquals(3, body.transactions().size(), "the poisoned entry is KEPT, never dropped");
    assertPositionalValidity(body, poison);
    assertContained(body.transactions().get(1), poison);
  }

  /**
   * The <b>segregated</b> four-segment body of a legacy Dijkstra ranking block (decoder version 12)
   * takes the same posture, and {@code invalid_transactions} there is positional too. The same
   * segments as a Conway block are refused: see {@link #aConwayBlockCarryingTheKeyIsRefused}.
   */
  @Test
  void segregatedBlockWithAnUndecodableTransactionAdoptsWithIndicesIntact() {
    byte[] good0 = plainBody(0x01);
    byte[] poison = bodyWithSubTransactions();
    byte[] good2 = plainBody(0x02);

    byte[] bodies =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(good0)
            .writeEncoded(poison)
            .writeEncoded(good2)
            .toByteArray();
    byte[] witnesses =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(witnessSet(0x11))
            .writeEncoded(witnessSet(0x12))
            .writeEncoded(witnessSet(0x13))
            .toByteArray();
    byte[] auxSet = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] invalid = new CborWriter().writeArrayHeader(1).writeUInt(2).toByteArray();

    List<byte[]> segments = List.of(bodies, witnesses, auxSet, invalid);
    ConwayBlockBody body = ConwayBlockBody.decode(segments, false, 12, DIJKSTRA_READS_IT);

    assertEquals(3, body.transactions().size(), "the poisoned entry is KEPT, never dropped");
    assertPositionalValidity(body, poison);
    assertContained(body.transactions().get(1), poison);
  }

  /**
   * In a Conway block the Conway decoder is the era's decoder, and it refuses body key 23: the
   * block is refused, whatever a Dijkstra judge would say (cardano-ledger {@code a8202cd7f3},
   * {@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:221-222}: {@code
   * (bodies, bodiesAnn) <- withSlice decCBOR}).
   */
  @Test
  void aConwayBlockCarryingTheKeyIsRefused() {
    byte[] bodies =
        new CborWriter().writeArrayHeader(1).writeEncoded(bodyWithSubTransactions()).toByteArray();
    byte[] witnesses =
        new CborWriter().writeArrayHeader(1).writeEncoded(witnessSet(0x12)).toByteArray();
    List<byte[]> segments =
        List.of(
            bodies,
            witnesses,
            new CborWriter().writeMapHeader(0).toByteArray(),
            new CborWriter().writeArrayHeader(0).toByteArray());

    IllegalStateException refused =
        assertThrows(IllegalStateException.class, () -> ConwayBlockBody.decode(segments));
    assertTrue(
        refused.getMessage().contains("unknown transaction_body key 23"), refused.getMessage());
    assertThrows(
        IllegalStateException.class,
        () -> ConwayBlockBody.decode(segments, false, 9, DIJKSTRA_READS_IT),
        "a Dijkstra judge has no say in a Conway block");
  }

  /**
   * A process with no Dijkstra decoder ({@link TxLevelProjection#CONWAY}) cannot read the
   * transaction at all, so the Dijkstra block that carries it is refused with the Conway refusal.
   */
  @Test
  void withoutADijkstraDecoderTheBlockIsRefused() {
    CborWriter w35 = new CborWriter().writeArrayHeader(4).writeNull().writeArrayHeader(1);
    writeTransaction3(w35, bodyWithSubTransactions(), witnessSet(0x12));
    w35.writeNull().writeNull();
    CborWriter w36 = new CborWriter().writeArrayHeader(3).writeArrayHeader(1);
    writeBlockTransaction4(w36, bodyWithSubTransactions(), witnessSet(0x12), true);
    w36.writeNull().writeNull();

    for (byte[] blockBody : List.of(w35.toByteArray(), w36.toByteArray())) {
      IllegalStateException refused =
          assertThrows(
              IllegalStateException.class,
              () -> ConwayBlockBody.decodeNonSegregated(blockBody, 12, TxLevelProjection.CONWAY));
      assertTrue(
          refused.getMessage().contains("unknown transaction_body key 23"), refused.getMessage());
    }
  }

  /**
   * Containment is a FOLLOW-PATH posture and must not leak into the supported projection APIs,
   * whose contract is an exact view of a decoded transaction and whose documented behaviour is to
   * fail closed. {@code LedgerTransactionProjection.projectBlockTransaction} rethrows the decoder's
   * own refusal, so these boundaries behave exactly as they did before containment existed —
   * unchanged type, unchanged message.
   */
  @Test
  void theStrictProjectionBoundaryStillFailsClosed() {
    byte[] poison = bodyWithSubTransactions();
    CborWriter w = new CborWriter().writeArrayHeader(4).writeNull();
    w.writeArrayHeader(1);
    writeTransaction3(w, poison, witnessSet(0x12));
    w.writeNull().writeNull();

    ConwayBlockBody.BlockTransaction bt =
        ConwayBlockBody.decodeNonSegregated(w.toByteArray(), 9, DIJKSTRA_READS_IT)
            .transactions()
            .get(0);
    assertFalse(bt.decoded(), "the follow path kept it as raw parts");

    IllegalStateException refused = assertThrows(IllegalStateException.class, bt::indexingView);
    assertTrue(
        refused.getMessage().contains("unknown transaction_body key 23"),
        "the projection rethrows the decoder's OWN refusal: " + refused.getMessage());
  }

  /** A block of only well-formed transactions is untouched — nothing is marked. */
  @Test
  void wellFormedBlocksAreUnchanged() {
    byte[] good0 = plainBody(0x01);
    byte[] good1 = plainBody(0x02);

    CborWriter w = new CborWriter().writeArrayHeader(4).writeNull();
    w.writeArrayHeader(2);
    writeTransaction3(w, good0, witnessSet(0x11));
    writeTransaction3(w, good1, witnessSet(0x12));
    w.writeNull().writeNull();

    ConwayBlockBody body = ConwayBlockBody.decodeNonSegregated(w.toByteArray());
    assertEquals(2, body.transactions().size());
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      assertTrue(bt.decoded(), "a well-formed transaction is decoded");
      assertNull(bt.decodeFailure(), "a well-formed transaction carries no failure");
      assertEquals(170_000, bt.tx().fee(), "and is decoded exactly as before");
    }
  }

  /**
   * The indices line up: positions 0 and 2 are the well-formed transactions with their own validity
   * flags, and position 1 is the poisoned one. Dropping the entry would put {@code good2} — whose
   * validity flag is {@code false} — at position 1.
   */
  private static void assertPositionalValidity(ConwayBlockBody body, byte[] poison) {
    List<ConwayBlockBody.BlockTransaction> txs = body.transactions();

    assertTrue(txs.get(0).decoded(), "transaction 0 decodes");
    assertTrue(txs.get(0).valid(), "transaction 0 is not in invalid_transactions");
    assertEquals(170_000, txs.get(0).tx().fee(), "transaction 0 decoded normally");

    assertArrayEquals(poison, txs.get(1).bodyBytes(), "the poisoned entry holds position 1");
    assertTrue(txs.get(1).valid(), "transaction 1 is not in invalid_transactions either");

    assertTrue(txs.get(2).decoded(), "transaction 2 decodes");
    assertFalse(
        txs.get(2).valid(),
        "transaction 2 IS the phase-2-invalid one — the positional index must still find it here,"
            + " not at position 1");
    assertEquals(170_000, txs.get(2).tx().fee(), "transaction 2 decoded normally");
  }

  /** The poisoned entry is marked, keeps its verbatim bytes, and carries a usable identity. */
  private static void assertContained(ConwayBlockBody.BlockTransaction bt, byte[] poison) {
    assertFalse(bt.decoded(), "the sub_transactions body is marked undecodable");
    assertNotNull(bt.decodeFailure(), "the decoder's own failure is retained, not flattened");
    assertTrue(
        bt.decodeFailure().getMessage().contains("unknown transaction_body key 23"),
        "the retained failure names the cause: " + bt.decodeFailure().getMessage());

    assertArrayEquals(
        poison, bt.bodyBytes(), "the verbatim body survives, so the σ fold can retry");
    assertNotNull(bt.tx(), "tx() is never null — a missed consumer must degrade, not NPE");
    assertArrayEquals(
        ConwayTx.txId(poison),
        bt.tx().txId(),
        "the canonical transaction id is still exact (mempool pruning matches on it)");
    assertTrue(bt.tx().inputs().isEmpty(), "the placeholder spends nothing");
    assertTrue(bt.tx().outputs().isEmpty(), "and creates nothing");
    assertEquals(0L, bt.tx().fee(), "and claims no fee");
    assertNotNull(bt.witnessSet(), "witnessSet() is never null either");
  }
}
