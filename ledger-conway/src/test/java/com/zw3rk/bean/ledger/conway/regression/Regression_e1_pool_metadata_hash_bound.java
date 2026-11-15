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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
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
 * E1: a pool registration whose metadata hash is longer than a hash is refused with {@code
 * PoolMedataHashTooBig}.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code eras/shelley/impl/src/Cardano/Ledger/
 * Shelley/Rules/Pool.hs:245-250}: for {@code RegPool}, {@code when
 * (SoftForks.restrictPoolMetadataHash pv)} the byte length of {@code pmHash} of the pool's metadata
 * must be at most {@code hashSize ([] @HASH)}, 32, else {@code PoolMedataHashTooBig sppId s}. The
 * gate is {@code pv > ProtVer 4 0} ({@code Shelley/SoftForks.hs:11-14}): Shelley, Allegra and Mary
 * (4.0) did not bound it. The bound is one-sided; a shorter hash registers. POOL runs under CERTS,
 * which LEDGER runs only for a phase-2-valid transaction ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:377}). The relays' {@code
 * cardano-ledger-conway-1.22.1.0} has the same rule at {@code Shelley/Rules/Pool.hs:249-254} and
 * the same gate at {@code Shelley/SoftForks.hs:17-20}.
 *
 * <p>The decoder reads the hash as a byte string of any length, as upstream's does, and no rule of
 * bean's read its length.
 */
final class Regression_e1_pool_metadata_hash_bound {

  private static final long SLOT = 500L * 86_400 + 17;
  private static final long FUNDED = 10_000_000L;

  private static final Transaction.Input SPENT = input(0x01);
  private static final Transaction.Input COLLATERAL = input(0x02);
  private static final byte[] POOL_ID = filled(28, 0xA7);

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) A followed, phase-2-valid registration with a 33-byte metadata hash. */
  @Test
  void aChainValidRegistrationWithAnOverlongMetadataHashIsRefused() {
    LedgerValidator validator = validator();
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator.applyBlockTransaction(blockTx(metadata(33), true), SLOT));
    ConwayApplyTxErr.PoolMetadataHashTooBig failure =
        assertInstanceOf(
            ConwayApplyTxErr.PoolMetadataHashTooBig.class,
            refused.structuredError().orElse(null),
            refused.getMessage());
    assertArrayEquals(POOL_ID, failure.poolKeyHash());
    assertEquals(33, failure.computedSize());
    assertTrue(validator.contains(SPENT), "a refused registration spends nothing");
  }

  /** (−) The same registration at admission. */
  @Test
  void admissionRefusesARegistrationWithAnOverlongMetadataHash() {
    for (int length : new int[] {33, 64, 200}) {
      LedgerValidator validator = validator();
      ValidationException refused =
          assertThrows(
              ValidationException.class,
              () ->
                  validator.applyTransaction(
                      tx(metadata(length), false), new WitnessSet(List.of())),
              "hash of " + length + " bytes");
      ConwayApplyTxErr.PoolMetadataHashTooBig failure =
          assertInstanceOf(
              ConwayApplyTxErr.PoolMetadataHashTooBig.class,
              refused.structuredError().orElse(null),
              refused.getMessage());
      assertEquals(length, failure.computedSize());
    }
  }

  /** (−) The rule binds from protocol major 5, the first above 4.0 any network ran. */
  @Test
  void theRuleBindsFromProtocolMajorFive() {
    LedgerValidator validator = validator();
    validator.setProtocolMajor(5);
    assertThrows(
        ValidationException.class,
        () -> validator.applyBlockTransaction(blockTx(metadata(33), true), SLOT));
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) A hash of 32 bytes, a shorter one, and no metadata at all register on both paths. */
  @Test
  void aRegistrationWithinTheBoundIsAccepted() {
    for (Cert.PoolRegister.MetadataRef metadata :
        new Cert.PoolRegister.MetadataRef[] {metadata(32), metadata(16), metadata(0), null}) {
      LedgerValidator followed = validator();
      assertDoesNotThrow(() -> followed.applyBlockTransaction(blockTx(metadata, true), SLOT));
      assertFalse(followed.contains(SPENT), "the registration is applied");

      LedgerValidator admitting = validator();
      assertDoesNotThrow(
          () -> admitting.applyTransaction(tx(metadata, false), new WitnessSet(List.of())));
      assertFalse(admitting.contains(SPENT), "the registration is admitted");
    }
  }

  /**
   * (+) Up to protocol major 4 the rule is off: a Shelley, Allegra or Mary block that registers a
   * pool with an overlong metadata hash is one every stock node adopted.
   */
  @Test
  void upToProtocolMajorFourTheRegistrationIsAccepted() {
    for (int major : new int[] {2, 3, 4}) {
      LedgerValidator followed = validator();
      followed.setProtocolMajor(major);
      assertDoesNotThrow(
          () -> followed.applyBlockTransaction(blockTx(metadata(64), true), SLOT),
          "protocol major " + major);

      LedgerValidator admitting = validator();
      admitting.setProtocolMajor(major);
      assertDoesNotThrow(
          () -> admitting.applyTransaction(tx(metadata(64), false), new WitnessSet(List.of())),
          "protocol major " + major);
    }
  }

  /**
   * (+) A chain-invalid transaction runs no CERTS rule: its registration is never judged, and the
   * block that carries it is adopted.
   */
  @Test
  void aChainInvalidRegistrationIsNotJudged() {
    LedgerValidator validator = validator();
    assertDoesNotThrow(() -> validator.applyBlockTransaction(blockTx(metadata(33), false), SLOT));
    assertTrue(validator.contains(SPENT), "a chain-invalid transaction spends its collateral only");
    assertFalse(validator.contains(COLLATERAL));
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static Cert.PoolRegister.MetadataRef metadata(int hashLength) {
    return new Cert.PoolRegister.MetadataRef("https://pool.example/m.json", filled(hashLength, 9));
  }

  private static Certificates registering(Cert.PoolRegister.MetadataRef metadata) {
    return new Certificates(
        0,
        0,
        true,
        0,
        0,
        List.of(
            new Cert.PoolRegister(
                POOL_ID, filled(32, 0x44), metadata, 0, 0, 0.0, null, List.of(), List.of())));
  }

  private static LedgerValidator validator() {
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
    return validator;
  }

  /** A balanced transaction (no fee, no pool deposit) paying to a mainnet enterprise address. */
  private static Transaction tx(Cert.PoolRegister.MetadataRef metadata, boolean withCollateral) {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x55);
    address[0] = (byte) 0x61;
    return new Transaction(
        filled(32, 0x5A),
        List.of(SPENT),
        List.of(new Transaction.Output(address, Transaction.Value.ada(FUNDED))),
        0,
        0,
        0,
        registering(metadata),
        withCollateral
            ? new Transaction.Collateral(List.of(COLLATERAL), null, 0)
            : Transaction.Collateral.NONE);
  }

  private static ConwayBlockBody.BlockTransaction blockTx(
      Cert.PoolRegister.MetadataRef metadata, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(
        tx(metadata, true), filled(20, 0), new WitnessSet(List.of()), filled(10, 0), null, valid);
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
