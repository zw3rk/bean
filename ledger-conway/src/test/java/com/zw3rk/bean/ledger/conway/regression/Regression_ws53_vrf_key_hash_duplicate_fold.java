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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WS53 (WS51 finding H1): {@code VRFKeyHashAlreadyRegistered} (POOL Sum 6, cardano-ledger {@code
 * a8202cd7f3} {@code Shelley/Rules/Pool.hs:264-306}) judged against {@code psVRFKeyHashes} AS
 * UPDATED BY EVERY EARLIER CERTIFICATE — earlier certs in the same tx, earlier txs of the same
 * admission/forge pass, and a pool's own STAGED (not-yet-activated) re-registration VRF. WS47
 * ({@link Regression_ws47_vrf_key_hash_duplicate}) only compared a candidate against the tip; this
 * fills the three gaps WS51 named, tracing each against the primary source rather than assuming the
 * shape.
 */
final class Regression_ws53_vrf_key_hash_duplicate_fold {

  private static final long POOL_DEPOSIT = 500_000_000L; // 500 ADA
  private static final ProtocolParams PP = new ProtocolParams(0, 0, 0, POOL_DEPOSIT, 0, 0);
  private static final HexFormat HEX = HexFormat.of();

  private static final byte[] POOL_A = filled(28, 0x11);
  private static final byte[] POOL_B = filled(28, 0x22);
  private static final byte[] POOL_C = filled(28, 0x33);
  private static final byte[] POOL_D = filled(28, 0x44);
  private static final byte[] VRF_A = filled(32, 0xA1);
  private static final byte[] VRF_B = filled(32, 0xB2);
  private static final byte[] VRF_SHARED = filled(32, 0xAA);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static PoolParameters poolParams() {
    return new PoolParameters(0L, 0L, Ratio.ZERO, Credential.keyHash(filled(28, 0x77)), List.of());
  }

