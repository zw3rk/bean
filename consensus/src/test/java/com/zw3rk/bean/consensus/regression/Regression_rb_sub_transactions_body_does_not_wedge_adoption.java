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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.UtxoBlockDiff;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.SigmaFoldCensus;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression: the <b>whole</b> magic-164 wedge of 2026-09-16, end to end, with the payload that
 * caused it.
 *
 * <p>At 21:06:45Z the producer met a ranking block at slot 853600 carrying a {@code
 * transaction_body} that declares the Dijkstra {@code sub_transactions} key (23). bean's DECIDE
 * path understands key 23 ({@code DijkstraTx}); its APPLY path is Conway-only and {@code
 * ConwayTx.decodeBody} ends its key switch with {@code default -> throw}. That throw escaped
 * {@code ConwayBlockBody} into {@code ReorgCoordinator}, which rolled the chain and every sink back
 * to the parent and refetched the same block — 490+ times, tip frozen at 853590, out of consensus.
 *
 * <p>The identical payload had arrived two hours earlier inside an Endorser Block and cost nothing,
 * because {@code LedgerStateTracker.applyTxBody} has a per-transaction catch. This pins the ranking
 * block path at the same posture, and pins the three things that make it containment rather than
 * silent acceptance:
 *
 * <ol>
 *   <li>the block <b>adopts</b> — the follow keeps up with the network;
 *   <li>the σ fold <b>counts</b> the transaction, so {@code sigmaDependentStateReady()} is false
 *       and {@code ProducerWiring.composeSigmaReadiness} vetoes leadership (σ really is wrong — see
 *       {@code ProducerWiringTest.dirtySigmaBlocksForgingWhileCleanStateCallsTheExistingGate});
 *   <li>every <b>other</b> transaction in the block still folds, in the right order, into both the
 *       stake state and the UTxO sink.
 * </ol>
 */
final class Regression_rb_sub_transactions_body_does_not_wedge_adoption {

