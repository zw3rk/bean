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
 * distributed under the Apache License is distributed on an "AS IS" BASIS,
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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationRule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * W49 (cardano-ledger {@code cf400247}, {@code Dijkstra/Rules/Pool.hs:250-268} with the #6290 key
 * sizes): a pool registration reusing a BLS key another pool holds (or stages) is refused with
 * {@code BlsKeyAlreadyRegistered} (POOL tag 8) — enforced at admission (and the forge re-check),
 * counted-and-logged on the follow path. A pool re-registering its OWN active or future key, a
 * keyless registration, and a fresh key all pass; so does everything below W49, where the rule is
 * not judged at all.
 *
 * <p>The stub verifier canonicalises by identity, so the test keys are opaque 192-byte strings:
 * what the rule compares (and hashes) is byte equality through the verifier, exactly as production
 * does through the backend.
 */
final class Regression_w49_pool_bls_key_not_duplicated {

  private static final HexFormat HEX = HexFormat.of();
  private static final long POOL_DEPOSIT = 500_000_000L;
  private static final long FEE = 2_000_000L;
  private static final long OUTPUT = 490_000_000L;
  private static final ProtocolParams PP = new ProtocolParams(0, 0, 0, POOL_DEPOSIT, 0, 0);

  private static final byte[] POOL_A = filled(28, 0x11);
  private static final byte[] POOL_B = filled(28, 0x22);
  private static final byte[] VRF = filled(32, 0x44);
  private static final byte[] KEY_X = filled(192, 0xBB);
  private static final byte[] KEY_Y = filled(192, 0xBC);
  private static final byte[] POP = filled(96, 0xCC);
  private static final String HEX_A = HEX.formatHex(POOL_A);
  private static final String HEX_B = HEX.formatHex(POOL_B);
  private static final String HEX_X = HEX.formatHex(KEY_X);
  private static final String HEX_Y = HEX.formatHex(KEY_Y);

  @BeforeEach
  void armW49() {
    LeiosPrototype.resetForTesting();
    LeiosPrototype.arm(LeiosPrototype.W49);
  }

  @AfterEach
  void reset() {
    LeiosPrototype.resetForTesting();
  }

  /** (−) Admission: a registration reusing the tip's key for another pool is refused. */
  @Test
  void admissionRefusesAKeyTheTipAttributesToAnotherPool() {
    // Pool A owns KEY_X at the tip; pool B (a re-registration) tries to claim it.
    Transaction registration = tx(POOL_B, KEY_X, 0x01);
    LedgerValidator v =
        validator(certsWithDeposit(HEX_B), registration, OUTPUT + FEE, tipOwnerOf(KEY_X, HEX_A));
    ValidationException refused =
        assertThrows(ValidationException.class, () -> v.requireLevelStateRules(registration));
    assertDuplicate(refused, POOL_B, KEY_X, HEX_A);
  }

  /** (−) Admission: two registrations sharing one key in the same pass are refused. */
  @Test
  void admissionRefusesAPassLocalDuplicate() {
    Transaction two = txOf(List.of(reg(POOL_A, KEY_X), reg(POOL_B, KEY_X)), 0x02);
    LedgerValidator v = validator(CertState.EMPTY, two, OUTPUT + FEE + 2 * POOL_DEPOSIT, Map.of());
    ValidationException refused =
        assertThrows(ValidationException.class, () -> v.requireLevelStateRules(two));
    // Pool B is the offender, pool A the pass-local owner the message names.
    assertDuplicate(refused, POOL_B, KEY_X, HEX_A);
  }

  /** (+) Admission: a pool re-registering its own active key passes. */
  @Test
  void admissionAcceptsAPoolReRegisteringItsOwnActiveKey() {
    CertState certs = certsWithBls(Map.of(HEX_B, HEX_X), Map.of(), HEX_B);
    Transaction registration = tx(POOL_B, KEY_X, 0x03);
    LedgerValidator v = validator(certs, registration, OUTPUT + FEE, Map.of());
    assertDoesNotThrow(() -> v.requireLevelStateRules(registration));
  }