  /** A real, followed {@link LedgerState} with pool A already registered under {@code VRF_A}. */
  private static LedgerState ledgerWithPoolARegistered() {
    LedgerState ls = new LedgerState();
    ls.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new StakeDelegationCerts.PoolRegistration(POOL_A, VRF_A, poolParams())),
            List.of()));
    return ls;
  }

  /**
   * {@code certState} matching {@code ls}'s view of pool A: registered, active vrf {@code VRF_A} —
   * what {@code LedgerStateTracker#validationCertState} (WS53) would seed a real pass with.
   */
  private static CertState certStateWithPoolARegistered() {
    String poolAHex = HEX.formatHex(POOL_A);
    return new CertState(
        Map.of(),
        Map.of(),
        Map.of(poolAHex, POOL_DEPOSIT),
        Map.of(),
        Map.of(),
        Map.of(poolAHex, HEX.formatHex(VRF_A)),
        Map.of());
  }

  private static Cert.PoolRegister register(byte[] poolId, byte[] vrf) {
    return new Cert.PoolRegister(poolId, vrf);
  }

  private static Certificates certs(Cert... cs) {
    return new Certificates(0, 0, true, 0, 0, List.of(cs));
  }

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(coin));
  }

  private static Transaction.Input input(int fill) {
    return new Transaction.Input(filled(32, fill), 0);
  }

  private static Transaction tx(byte[] txId, Transaction.Input in, long outCoin, Certificates c) {
    return new Transaction(txId, List.of(in), List.of(output(outCoin)), 2_000_000, 0, 0, c);
  }

  // ---- WS51 case 1: one tx, two NEW pools, same VRF -------------------------------------------

  @Test
  void admissionRefusesTwoNewPoolsSharingAVrfInOneTx() {
    Certificates twoNewPools = certs(register(POOL_B, VRF_SHARED), register(POOL_C, VRF_SHARED));
    Transaction.Input spent = input(0x01);
    Transaction t = tx(filled(32, 0x60), spent, 1_000_000, twoNewPools);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, UtxoEntry.ofCoin(2_000_000_000L)); // never reached: the VRF check throws first
    LedgerValidator v = new LedgerValidator(utxo, PP);
    v.setCertState(CertState.EMPTY); // both B and C are new to this (unrelated) projection too
    v.setPoolVrfKeyHashSource(new LedgerState()::poolVrfKeyHashOwner);
    v.setProtocolMajor(11);
    ValidationException rejected =
        assertThrows(
            ValidationException.class, () -> v.applyTransaction(t, new WitnessSet(List.of())));
    ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered err =
        assertInstanceOf(
            ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered.class,
            rejected.structuredError().orElseThrow());
    assertTrue(
        Arrays.equals(POOL_C, err.poolKeyHash()),
        "the SECOND cert collides with the first, in certificate fold order");
    assertTrue(Arrays.equals(VRF_SHARED, err.vrfKeyHash()));
  }

  // ---- WS51 case 2: two held txs of the same pass, same VRF -----------------------------------

  @Test
  void admissionRefusesTwoHeldTxsSharingAVrfAcrossThePass() {
    Transaction.Input spent1 = input(0x02);
    Transaction.Input spent2 = input(0x03);
    // tx1: pool B registers (new, deposit charged) — in 992 == out 490 + fee 2 + deposit 500.
    Transaction tx1 =
        tx(filled(32, 0x61), spent1, 490_000_000, certs(register(POOL_B, VRF_SHARED)));
    // tx2: pool C registers with the SAME vrf. Never reached past the VRF check, so its own
    // conservation does not need to balance.
    Transaction tx2 = tx(filled(32, 0x62), spent2, 1_000_000, certs(register(POOL_C, VRF_SHARED)));
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent1, UtxoEntry.ofCoin(992_000_000L));
    utxo.put(spent2, UtxoEntry.ofCoin(2_000_000_000L));
    LedgerValidator v = new LedgerValidator(utxo, PP);
    v.setCertState(CertState.EMPTY); // advances across the two applyTransaction calls below
    v.setPoolVrfKeyHashSource(new LedgerState()::poolVrfKeyHashOwner);
    v.setProtocolMajor(11);

    assertDoesNotThrow(
        () -> v.applyTransaction(tx1, new WitnessSet(List.of())),
        "the first held tx: pool B claims VRF_SHARED");
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> v.applyTransaction(tx2, new WitnessSet(List.of())),
            "the second held tx must see the FIRST's effect (the mempool pass), not just the tip");
    ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered err =
        assertInstanceOf(
            ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered.class,
            rejected.structuredError().orElseThrow());
    assertTrue(Arrays.equals(POOL_C, err.poolKeyHash()));
    assertTrue(Arrays.equals(VRF_SHARED, err.vrfKeyHash()));
  }

  // ---- WS51 case 3: re-registering to an already-STAGED vrf a second time ----------------------

  @Test
  void admissionRefusesReRegisteringToItsOwnAlreadyStagedVrfTwiceInOneEpoch() {
    LedgerState ls = ledgerWithPoolARegistered(); // A active @ VRF_A
    Transaction.Input spent1 = input(0x04);
    Transaction.Input spent2 = input(0x05);
    Certificates reRegisterToB = certs(register(POOL_A, VRF_B));
    // A re-registration charges no deposit: in 492 == out 490 + fee 2.
    Transaction tx1 = tx(filled(32, 0x63), spent1, 490_000_000, reRegisterToB);
    Transaction tx2 = tx(filled(32, 0x64), spent2, 1_000_000, reRegisterToB);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent1, UtxoEntry.ofCoin(492_000_000L));
    utxo.put(spent2, UtxoEntry.ofCoin(2_000_000_000L));
    LedgerValidator v = new LedgerValidator(utxo, PP);
    v.setCertState(certStateWithPoolARegistered());
    v.setPoolVrfKeyHashSource(ls::poolVrfKeyHashOwner);
    v.setProtocolMajor(11);

    assertDoesNotThrow(
        () -> v.applyTransaction(tx1, new WitnessSet(List.of())),
        "first re-registration to a fresh vrf stages it (Pool.hs:283-293)");
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> v.applyTransaction(tx2, new WitnessSet(List.of())),
            "re-registering to the SAME staged (not yet ACTIVE) vrf again is refused: the guard"
                + " (Pool.hs:280-282) exempts only sppVrf == spsVrf (the ACTIVE vrf), never the"
                + " pool's own pending future vrf");
    ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered err =
        assertInstanceOf(
            ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered.class,
            rejected.structuredError().orElseThrow());
    assertTrue(Arrays.equals(POOL_A, err.poolKeyHash()));
    assertTrue(Arrays.equals(VRF_B, err.vrfKeyHash()));
  }

  // ---- control: re-registering back to the ACTIVE vrf is exempt, and frees the staged one -------

  @Test
  void reRegisteringBackToTheActiveVrfIsExemptAndFreesThePreviouslyStagedOne() {
    LedgerState ls = ledgerWithPoolARegistered(); // A active @ VRF_A
    Transaction.Input spent1 = input(0x06);
    Transaction.Input spent2 = input(0x07);
    Transaction.Input spent3 = input(0x08);
    Transaction tx1 = tx(filled(32, 0x65), spent1, 490_000_000, certs(register(POOL_A, VRF_B)));
    // Re-registering back to the pool's own ACTIVE vrf: exempt (Pool.hs:280-282's first arm),
    // regardless of what is staged. No deposit either.
    Transaction tx2 = tx(filled(32, 0x66), spent2, 490_000_000, certs(register(POOL_A, VRF_A)));
    // Pool D is brand new; VRF_B was staged by tx1 and then superseded by tx2, so it must be
    // available again (Pool.hs:283-293's updateFutureVRFKeyHash frees the superseded future vrf).
    Transaction tx3 = tx(filled(32, 0x67), spent3, 490_000_000, certs(register(POOL_D, VRF_B)));
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent1, UtxoEntry.ofCoin(492_000_000L));
    utxo.put(spent2, UtxoEntry.ofCoin(492_000_000L));
    utxo.put(spent3, UtxoEntry.ofCoin(992_000_000L)); // new pool D: deposit charged
    LedgerValidator v = new LedgerValidator(utxo, PP);
    v.setCertState(certStateWithPoolARegistered());
    v.setPoolVrfKeyHashSource(ls::poolVrfKeyHashOwner);
    v.setProtocolMajor(11);

    assertDoesNotThrow(
        () -> v.applyTransaction(tx1, new WitnessSet(List.of())), "stage VRF_B for pool A");
    assertDoesNotThrow(
        () -> v.applyTransaction(tx2, new WitnessSet(List.of())),
        "re-registering back to the ACTIVE vrf VRF_A is exempt, and supersedes (frees) VRF_B");
    assertDoesNotThrow(
        () -> v.applyTransaction(tx3, new WitnessSet(List.of())),
        "VRF_B is no longer claimed by anyone, so pool D may now register it");
  }
}
