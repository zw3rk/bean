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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Crypto-review follow-up to D-POP: mempool admission judges the tag-19 {@code
 * StakePoolNotRegisteredOnKeyPOOL} half too, when a {@link CertState} is wired — admission has
 * the parent state, and a registration for an unregistered pool is one the network refuses. The
 * block path still judges the proof alone: its cert state is optional and pass-local.
 *
 * <p>Upstream {@code CERTS} folds certificates in order, so a pool registered by an EARLIER
 * certificate of the same transaction counts as registered — pinned at the rule level.
 */
final class Regression_dpop_admission_checks_pool_registration {

  private static final byte[] SEED = filled(32, 0x42);
  private static final byte[] VKEY = Ed25519.derivePublicKey(SEED);
  private static final byte[] POOL_ID = Blake2b.hash224(VKEY);
  private static final String POOL_HEX = HexFormat.of().formatHex(POOL_ID);
  private static final byte[] BLS_PUBKEY = filled(96, 0xBB);
  private static final byte[] GOOD_POP = filled(48, 0xCC);
  private static final byte[] INPUT_TX = filled(32, 0xAB);

  @AfterEach
  void uninstall() {
    LeiosKeyRegistrationRule.resetForTesting();
  }

  @Test
  void admissionRefusesAKeyForAnUnregisteredPool() {
    LedgerValidator v = validator(CertState.EMPTY);
    ValidationException e =
        assertThrows(ValidationException.class, () -> v.applyTransaction(tx(), wits()));
    assertTrue(e.getMessage().contains("StakePoolNotRegisteredOnKeyPOOL"), e.getMessage());
  }

  @Test
  void admissionAcceptsAKeyForARegisteredPool() {
    LedgerValidator v = validator(CertState.EMPTY.registerPool(POOL_HEX, 500_000_000L));
    assertDoesNotThrow(() -> v.applyTransaction(tx(), wits()));
  }

  @Test
  void admissionWithoutCertStateSkipsTheRegistrationHalf() {
    LedgerValidator v = validator(null);
    assertDoesNotThrow(() -> v.applyTransaction(tx(), wits()));
  }

  @Test
  void blockApplyDoesNotJudgeRegistrationAgainstItsPassLocalState() {
    LedgerValidator v = validator(CertState.EMPTY);
    try {
      v.applyBlockTransaction(
          new ConwayBlockBody.BlockTransaction(tx(), body(), wits(), rawWits(), null, true), 100);
    } catch (ValidationException other) {
      assertFalse(
          other.getMessage().contains("StakePoolNotRegisteredOnKeyPOOL"), other.getMessage());
    }
  }

  @Test
  void aPoolRegisteredEarlierInTheSameTransactionCounts() {
    Cert poolReg =
        new Cert.PoolRegister(
            POOL_ID, filled(32, 0x01), null, 0, 0, 0.0, filled(29, 0xE0), List.of(), List.of());
    Cert keyReg = new Cert.LeiosKeyRegister(POOL_ID, BLS_PUBKEY, GOOD_POP);
    assertDoesNotThrow(
        () ->
            LeiosKeyRegistrationRule.require(
                txWith(List.of(poolReg, keyReg)), hex -> false, (k, p) -> true));
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                LeiosKeyRegistrationRule.require(
                    txWith(List.of(keyReg, poolReg)), hex -> false, (k, p) -> true));
    assertTrue(e.getMessage().contains("StakePoolNotRegisteredOnKeyPOOL"), e.getMessage());
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static LedgerValidator validator(CertState certState) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(INPUT_TX, 0),
        new UtxoEntry(1_170_000, Credential.keyHash(POOL_ID), MultiAsset.EMPTY));
    LedgerValidator v = new LedgerValidator(utxo);
    v.setLeiosPossessionProofVerifier((k, p) -> Arrays.equals(p, GOOD_POP));
    if (certState != null) {
      v.setCertState(certState);
    }
    return v;
  }

  private static byte[] body() {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(INPUT_TX)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
        .writeUInt(1)
        .writeUInt(1_000_000)
        .writeUInt(2)
        .writeUInt(170_000)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(19)
        .writeBytes(POOL_ID)
        .writeBytes(BLS_PUBKEY)
        .writeBytes(GOOD_POP)
        .toByteArray();
  }

  private static byte[] rawWits() {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(VKEY)
        .writeBytes(Ed25519.sign(SEED, Blake2b.hash256(body())))
        .toByteArray();
  }

  private static Transaction tx() {
    return ConwayTx.decodeBody(body());
  }

  private static WitnessSet wits() {
    return ConwayTx.decodeWitnessSet(rawWits());
  }

  private static Transaction txWith(List<Cert> certs) {
    return new Transaction(
        filled(32, 0x7E),
        List.of(),
        List.of(),
        0L,
        0L,
        0L,
        new Certificates(0, 0, true, 0, 0, certs),
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1L,
        List.of(),
        List.of(),
        List.of(),
        false);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
