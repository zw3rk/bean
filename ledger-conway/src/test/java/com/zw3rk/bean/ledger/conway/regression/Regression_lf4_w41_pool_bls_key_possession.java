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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * LF4, rc-2026w41 step 7b: a followed block and an admitted transaction refuse a pool registration
 * whose {@code bls_key} proof of possession does not verify, {@code BlsKeyInvalidProofOfPossession}
 * (POOL tag 7).
 *
 * <p>The rule, cardano-ledger {@code 505fa722}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Pool.hs:252-261}: for {@code RegPool} with
 * {@code sppBlsKey = SJust (BlsKey vk pop)}, {@code verifyPossessionProofDSIGN vk pop} must
 * succeed, after the metadata hash ({@code :238-243}) and before the VRF uniqueness ({@code :266}).
 * POOL runs under CERTS, on the phase-2-valid arm only. The Leios testnet's {@code d93c6546}, the
 * pin {@code a8202cd7f3} ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:225-306}) and the relays' {@code
 * cardano-ledger-conway-1.22.1.0} have no such check, so W36 is unchanged.
 *
 * <p>The decoded {@link Cert.PoolRegister} does not carry the key, so the rule reads it from the
 * transaction body's bytes; here they hold the one certificate the transaction model names.
 */
final class Regression_lf4_w41_pool_bls_key_possession {

  private static final long SLOT = 500L * 86_400 + 17;
  private static final long FUNDED = 10_000_000L;

  private static final Transaction.Input SPENT = input(0x01);
  private static final Transaction.Input COLLATERAL = input(0x02);
  private static final byte[] POOL_ID = filled(28, 0xA7);
  private static final byte[] VRF = filled(32, 0x44);
  private static final byte[] BLS_VK = filled(96, 0xBB);
  private static final byte[] GOOD_POP = filled(48, 0xCC);
  private static final byte[] BAD_POP = filled(48, 0xDD);

  // ---- the defect -------------------------------------------------------------------------------

