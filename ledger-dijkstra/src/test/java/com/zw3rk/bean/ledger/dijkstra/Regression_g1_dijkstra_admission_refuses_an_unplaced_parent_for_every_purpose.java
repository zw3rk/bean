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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovStateChecks;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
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
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * G1 follow-up (owner flip, 2026-11-14), the Dijkstra admission seam: a proposal of any purpose
 * whose parent the parent rule cannot place (no enacted roots, the parent neither tabled nor
 * proposed earlier in the transaction) was admitted; upstream refuses a dangling parent with {@code
 * InvalidPrevGovActionId} (cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Gov.hs:564-566}).
 * The seam runs the Conway rule, so it now refuses it too.
 */
final class Regression_g1_dijkstra_admission_refuses_an_unplaced_parent_for_every_purpose {

  private static final ProtocolParams PP =
      new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 2, 0, 0);

  private static final byte[] PARENT_IN = filled(32, 0xA1);
  private static final byte[] SUB_IN = filled(32, 0xB2);
  private static final byte[] ADDRESS = address();
  private static final long COIN = 2_000_000;

  private static final Governance.GovActionId DANGLING =
      new Governance.GovActionId(filled(32, 0x73), 0);

  private static final LedgerValidator.EnactedGovView GENESIS_ROOTS =
      new LedgerValidator.EnactedGovView(GovStateChecks.PrevRoots.GENESIS, null);

  /** The wire tags of the four purposes this test covers (the hard fork has its own test). */
  private static final List<Integer> PURPOSES = List.of(0, 3, 4, 5);

  /** (−) No roots: a dangling parent, and no parent, are refused for every purpose. */
  @Test
  void withoutTheRootsAnUnplacedParentIsRefused() {
    for (int tag : PURPOSES) {
      assertFalse(judge(tag, Optional.of(DANGLING), null).valid(), "dangling, action " + tag);
      assertFalse(judge(tag, Optional.empty(), null).valid(), "no parent, action " + tag);
    }
  }

  /** (−) With the roots the parent rule refuses a dangling parent. */
  @Test
  void withTheRootsADanglingParentIsRefused() {
    for (int tag : PURPOSES) {
      assertFalse(judge(tag, Optional.of(DANGLING), GENESIS_ROOTS).valid(), "action " + tag);
    }
  }

  /** (+) With the roots, a proposal from the genesis root is admitted. */
  @Test
  void withTheRootsAProposalFromTheRootIsAdmitted() {
    for (int tag : PURPOSES) {
      TxAdmissionSeam.Phase1Outcome outcome = judge(tag, Optional.empty(), GENESIS_ROOTS);
      assertTrue(outcome.valid(), "action " + tag + ": " + outcome.reason());
    }
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static TxAdmissionSeam.Phase1Outcome judge(
      int actionTag,
      Optional<Governance.GovActionId> previous,
      LedgerValidator.EnactedGovView view) {
    DijkstraTxAdmission seam = DijkstraTxAdmission.of(LeiosPrototype.W42);
    Mempool.Tx tx = seam.decode(standalone(actionTag, previous), 12).orElseThrow();
    Map<Transaction.Input, UtxoEntry> working = new HashMap<>();
    working.put(
        new Transaction.Input(PARENT_IN, 0), new UtxoEntry(COIN, payCred(), MultiAsset.EMPTY));
    working.put(new Transaction.Input(SUB_IN, 0), new UtxoEntry(COIN, payCred(), MultiAsset.EMPTY));
    TxAdmissionSeam.Phase1Context ctx =
        new TxAdmissionSeam.Phase1Context(
            s -> s / 100, null, null, null, null, null, true, false, view, -1);
    return seam.validatePhase1(
        tx,
        working,
        PP,
        0,
        150,
        null,
        null,
        null,
        false,
        GovState.EMPTY,
        true,
        null,
        null,
        true,
        ctx);
  }

  private static byte[] address() {
    byte[] a = filled(29, 0x11);
    a[0] = 0x60;
    return a;
  }

  private static byte[] rewardAccount() {
    byte[] a = filled(29, 0x60);
    a[0] = (byte) 0xE0;
    return a;
  }

  private static byte[] standalone(int actionTag, Optional<Governance.GovActionId> previous) {
    byte[] sub = wrap(subTransactionBody(SUB_IN, 0, ADDRESS, COIN));
    return wrap(parentBody(List.of(sub), actionTag, previous));
  }

  private static byte[] wrap(byte[] rawBody) {
    return tx3(rawBody, vkeyWitnessSet(vkey(), Blake2b.hash256(rawBody)));
  }

  private static void writePrevious(CborWriter w, Optional<Governance.GovActionId> previous) {
    if (previous.isPresent()) {
      w.writeArrayHeader(2).writeBytes(previous.get().txId()).writeUInt(previous.get().index());
    } else {
      w.writeNull();
    }
  }

  /** The gov action of wire tag {@code tag} chained on {@code previous}. */
  private static void writeAction(
      CborWriter w, int tag, Optional<Governance.GovActionId> previous) {
    switch (tag) {
      case 0 -> { // parameter_change: [0, prev, {2: 1000}, policy]
        w.writeArrayHeader(4).writeUInt(0);
        writePrevious(w, previous);
        w.writeMapHeader(1).writeUInt(2).writeUInt(1000).writeNull();
      }
      case 3 -> { // no_confidence: [3, prev]
        w.writeArrayHeader(2).writeUInt(3);
        writePrevious(w, previous);
      }
      case 4 -> { // update_committee: [4, prev, removed, added, quorum]
        w.writeArrayHeader(5).writeUInt(4);
        writePrevious(w, previous);
        w.writeArrayHeader(0).writeMapHeader(0).writeTag(30).writeArrayHeader(2);
        w.writeUInt(1).writeUInt(2);
      }
      case 5 -> { // new_constitution: [5, prev, [anchor, script_hash / nil]]
        w.writeArrayHeader(3).writeUInt(5);
        writePrevious(w, previous);
        w.writeArrayHeader(2)
            .writeArrayHeader(2)
            .writeText("https://example.invalid/c")
            .writeBytes(filled(32, 0x0C))
            .writeNull();
      }
      default -> throw new IllegalArgumentException("action " + tag);
    }
  }

  /** Parent {0: in, 1: out, 2: fee 0, 20: one proposal, 23: sub_transactions}. */
  private static byte[] parentBody(
      List<byte[]> subs, int actionTag, Optional<Governance.GovActionId> previous) {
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
            .writeUInt(20)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(0) // deposit
            .writeBytes(rewardAccount());
    writeAction(w, actionTag, previous);
    w.writeArrayHeader(2) // anchor
        .writeText("https://example.invalid/p")
        .writeBytes(filled(32, 0x0A))
        .writeUInt(23)
        .writeTag(258)
        .writeArrayHeader(subs.size());
    for (byte[] sub : subs) {
      w.writeEncoded(sub);
    }
    return w.toByteArray();
  }
}