  /** (+) Admission: a pool re-staging its own future key passes. */
  @Test
  void admissionAcceptsAPoolReStagingItsOwnFutureKey() {
    CertState certs = certsWithBls(Map.of(), Map.of(HEX_B, HEX_X), HEX_B);
    Transaction registration = tx(POOL_B, KEY_X, 0x04);
    LedgerValidator v = validator(certs, registration, OUTPUT + FEE, Map.of());
    assertDoesNotThrow(() -> v.requireLevelStateRules(registration));
  }

  /** (+) Admission: a fresh key and a keyless registration both pass. */
  @Test
  void admissionAcceptsAFreshKeyAndAKeylessRegistration() {
    CertState certs = certsWithBls(Map.of(HEX_A, HEX_X), Map.of(), HEX_B);
    Transaction fresh = tx(POOL_B, KEY_Y, 0x05);
    assertDoesNotThrow(
        () -> validator(certs, fresh, OUTPUT + FEE, Map.of()).requireLevelStateRules(fresh));
    Transaction keyless = txKeyless(POOL_B, 0x06);
    assertDoesNotThrow(
        () -> validator(certs, keyless, OUTPUT + FEE, Map.of()).requireLevelStateRules(keyless));
  }

  /** (+) Fail-open: with no tip source wired, even a duplicate is admitted. */
  @Test
  void admissionIsInertWithNoTipSource() {
    Transaction registration = tx(POOL_B, KEY_X, 0x07);
    LedgerValidator v = validator(certsWithDeposit(HEX_B), registration, OUTPUT + FEE, null);
    assertDoesNotThrow(() -> v.requireLevelStateRules(registration));
    assertEquals(0, v.monitoredDivergenceCount(MonitoredRule.POOL_BLS_DUPLICATE));
  }

  /** (+) Fail-open: a W42-era verifier (no W49 canonicaliser) does not judge. */
  @Test
  void admissionIsInertWithAW42EraVerifier() {
    Transaction registration = tx(POOL_B, KEY_X, 0x08);
    LedgerValidator v =
        validator(certsWithDeposit(HEX_B), registration, OUTPUT + FEE, tipOwnerOf(KEY_X, HEX_A));
    v.setLeiosPossessionProofVerifier((vk, pop) -> true);
    assertDoesNotThrow(() -> v.requireLevelStateRules(registration));
  }

  /**
   * (+) Fail-open: a key that does not decode is not judged for duplication — judging the key
   * itself belongs to the PoP rule (tag 7), which refuses it. The duplicate rule only refuses
   * collisions, so an unfingerprintable key fails open instead of escaping as a raw backend
   * exception.
   */
  @Test
  void admissionIsInertForAnUndecodableKey() {
    Transaction registration = tx(POOL_B, KEY_X, 0x0D);
    LedgerValidator v =
        validator(certsWithDeposit(HEX_B), registration, OUTPUT + FEE, tipOwnerOf(KEY_X, HEX_A));
    v.setLeiosPossessionProofVerifier(
        new LeiosKeyRegistrationRule.PossessionProofVerifier() {
          @Override
          public boolean verifies(byte[] blsPubKey, byte[] blsPop) {
            return true;
          }

          @Override
          public boolean verifiesW49(byte[] blsPubKey, byte[] blsPop) {
            return true;
          }

          @Override
          public byte[] canonicalBlsPublicKeyW49(byte[] blsPubKey) {
            throw new IllegalArgumentException("off-curve key");
          }
        });
    assertDoesNotThrow(() -> v.requireLevelStateRules(registration));
  }

  /** (+) Below W49 a duplicate passes and the rule is not even judged. */
  @Test
  void belowW49ADuplicatePassesUnjudged() {
    Transaction registration = tx(POOL_B, KEY_X, 0x09);
    LedgerValidator v =
        validator(certsWithDeposit(HEX_B), registration, OUTPUT + FEE, tipOwnerOf(KEY_X, HEX_A));
    v.setWithdrawalPrototype(LeiosPrototype.W42);
    assertDoesNotThrow(() -> v.requireLevelStateRules(registration));
    assertEquals(0, v.monitoredDivergenceCount(MonitoredRule.POOL_BLS_DUPLICATE));
  }

