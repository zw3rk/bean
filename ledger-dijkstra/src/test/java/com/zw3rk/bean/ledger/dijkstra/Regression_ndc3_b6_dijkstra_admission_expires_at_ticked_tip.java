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
package com.zw3rk.bean.ledger.dijkstra;

import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.payCred;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.subTransactionBody;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.tx3;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.vkey;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.vkeyWitnessSet;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxAdmissionSeam;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * NDC-B6, Dijkstra arm. A vote on an expired governance action is judged at the epoch of {@code
 * succ (ledgerTipSlot)} (ouroboros-consensus {@code release-ouroboros-consensus-4.2.0.0}, {@code
 * Mempool/Impl/Common.hs:326-338}; GOV reads that ticked state's epoch, {@code Rules/Ledger.hs:
 * 428-431} of cardano-ledger {@code a8202cd7f3}), never at the wall clock. The Conway mempool
 * validator moved there first; the Dijkstra admission seam still installed the validity-interval
 * slot {@code max(tip, wall clock)}, so on a Dijkstra tip a vote was judged one wall-clock epoch
 * late. The seam now takes {@link TxAdmissionSeam.Phase1Context#admissionExpirySlot()}.
 *
 * <p>The slot map is {@code epoch = slot / 100}; the action expires after epoch 1.
 */
final class Regression_ndc3_b6_dijkstra_admission_expires_at_ticked_tip {

  private static final ProtocolParams PP =
      new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 2, 0, 0);

  private static final byte[] PARENT_IN = filled(32, 0xA1);
  private static final byte[] SUB_IN = filled(32, 0xB2);
  private static final byte[] ADDRESS = address();
  private static final long COIN = 2_000_000;
  private static final byte[] TABLED_TX = filled(32, 0x70);
  private static final Governance.GovActionId ACTION = new Governance.GovActionId(TABLED_TX, 0);

  /** Slots 100..199 are epoch 1; the wall clock sits in epoch 2 and the tip in epoch 1. */
  private static final long TIP_IN_EPOCH_ONE = 180;

  private static final long WALL_CLOCK_IN_EPOCH_TWO = 260;
  private static final long LAST_SLOT_OF_EPOCH_ONE = 199;
  private static final long LAGGING_WALL_CLOCK = 150;

  private static GovState gov() {
    Governance.ProposalProcedure info =
        new Governance.ProposalProcedure(0, account(), new Governance.GovAction.InfoAction());
    return GovState.restore(
        Map.of(ACTION, info),
        Map.of(),
        Map.of(ACTION, new GovState.ProposalMeta(0, 1, new byte[0])));
  }

  private static byte[] account() {
    byte[] a = filled(29, 0x60);
    a[0] = (byte) 0xE0;
    return a;
  }

  private static byte[] address() {
    byte[] a = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11);
    a[0] = 0x60;
    return a;
  }

  /** Runs the seam's phase 1 with validity-interval slot {@code slot} and the given expiry slot. */
  private static TxAdmissionSeam.Phase1Outcome judge(long slot, long expirySlot) {
    DijkstraTxAdmission seam = DijkstraTxAdmission.of(LeiosPrototype.W42);
    Mempool.Tx tx = seam.decode(standalone(), 12).orElseThrow();
    Map<Transaction.Input, UtxoEntry> working = new HashMap<>();
    working.put(
        new Transaction.Input(PARENT_IN, 0), new UtxoEntry(COIN, payCred(), MultiAsset.EMPTY));
    working.put(new Transaction.Input(SUB_IN, 0), new UtxoEntry(COIN, payCred(), MultiAsset.EMPTY));
    TxAdmissionSeam.Phase1Context ctx =
        new TxAdmissionSeam.Phase1Context(
            s -> s / 100, null, null, null, null, null, true, false, null, expirySlot);
    return seam.validatePhase1(
        tx, working, PP, 0, slot, null, null, null, false, gov(), true, null, null, true, ctx);
  }

  /**
   * (+) The tip is in epoch 1, the wall clock in epoch 2: succ tip is epoch 1, so it is admitted.
   */
  @Test
  void aVoteIsAdmittedWhileTheTickedTipSlotIsStillInTheLastEpochDespiteTheWallClock() {
    TxAdmissionSeam.Phase1Outcome outcome = judge(WALL_CLOCK_IN_EPOCH_TWO, TIP_IN_EPOCH_ONE + 1);
    assertTrue(outcome.valid(), String.valueOf(outcome.reason()));
  }

  /** (-) succ tip opens epoch 2: refused even though the wall clock still lags in epoch 1. */
  @Test
  void aVoteIsRefusedWhenTheTickedTipSlotOpensTheNextEpochDespiteTheLaggingWallClock() {
    TxAdmissionSeam.Phase1Outcome outcome = judge(LAGGING_WALL_CLOCK, LAST_SLOT_OF_EPOCH_ONE + 1);
    assertEquals(false, outcome.valid());
    assertNotNull(outcome.structured(), outcome.reason());
    assertInstanceOf(ConwayApplyTxErr.VotingOnExpiredActions.class, outcome.structured());
  }

  /** (+) No tip known (negative expiry slot): expiry is unjudged, never guessed from the clock. */
  @Test
  void aNegativeExpirySlotLeavesExpiryUnjudged() {
    TxAdmissionSeam.Phase1Outcome outcome = judge(WALL_CLOCK_IN_EPOCH_TWO, -1);
    assertTrue(outcome.valid(), String.valueOf(outcome.reason()));
  }

  /** (-) A caller that supplies no expiry slot keeps the validity-interval slot (compatibility). */
  @Test
  void anUnsetExpirySlotFallsBackToTheValidityIntervalSlot() {
    TxAdmissionSeam.Phase1Outcome outcome =
        judge(WALL_CLOCK_IN_EPOCH_TWO, TxAdmissionSeam.Phase1Context.UNSET_EXPIRY_SLOT);
    assertEquals(false, outcome.valid());
    assertInstanceOf(ConwayApplyTxErr.VotingOnExpiredActions.class, outcome.structured());
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static byte[] standalone() {
    byte[] sub = wrap(subTransactionBody(SUB_IN, 0, ADDRESS, COIN));
    return wrap(parentBody(List.of(sub)));
  }

  private static byte[] wrap(byte[] rawBody) {
    return tx3(rawBody, vkeyWitnessSet(vkey(), Blake2b.hash256(rawBody)));
  }

  /** Parent {0: in, 1: out, 2: fee 0, 19: DRep vote YES on ACTION, 23: sub_transactions}. */
  private static byte[] parentBody(List<byte[]> subs) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(5)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(PARENT_IN)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(ADDRESS)
            .writeUInt(1)
            .writeUInt(COIN)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(19)
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeBytes(Blake2b.hash224(vkey()))
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeBytes(TABLED_TX)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeNull()
            .writeUInt(23)
            .writeTag(258)
            .writeArrayHeader(subs.size());
    for (byte[] sub : subs) {
      w.writeEncoded(sub);
    }
    return w.toByteArray();
  }
}
