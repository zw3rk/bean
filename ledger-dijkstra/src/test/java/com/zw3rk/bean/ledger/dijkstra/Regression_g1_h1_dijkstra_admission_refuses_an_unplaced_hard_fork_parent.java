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
 * G1 follow-up H1 on the Dijkstra admission seam (a from-genesis magic-164 producer). The seam
 * carries the mempool's hard-fork base and enacted view ({@code DijkstraTxAdmission}'s phase-1
 * context). With a known base and no enacted roots, a {@code HardForkInitiation} whose parent is
 * neither the enacted root nor tabled was admitted: this rule named no version and the parent rule
 * cannot run without roots. Upstream refuses it as {@code InvalidPrevGovActionId} (cardano-ledger
 * {@code a8202cd7f3}, {@code Conway/Rules/Gov.hs:564-566}).
 */
final class Regression_g1_h1_dijkstra_admission_refuses_an_unplaced_hard_fork_parent {

  private static final ProtocolParams PP =
      new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 2, 0, 0);

  private static final byte[] PARENT_IN = filled(32, 0xA1);
  private static final byte[] SUB_IN = filled(32, 0xB2);
  private static final byte[] ADDRESS = address();
  private static final long COIN = 2_000_000;

  private static final Governance.GovActionId ROOT =
      new Governance.GovActionId(filled(32, 0x71), 0);
  private static final Governance.GovActionId DANGLING =
      new Governance.GovActionId(filled(32, 0x72), 0);
  private static final LedgerValidator.HardForkBase BASE =
      new LedgerValidator.HardForkBase(new Governance.ProtocolVersion(12, 0), Optional.of(ROOT));

  /** (−) A dangling parent, with a known base and no roots: refused. */
  @Test
  void aDanglingParentIsRefused() {
    assertFalse(judge(Optional.of(DANGLING), 12, 1, null).valid());
  }

  /** (−) No parent, once a hard-fork root is enacted: refused. */
  @Test
  void noParentBesideAnEnactedRootIsRefused() {
    assertFalse(judge(Optional.empty(), 12, 1, null).valid());
  }

  /** (−) With the roots known the parent rule refuses both. */
  @Test
  void theRootsRefuseBoth() {
    LedgerValidator.EnactedGovView view =
        new LedgerValidator.EnactedGovView(
            new GovStateChecks.PrevRoots(
                Optional.empty(), Optional.of(ROOT), Optional.empty(), Optional.empty()),
            null);
    assertFalse(judge(Optional.of(DANGLING), 12, 1, view).valid());
    assertFalse(judge(Optional.empty(), 12, 1, view).valid());
  }

  /** (+) The root's successor is admitted. */
  @Test
  void theRootsSuccessorIsAdmitted() {
    TxAdmissionSeam.Phase1Outcome outcome = judge(Optional.of(ROOT), 12, 1, null);
    assertTrue(outcome.valid(), String.valueOf(outcome.reason()));
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static TxAdmissionSeam.Phase1Outcome judge(
      Optional<Governance.GovActionId> previous,
      long major,
      long minor,
      LedgerValidator.EnactedGovView view) {
    DijkstraTxAdmission seam = DijkstraTxAdmission.of(LeiosPrototype.W42);
    Mempool.Tx tx = seam.decode(standalone(previous, major, minor), 12).orElseThrow();
    Map<Transaction.Input, UtxoEntry> working = new HashMap<>();
    working.put(
        new Transaction.Input(PARENT_IN, 0), new UtxoEntry(COIN, payCred(), MultiAsset.EMPTY));
    working.put(new Transaction.Input(SUB_IN, 0), new UtxoEntry(COIN, payCred(), MultiAsset.EMPTY));
    TxAdmissionSeam.Phase1Context ctx =
        new TxAdmissionSeam.Phase1Context(
            s -> s / 100, null, null, null, null, BASE, true, false, view, -1);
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

  private static byte[] standalone(
      Optional<Governance.GovActionId> previous, long major, long minor) {
    byte[] sub = wrap(subTransactionBody(SUB_IN, 0, ADDRESS, COIN));
    return wrap(parentBody(List.of(sub), previous, major, minor));
  }

  private static byte[] wrap(byte[] rawBody) {
    return tx3(rawBody, vkeyWitnessSet(vkey(), Blake2b.hash256(rawBody)));
  }

  /** Parent {0: in, 1: out, 2: fee 0, 20: one hard-fork proposal, 23: sub_transactions}. */
  private static byte[] parentBody(
      List<byte[]> subs, Optional<Governance.GovActionId> previous, long major, long minor) {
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
            .writeBytes(rewardAccount())
            .writeArrayHeader(3)
            .writeUInt(1); // hard_fork_initiation_action
    if (previous.isPresent()) {
      w.writeArrayHeader(2).writeBytes(previous.get().txId()).writeUInt(previous.get().index());
    } else {
      w.writeNull();
    }
    w.writeArrayHeader(2)
        .writeUInt(major)
        .writeUInt(minor)
        .writeArrayHeader(2) // anchor
        .writeText("https://example.invalid/hf")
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