  /**
   * (+) Pass precedence: a pool that frees its key earlier in the same pass releases it for another
   * pool. The tip still attributes the key to the freeing pool, but the pass's own disposition is
   * authoritative for pools the pass touches (upstream folds per-certificate).
   */
  @Test
  void admissionAcceptsAKeyFreedEarlierInTheSamePass() {
    CertState certs =
        new CertState(
            Map.of(),
            Map.of(),
            Map.of(HEX_A, POOL_DEPOSIT, HEX_B, POOL_DEPOSIT),
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(HEX_A, HEX_X));
    Transaction freeThenClaim = txOf(List.of(regKeyless(POOL_A), reg(POOL_B, KEY_X)), 0x0E);
    LedgerValidator v =
        validator(certs, freeThenClaim, OUTPUT + FEE + POOL_DEPOSIT, tipOwnerOf(KEY_X, HEX_A));
    assertDoesNotThrow(() -> v.requireLevelStateRules(freeThenClaim));
  }

  /**
   * (−) The precedence is positional: claiming before the free still sees the key held and is
   * refused, exactly as the per-certificate fold judges it.
   */
  @Test
  void admissionRefusesAClaimBeforeTheFreeInTheSamePass() {
    CertState certs =
        new CertState(
            Map.of(),
            Map.of(),
            Map.of(HEX_A, POOL_DEPOSIT, HEX_B, POOL_DEPOSIT),
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(HEX_A, HEX_X));
    Transaction claimThenFree = txOf(List.of(reg(POOL_B, KEY_X), regKeyless(POOL_A)), 0x0F);
    LedgerValidator v =
        validator(certs, claimThenFree, OUTPUT + FEE + POOL_DEPOSIT, tipOwnerOf(KEY_X, HEX_A));
    ValidationException refused =
        assertThrows(ValidationException.class, () -> v.requireLevelStateRules(claimThenFree));
    assertDuplicate(refused, POOL_B, KEY_X, HEX_A);
  }

  /** Block path: a clean registration applies with no divergence counted. */
  @Test
  void theBlockPathAppliesACleanRegistrationWithoutDivergence() {
    Transaction clean = tx(POOL_B, KEY_Y, 0x0A);
    LedgerValidator v =
        validator(certsWithDeposit(HEX_B), clean, OUTPUT + FEE, tipOwnerOf(KEY_X, HEX_A));
    assertDoesNotThrow(() -> v.applyBlockTransaction(block(clean), 0L));
    assertFalse(v.contains(clean.inputs().get(0)), "the registration is applied");
    assertEquals(0, v.monitoredDivergenceCount(MonitoredRule.POOL_BLS_DUPLICATE));
  }

  /** Block path: a duplicate counts a divergence and applies; enforced, it refuses. */
  @Test
  void theBlockPathCountsADuplicateAndEnforcesOnDemand() {
    Transaction dup = tx(POOL_B, KEY_X, 0x0B);
    LedgerValidator counted =
        validator(certsWithDeposit(HEX_B), dup, OUTPUT + FEE, tipOwnerOf(KEY_X, HEX_A));
    assertDoesNotThrow(() -> counted.applyBlockTransaction(block(dup), 0L));
    assertEquals(1, counted.monitoredDivergenceCount(MonitoredRule.POOL_BLS_DUPLICATE));

    Transaction dup2 = tx(POOL_B, KEY_X, 0x0C);
    LedgerValidator enforced =
        validator(certsWithDeposit(HEX_B), dup2, OUTPUT + FEE, tipOwnerOf(KEY_X, HEX_A));
    enforced.setBlockEnforce(MonitoredRule.POOL_BLS_DUPLICATE, true);
    ValidationException refused =
        assertThrows(
            ValidationException.class, () -> enforced.applyBlockTransaction(block(dup2), 0L));
    assertDuplicate(refused, POOL_B, KEY_X, HEX_A);
  }