  /** (−) W41, a followed block: a registration whose proof does not verify is refused. */
  @Test
  void w41RefusesAFollowedRegistrationWithABadProof() {
    LedgerValidator validator = validator(LeiosPrototype.W42);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator.applyBlockTransaction(blockTx(withKey(BAD_POP), true), SLOT));
    assertTrue(
        refused.getMessage().contains("BlsKeyInvalidProofOfPossession"), refused.getMessage());
    assertTrue(validator.contains(SPENT), "a refused registration spends nothing");
  }

  /** (−) W41, admission: the same registration is refused before it reaches the mempool. */
  @Test
  void w41RefusesTheRegistrationAtAdmission() {
    LedgerValidator validator = validator(LeiosPrototype.W42);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator.requirePoolBlsKeyPossession(tx(true), withKey(BAD_POP)));
    assertTrue(
        refused.getMessage().contains("BlsKeyInvalidProofOfPossession"), refused.getMessage());
  }

  // ---- the valid neighbours ---------------------------------------------------------------------

  /** (+) W41: a verifying proof, and a registration without a key, register. */
  @Test
  void w41AcceptsAVerifyingProofAndAKeylessRegistration() {
    for (byte[] body : List.of(withKey(GOOD_POP), withoutKey())) {
      LedgerValidator followed = validator(LeiosPrototype.W42);
      assertDoesNotThrow(() -> followed.applyBlockTransaction(blockTx(body, true), SLOT));
      assertFalse(followed.contains(SPENT), "the registration is applied");
      assertDoesNotThrow(
          () -> validator(LeiosPrototype.W42).requirePoolBlsKeyPossession(tx(true), body));
    }
  }

  /** (+) Below W42 the POOL rule stores the key unverified, as W35 did. */
  @Test
  void beforeW41ABadProofIsNotJudged() {
    for (LeiosPrototype generation : List.of(LeiosPrototype.NONE)) {
      LedgerValidator followed = validator(generation);
      assertDoesNotThrow(
          () -> followed.applyBlockTransaction(blockTx(withKey(BAD_POP), true), SLOT),
          generation.name());
      assertDoesNotThrow(
          () -> validator(generation).requirePoolBlsKeyPossession(tx(true), withKey(BAD_POP)));
    }
  }

  /** (+) A chain-invalid transaction runs no CERTS rule, so its registration is not judged. */
  @Test
  void aChainInvalidRegistrationIsNotJudged() {
    LedgerValidator validator = validator(LeiosPrototype.W42);
    assertDoesNotThrow(
        () -> validator.applyBlockTransaction(blockTx(withKey(BAD_POP), false), SLOT));
    assertTrue(validator.contains(SPENT), "a chain-invalid transaction spends its collateral only");
  }

  // ---- fixtures ---------------------------------------------------------------------------------

  private static LedgerValidator validator(LeiosPrototype generation) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(FUNDED));
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(5_000_000L));
    LedgerValidator validator =
        new LedgerValidator(
            utxo,
            new ProtocolParams(
                0,
                0,
                0,
                0,
                0,
                0,
                Ratio.ZERO,
                0,
                0,
                0,
                0,
                0,
                0,
                null,
                Ratio.ZERO,
                Ratio.ZERO,
                0,
                0,
                0,
                0,
                18),
            1);
    validator.setCertState(CertState.EMPTY);
    validator.setEpochOfSlot(slot -> slot / 86_400);
    validator.setWithdrawalPrototype(generation);
    validator.setLeiosPossessionProofVerifier(
        (vk, pop) -> Arrays.equals(vk, BLS_VK) && Arrays.equals(pop, GOOD_POP));
    return validator;
  }

  /** {@code {4: [pool_registration]}} with the {@code bls_key = [vk96, pop48]} slot. */
  private static byte[] withKey(byte[] pop) {
    return body(
        new CborWriter().writeArrayHeader(2).writeBytes(BLS_VK).writeBytes(pop).toByteArray());
  }

  /** {@code {4: [pool_registration]}} without the slot (10 elements). */
  private static byte[] withoutKey() {
    return body(null);
  }

  private static byte[] body(byte[] blsKey) {
    byte[] rewardAccount = filled(29, 0x11);
    rewardAccount[0] = (byte) 0xE1;
    CborWriter w =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(4)
            .writeArrayHeader(1)
            .writeArrayHeader(blsKey == null ? 10 : 11)
            .writeUInt(3)
            .writeBytes(POOL_ID)
            .writeBytes(VRF);
    if (blsKey != null) {
      w.writeEncoded(blsKey);
    }
    return w.writeUInt(0) // pledge
        .writeUInt(0) // cost
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1) // margin 0/1
        .writeBytes(rewardAccount)
        .writeTag(258)
        .writeArrayHeader(0) // owners
        .writeArrayHeader(0) // relays
        .writeNull() // metadata
        .toByteArray();
  }

  /** A balanced transaction (no fee, no pool deposit) that registers {@link #POOL_ID}. */
  private static Transaction tx(boolean withCollateral) {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x55);
    address[0] = (byte) 0x61;
    return new Transaction(
        filled(32, 0x5A),
        List.of(SPENT),
        List.of(new Transaction.Output(address, Transaction.Value.ada(FUNDED))),
        0,
        0,
        0,
        new Certificates(
            0,
            0,
            true,
            0,
            0,
            List.of(
                new Cert.PoolRegister(POOL_ID, VRF, null, 0, 0, 0.0, null, List.of(), List.of()))),
        withCollateral
            ? new Transaction.Collateral(List.of(COLLATERAL), null, 0)
            : Transaction.Collateral.NONE);
  }

  private static ConwayBlockBody.BlockTransaction blockTx(byte[] body, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(
        tx(true), body, new WitnessSet(List.of()), filled(10, 0), null, valid);
  }

  private static Transaction.Input input(int fill) {
    return new Transaction.Input(filled(32, fill), 0);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