  /**
   * A Dijkstra era judge that reads every transaction it is asked about and claims no hierarchy:
   * the stand-in for a Dijkstra decoder that reads the {@code sub_transactions} body while bean's
   * fold cannot hold it. Since the owner's ruling of 2026-10-13 a ranking block is adopted with
   * such a transaction only on the era decoder's yes ({@code ConwayBlockBody#pair}); with no
   * Dijkstra decoder the block is refused ({@link #withoutADijkstraDecoderTheBlockIsRefused}).
   */
  private static final TxLevelProjection DIJKSTRA_READS_IT =
      new TxLevelProjection() {
        @Override
        public boolean isHierarchy(byte[] rawBody) {
          return false;
        }

        @Override
        public List<TxLevel> levelsOf(byte[] rawBody) {
          return TxLevelProjection.CONWAY.levelsOf(rawBody);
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

  /** transaction_body { 0: inputs, 1: [], 2: 0, 4: certificates [ (2, [0, staker], poolId) ] }. */
  private static byte[] delegationBody(byte[] staker, byte[] poolId) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(2) // stake_delegation
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(staker)
        .writeBytes(poolId)
        .toByteArray();
  }

  /** transaction_body { 0: [ (inputTxId, 0) ], 1: [ one output ], 2: fee }. */
  private static byte[] spendBody(byte[] inputTxId) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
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

  /**
   * The payload from slot 853600: a top-level {@code transaction_body} whose key 23 is the Dijkstra
   * {@code nonempty_oset<sub_transaction>}. Mirrors {@code
   * DijkstraTestWire.bodyWithSubTransactions} / {@code DijkstraTx.KEY_SUB_TRANSACTIONS}; Conway's
   * strict body decoder has never heard of it.
   */
  private static byte[] subTransactionsBody() {
    byte[] subBody =
        new CborWriter()
            .writeMapHeader(2) // sub_transaction_body carries NO fee (key 2)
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
    byte[] subTx =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(subBody)
            .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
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
        .writeUInt(23) // sub_transactions
        .writeTag(258)
        .writeArrayHeader(1)
        .writeEncoded(subTx)
        .toByteArray();
  }

  private static byte[] dijkstraBlock(long slot, byte[] issuerVkey, byte[]... txBodies) {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(1) // 0 block_number
            .writeUInt(slot) // 1 slot
            .writeNull() // 2 prev_hash
            .writeBytes(issuerVkey) // 3 issuer_vkey
            .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
            .writeArrayHeader(2)
            .writeBytes(filled(64, 0x33)) // 5 vrf_cert
            .writeBytes(filled(80, 0x44))
            .writeUInt(0) // 6 block_body_size
            .writeBytes(filled(32, 0x00)) // 7 block_body_hash
            .writeArrayHeader(4)
            .writeBytes(filled(32, 0x55))
            .writeUInt(0) // 8 operational_cert
            .writeUInt(0)
            .writeBytes(filled(64, 0x66))
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0) // 9 protocol_version
            .writeBytes(filled(448, 0x77)) // body_signature (kes)
            .toByteArray();
    CborWriter txSeg = new CborWriter().writeArrayHeader(txBodies.length);
    for (byte[] b : txBodies) {
      txSeg.writeEncoded(b);
    }
    // transaction_witness_sets: one empty witness set per body (b == w, D-BVEC).
    CborWriter witSeg = new CborWriter().writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      witSeg.writeMapHeader(0);
    }
    byte[] emptyArray = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8) // Dijkstra cardanoBlock union arm
        .writeArrayHeader(7)
        .writeEncoded(header)
        .writeEncoded(txSeg.toByteArray()) // 0 transaction_bodies
        .writeEncoded(witSeg.toByteArray()) // 1 transaction_witness_sets
        .writeEncoded(emptyMap) // 2 auxiliary_data_set
        .writeEncoded(emptyArray) // 3 invalid_transactions
        .writeNull() // 4 leios_cert
        .writeNull() // 5 peras_cert
        .toByteArray();
  }

  /**
   * (−→+) The wedge itself. Before containment this call threw {@code IllegalStateException:
   * unknown transaction_body key 23} out of {@code ConwayBlockBody}, {@code applyDecodedBlock}
   * rolled the frame back and rethrew, and the reorg coordinator retried for ever. It must now
   * ADOPT — and must say, permanently and countably, that σ is short one transaction.
   */
  @Test
  void aRankingBlockCarryingSubTransactionsAdoptsAndQuarantinesForging() {
    byte[] staker = filled(28, 0xB1);
    byte[] poolId = filled(28, 0xAA);
    LedgerStateTracker t = new LedgerStateTracker();
    t.setTxLevelProjection(DIJKSTRA_READS_IT);
    assertTrue(t.sigmaDependentStateReady(), "a fresh tracker may drive leadership");

    t.applyBlock(
        new LedgerPoint(853_600L, filled(32, 0xD0)),
        dijkstraBlock(
            853_600L,
            filled(32, 0xC0),
            delegationBody(staker, poolId),
            subTransactionsBody(),
            spendBody(filled(32, 0x01))));

    assertEquals(
        Optional.of(853_600L),
        t.trackerPoint().map(LedgerPoint::slot),
        "the block must ADOPT — the tip must not freeze at its parent");

    SigmaFoldCensus census = t.sigmaFoldCensus();
    assertEquals(1, census.total(), "exactly the one transaction bean cannot read is counted");
    assertEquals(1, census.dropped(), "the refusal happened during decode — nothing was mutated");
    assertEquals(0, census.partial(), "so σ is exact-minus-this-body, not internally inconsistent");
    assertTrue(census.lastReason().startsWith("RB tx"), census.lastReason());
    assertTrue(census.lastReason().contains("key 23"), census.lastReason());

    assertFalse(
        t.sigmaDependentStateReady(),
        "σ is missing a transaction the network applied, so leadership MUST stay vetoed —"
            + " forging on a wrong σ is far worse than the wedge this fix removes");
    assertNull(census.alarmLine() == null ? "missing" : null, "the status loop must alarm");

    assertEquals(
        Optional.of(HexFormat.of().formatHex(poolId)),
        t.ledgerState().delegatedPool(Credential.keyHash(staker)),
        "the transaction BEFORE the poisoned one still folded");
  }

  /**
   * The UTxO sink takes the same all-or-nothing posture as the σ fold: the contained transaction
   * moves nothing, and the transactions around it are unaffected. Keeping the two halves telling
   * the same story is what stops this becoming the #159 drift class on top of the divergence
   * already counted.
   */
  @Test
  void theUtxoDiffSkipsTheContainedTransactionAndKeepsTheRest() {
    byte[] spentInput = filled(32, 0x01);
    byte[] poison = subTransactionsBody();
    byte[] spend = spendBody(spentInput);

    ConwayBlockBody body =
        ConwayShapedBody.of(
            BlockView.decode(dijkstraBlock(853_600L, filled(32, 0xC0), poison, spend)),
            false,
            DIJKSTRA_READS_IT);
    assertEquals(2, body.transactions().size(), "both entries survive the decode");
    assertFalse(body.transactions().get(0).decoded(), "the sub_transactions body is contained");
    assertTrue(body.transactions().get(1).decoded(), "its neighbour is untouched");

    Map<UtxoKey, UtxoLookup> diff = UtxoBlockDiff.of(body);

    assertEquals(
        UtxoLookup.TOMBSTONE,
        diff.get(new UtxoKey(spentInput, 0)),
        "the well-formed transaction still spends its input");
    assertTrue(
        diff.get(new UtxoKey(ConwayTx.txId(spend), 0)) instanceof UtxoLookup.Present,
        "…and still creates its output");

    assertNull(
        diff.get(new UtxoKey(filled(32, 0x33), 0)),
        "the contained transaction spends nothing — its input is NOT tombstoned");
    assertNull(
        diff.get(new UtxoKey(ConwayTx.txId(poison), 0)),
        "…and creates nothing: half-applying it (its raw outputs are readable without a decode)"
            + " would drift this sink away from σ, which drops the transaction whole");
  }

  /**
   * The other half of the ruling: with no Dijkstra decoder in the process nothing reads the
   * transaction, so the ranking block is refused and the tracker stays at its parent, with a clean
   * census. A block body is decoded whole upstream (cardano-ledger {@code a8202cd7f3}, {@code
   * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:221-222}; Dijkstra {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:198-201}).
   */
  @Test
  void withoutADijkstraDecoderTheBlockIsRefused() {
    LedgerStateTracker t = new LedgerStateTracker();
    t.setTxLevelProjection(TxLevelProjection.CONWAY);

    IllegalStateException refused =
        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalStateException.class,
            () ->
                t.applyBlock(
                    new LedgerPoint(853_600L, filled(32, 0xD0)),
                    dijkstraBlock(853_600L, filled(32, 0xC0), subTransactionsBody())));

    assertTrue(refused.getMessage().contains("key 23"), refused.getMessage());
    assertTrue(t.trackerPoint().isEmpty(), "a refused block is not adopted");
    assertEquals(0, t.sigmaFoldCensus().total(), "nothing was folded, so nothing is counted");
    assertTrue(t.sigmaDependentStateReady(), "σ is exact at the parent");
  }
}