  /** Fold: a new pool claims its key active; a re-registration stages it future. */
  @Test
  void theFoldClaimsActiveThenStagesFuture() {
    CertState afterNew =
        CertState.EMPTY.applyCertificates(
            new Certificates(0, 0, false, 0, 0, List.of(reg(POOL_A, KEY_X))), 0, POOL_DEPOSIT, 0);
    assertEquals(Map.of(HEX_A, HEX_X), afterNew.poolBlsKeys());
    assertTrue(afterNew.poolFutureBlsKeys().isEmpty());

    CertState afterReReg =
        afterNew.applyCertificates(
            new Certificates(0, 0, false, 0, 0, List.of(reg(POOL_A, KEY_Y))), 0, POOL_DEPOSIT, 0);
    assertEquals(Map.of(HEX_A, HEX_X), afterReReg.poolBlsKeys(), "the active key is untouched");
    assertEquals(Map.of(HEX_A, HEX_Y), afterReReg.poolFutureBlsKeys(), "the new key is staged");
  }

  /** Fold: a keyless re-registration clears the staged future entry. */
  @Test
  void theFoldClearsTheFutureEntryOnAKeylessReRegistration() {
    CertState seeded = certsWithBls(Map.of(HEX_A, HEX_X), Map.of(HEX_A, HEX_Y), HEX_A);
    CertState after =
        seeded.applyCertificates(
            new Certificates(0, 0, false, 0, 0, List.of(regKeyless(POOL_A))), 0, POOL_DEPOSIT, 0);
    assertEquals(Map.of(HEX_A, HEX_X), after.poolBlsKeys());
    assertTrue(after.poolFutureBlsKeys().isEmpty(), "a keyless re-registration stages nothing");
  }

  /**
   * The forge recheck judges the duplicate rule against the live source: the epoch-pathed forge
   * state ({@code forgeValidationState(slot)} with a slot→epoch map wired — the production shape)
   * and the speculative pre-build scratch ({@code withRefusals}) both carry the BLS-ownership
   * source instead of a null that would leave the rule inert.
   */
  @Test
  void forgeValidationStateCarriesTheBlsSourceThroughTheEpochPath() {
    Mempool mempool = NdcGovFixtures.mempool();
    LedgerValidator.PoolBlsKeyHashSource source = (hashHex, exclude) -> Optional.empty();
    mempool.setPoolBlsKeyHashSource(source);
    mempool.setEpochOfSlot(slot -> 3L);

    Mempool.ForgeValidationState state = mempool.forgeValidationState(42L);
    assertEquals(3L, state.forgeEpoch(), "an epoch map is wired, so the epoch path is taken");
    assertSame(source, state.poolBlsKeyHashSource(), "the forge recheck must judge BLS duplicates");
    assertSame(
        source,
        state.withRefusals(new Mempool.RegistrationRefusals()).poolBlsKeyHashSource(),
        "the speculative pre-build scratch keeps the source");
  }

  private static void assertDuplicate(
      ValidationException refused, byte[] offender, byte[] key, String ownerHex) {
    ConwayApplyTxErr.BlsKeyAlreadyRegistered err =
        assertInstanceOf(
            ConwayApplyTxErr.BlsKeyAlreadyRegistered.class,
            refused.structuredError().orElseThrow());
    assertArrayEquals(offender, err.poolKeyHash());
    assertArrayEquals(key, err.blsPubKey());
    assertTrue(refused.getMessage().contains("BlsKeyAlreadyRegistered"), refused.getMessage());
    assertTrue(refused.getMessage().contains(ownerHex), refused.getMessage());
  }

  // ---- fixtures
  // ----------------------------------------------------------------------------------

