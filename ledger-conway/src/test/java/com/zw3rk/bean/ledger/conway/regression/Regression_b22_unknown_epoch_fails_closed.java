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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * NDC-B22, never fail open (owner decision 2026-10-19): a ledger-epoch source that IS wired but
 * reports no epoch (an unseeded {@code LedgerStateTracker.currentEpoch()} is {@code -1}) while the
 * forging slot's epoch is known, or a slot-to-epoch map that IS wired but has no epoch for the
 * slot, is not "the rule does not apply": the forge signs nothing, like when the ledger is behind.
 * Only a source that is not wired at all (a unit fixture; a production producer refuses to boot
 * without the map and wires the source with the tracker) keeps packing.
 *
 * <p>The states are told apart by {@link Mempool.ForgeValidationState#EPOCH_UNKNOWN} ({@code -2},
 * wired but unknown) versus {@code -1} (not wired).
 */
final class Regression_b22_unknown_epoch_fails_closed {

  private static final long EPOCH_LENGTH = 100L;
  private static final long STATE_EPOCH = 4L;
  private static final long NEXT_EPOCH_SLOT = (STATE_EPOCH + 1) * EPOCH_LENGTH;
  private static final long PARENT_EPOCH_SLOT = STATE_EPOCH * EPOCH_LENGTH + 50;
  private static final long[] SLOTS = {0L, 1L, PARENT_EPOCH_SLOT, NEXT_EPOCH_SLOT, 9_999L};

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }

  private static Transaction payment(int seed, int inputTag) {
    return new Transaction(
        Blake2b.hash256(new byte[] {0x42, 0x33, (byte) seed}),
        List.of(new Transaction.Input(filled(32, inputTag), 0)),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.noCredential(), Transaction.Value.ada(1_000))),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        false,
        Governance.TxGovernance.EMPTY);
  }

  private static Mempool.Tx held(Transaction tx) {
    return MempoolTxs.of(tx);
  }

  /** A mempool in epoch {@link #STATE_EPOCH}; {@code ledgerEpoch} null = no source wired. */
  private static Mempool mempool(AtomicLong ledgerEpoch, LongUnaryOperator epochOfSlot) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (int i = 0; i < 0x30; i++) {
      utxo.put(new Transaction.Input(filled(32, i), 0), UtxoEntry.ofCoin(1_000));
    }
    Mempool mempool = new Mempool(utxo, new ProtocolParams(0, 0, 0, 500), -1, 1 << 20);
    mempool.setCertStateSource((credentials, pools) -> CertState.EMPTY);
    mempool.requireCertState();
    mempool.setProtocolMajor(10);
    if (epochOfSlot != null) {
      mempool.setEpochOfSlot(epochOfSlot);
    }
    if (ledgerEpoch != null) {
      mempool.setLedgerEpochSource(ledgerEpoch::get);
    }
    return mempool;
  }

  private static List<Mempool.Tx> forge(Mempool mempool, long slot, Mempool.Tx tx) {
    Mempool.ForgeValidationState state = mempool.forgeValidationState(slot);
    assertNotNull(state, "fixture: the forge sources are published");
    return Mempool.retainForgeable(List.of(tx), List.of(tx), mempool.rewardAccountsView(), state);
  }

  /**
   * (-) A wired source that reports -1 (the tracker never seeded) at ANY slot, the parent epoch's
   * and the first slot of the next epoch included: an empty body, the unknown counter and not the
   * boundary counter.
   */
  @Test
  void aWiredSourceReportingMinusOneSignsNothingAtAnySlot() {
    Mempool mempool = mempool(new AtomicLong(-1L), slot -> slot / EPOCH_LENGTH);
    Mempool.Tx tx = held(payment(1, 0x10));
    assertTrue(mempool.add(tx));

    long expected = 0;
    for (long slot : SLOTS) {
      Mempool.ForgeValidationState state = mempool.forgeValidationState(slot);
      assertEquals(
          Mempool.ForgeValidationState.EPOCH_UNKNOWN,
          state.ledgerEpoch(),
          "a wired source reporting -1 is UNKNOWN, not 'no source' (-1)");
      assertEquals(slot / EPOCH_LENGTH, state.forgeEpoch());
      assertTrue(Mempool.ledgerBoundaryAhead(state), "slot " + slot);
      assertTrue(Mempool.epochUnknownOnWiredSource(state), "slot " + slot);
      assertTrue(forge(mempool, slot, tx).isEmpty(), "nothing signed at slot " + slot);
      assertEquals(++expected, mempool.registrationRefusals().epochUnknownEmptyBodies());
    }
    assertEquals(0L, mempool.registrationRefusals().boundaryEmptyBodies());
    assertEquals(1, mempool.size(), "nothing is dropped from the mempool");
  }

  /** (+) No source wired at all: unchanged, the forge packs and nothing is counted. */
  @Test
  void noSourceKeepsPacking() {
    Mempool mempool = mempool(null, slot -> slot / EPOCH_LENGTH);
    Mempool.Tx tx = held(payment(2, 0x11));
    assertTrue(mempool.add(tx));

    for (long slot : SLOTS) {
      Mempool.ForgeValidationState state = mempool.forgeValidationState(slot);
      assertEquals(-1L, state.ledgerEpoch(), "no source = -1, as before");
      assertFalse(Mempool.ledgerBoundaryAhead(state), "slot " + slot);
      assertFalse(Mempool.epochUnknownOnWiredSource(state));
      assertEquals(1, forge(mempool, slot, tx).size(), "packs at slot " + slot);
    }
    assertEquals(0L, mempool.registrationRefusals().epochUnknownEmptyBodies());
    assertEquals(0L, mempool.registrationRefusals().boundaryEmptyBodies());
  }

  /** (+/-) The source flips with the tracker: unseeded fails closed, seeded packs, and back. */
  @Test
  void seedingTheTrackerOpensAndAnUnseededReadingClosesAgain() {
    AtomicLong ledgerEpoch = new AtomicLong(-1L);
    Mempool mempool = mempool(ledgerEpoch, slot -> slot / EPOCH_LENGTH);
    Mempool.Tx tx = held(payment(3, 0x12));
    assertTrue(mempool.add(tx));

    assertTrue(forge(mempool, PARENT_EPOCH_SLOT, tx).isEmpty(), "unseeded: closed");
    ledgerEpoch.set(STATE_EPOCH);
    assertEquals(1, forge(mempool, PARENT_EPOCH_SLOT, tx).size(), "seeded, same epoch: packs");
    assertTrue(forge(mempool, NEXT_EPOCH_SLOT, tx).isEmpty(), "seeded, behind: the boundary rule");
    assertEquals(1L, mempool.registrationRefusals().boundaryEmptyBodies());
    ledgerEpoch.set(-1L);
    assertTrue(forge(mempool, PARENT_EPOCH_SLOT, tx).isEmpty(), "unseeded again: closed");
    assertEquals(2L, mempool.registrationRefusals().epochUnknownEmptyBodies());
  }

  /** (-) A wired map with no epoch for the slot fails closed, with or without a ledger source. */
  @Test
  void aWiredMapWithoutAnEpochForTheSlotSignsNothing() {
    for (AtomicLong ledgerEpoch : new AtomicLong[] {new AtomicLong(STATE_EPOCH), null}) {
      Mempool mempool = mempool(ledgerEpoch, slot -> -1L);
      Mempool.Tx tx = held(payment(4, 0x13));
      assertTrue(mempool.add(tx));

      Mempool.ForgeValidationState state = mempool.forgeValidationState(PARENT_EPOCH_SLOT);
      assertEquals(Mempool.ForgeValidationState.EPOCH_UNKNOWN, state.forgeEpoch());
      assertTrue(Mempool.ledgerBoundaryAhead(state));
      assertTrue(forge(mempool, PARENT_EPOCH_SLOT, tx).isEmpty());
      assertEquals(1L, mempool.registrationRefusals().epochUnknownEmptyBodies());
    }
  }

  /**
   * (+) No map wired: the forge epoch is not known because it cannot be (a production producer
   * refuses to boot without the map), so the rule stays inert even with an unseeded source. This
   * is the one fail-open residue, guarded at boot, not at the forge.
   */
  @Test
  void noMapKeepsPackingEvenWithAnUnseededSource() {
    Mempool mempool = mempool(new AtomicLong(-1L), null);
    Mempool.Tx tx = held(payment(5, 0x14));
    assertTrue(mempool.add(tx));

    Mempool.ForgeValidationState state = mempool.forgeValidationState(NEXT_EPOCH_SLOT);
    assertEquals(-1L, state.forgeEpoch());
    assertFalse(Mempool.ledgerBoundaryAhead(state));
    assertEquals(1, forge(mempool, NEXT_EPOCH_SLOT, tx).size());
  }

  /** The ledger being AHEAD of the slot is still not the boundary case. */
  @Test
  void aLedgerAheadOfTheSlotStillPacks() {
    Mempool mempool = mempool(new AtomicLong(STATE_EPOCH + 3), slot -> slot / EPOCH_LENGTH);
    Mempool.Tx tx = held(payment(6, 0x15));
    assertTrue(mempool.add(tx));

    assertEquals(1, forge(mempool, NEXT_EPOCH_SLOT, tx).size());
    assertFalse(Mempool.epochUnknownOnWiredSource(mempool.forgeValidationState(NEXT_EPOCH_SLOT)));
  }
}