  private static LedgerValidator validator(
      CertState certs, Transaction tx, long inputCoin, Map<String, String> tipOwners) {
    LedgerValidator v = new LedgerValidator(utxoWith(tx.inputs().get(0), inputCoin), PP);
    v.setCertState(certs);
    v.setProtocolMajor(11);
    v.setWithdrawalPrototype(LeiosPrototype.W49);
    if (tipOwners != null) {
      v.setPoolBlsKeyHashSource(
          (hashHex, exclude) ->
              Optional.ofNullable(tipOwners.get(hashHex)).filter(owner -> !owner.equals(exclude)));
    }
    v.setLeiosPossessionProofVerifier(identityVerifier());
    return v;
  }

  /** The tip owns the blake2b-256 hash of the (identity-canonicalised) key. */
  private static Map<String, String> tipOwnerOf(byte[] key, String ownerHex) {
    return Map.of(HexFormat.of().formatHex(com.zw3rk.bean.crypto.Blake2b.hash256(key)), ownerHex);
  }

  private static LeiosKeyRegistrationRule.PossessionProofVerifier identityVerifier() {
    return new LeiosKeyRegistrationRule.PossessionProofVerifier() {
      @Override
      public boolean verifies(byte[] blsPubKey, byte[] blsPop) {
        return true;
      }

      @Override
      public boolean verifiesW49(byte[] blsPubKey, byte[] blsPop) {
        return true;
      }

      @Override
      public byte[] canonicalBlsPublicKeyW49(byte[] blsPubKey) {
        return blsPubKey.clone();
      }

      @Override
      public byte[] canonicalBlsProofW49(byte[] blsPop) {
        return blsPop.clone();
      }
    };
  }

  private static CertState certsWithDeposit(String poolHex) {
    return new CertState(
        Map.of(),
        Map.of(),
        Map.of(poolHex, POOL_DEPOSIT),
        Map.of(),
        Map.of(),
        Map.of(),
        Map.of(),
        Map.of(),
        Map.of());
  }

  private static CertState certsWithBls(
      Map<String, String> active, Map<String, String> future, String poolHex) {
    return new CertState(
        Map.of(),
        Map.of(),
        Map.of(poolHex, POOL_DEPOSIT),
        Map.of(),
        Map.of(),
        Map.of(),
        Map.of(),
        active,
        future);
  }

  private static byte[] slot(byte[] key, byte[] pop) {
    return new CborWriter().writeArrayHeader(2).writeBytes(key).writeBytes(pop).toByteArray();
  }

  private static Cert.PoolRegister reg(byte[] pool, byte[] key) {
    return new Cert.PoolRegister(
        pool,
        VRF,
        null,
        0,
        0,
        0.0,
        null,
        List.of(),
        List.of(),
        null,
        null,
        Optional.of(slot(key, POP)));
  }

  private static Cert.PoolRegister regKeyless(byte[] pool) {
    return new Cert.PoolRegister(
        pool, VRF, null, 0, 0, 0.0, null, List.of(), List.of(), null, null, Optional.empty());
  }

  /** A re-registration of {@code pool} claiming {@code key} (deposit already paid). */
  private static Transaction tx(byte[] pool, byte[] key, int fill) {
    return txOf(List.of(reg(pool, key)), fill);
  }

  private static Transaction txKeyless(byte[] pool, int fill) {
    return txOf(List.of(regKeyless(pool)), fill);
  }

  private static Transaction txOf(List<Cert.PoolRegister> regs, int fill) {
    Certificates certs = new Certificates(0, 0, true, 0, 0, List.copyOf(regs));
    return new Transaction(
        filled(32, 0x40 + fill),
        List.of(new Transaction.Input(filled(32, fill), 0)),
        List.of(
            new Transaction.Output(
                com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00),
                Transaction.Value.ada(OUTPUT))),
        FEE,
        0,
        0,
        certs);
  }

  private static Map<Transaction.Input, UtxoEntry> utxoWith(Transaction.Input input, long coin) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, UtxoEntry.ofCoin(coin));
    return utxo;
  }

  private static ConwayBlockBody.BlockTransaction block(Transaction tx) {
    byte[] emptyMap = new byte[] {(byte) 0xa0};
    return new ConwayBlockBody.BlockTransaction(
        tx, emptyMap, new WitnessSet(List.of()), emptyMap, null, true);
  }

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }
}
