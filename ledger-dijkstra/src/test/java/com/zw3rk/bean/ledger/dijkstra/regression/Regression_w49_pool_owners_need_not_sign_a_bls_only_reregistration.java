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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.PoolParamsFingerprint;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The live Musashi (magic 164, rc-2026w49) divergence of 2026-12-05: bean refused block {@code
 * ca2c2b0e...} (slot 201226) with {@code missing required vkey witness(es) 85fa8716...}, a block
 * the Haskell nodes accept.
 *
 * <p>The transaction is real chain data ({@code src/test/resources/musashi-w49/}): pool {@code
 * 00ed161c...} re-registers with a BLS key and every other parameter unchanged. Its one owner,
 * {@code 85fa8716...}, did not sign, and need not. Dijkstra's {@code getWitsVKeyNeeded} passes
 * {@code poolOwnersWitnessRequired} to {@code getConwayWitsVKeyNeededWith} (cardano-ledger {@code
 * 7e72138b}, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:170-171}): the owners
 * must sign, unless the pool is registered and the certificate equals its latest parameters (the
 * pending re-registration's, else the active ones) in everything but the BLS key ({@code
 * UTxO.hs:187-202}). Before the fix bean required the owners of every pool registration.
 *
 * <p>The pool's pre-state is the pool's own earlier registration (Conway era, same chain), folded
 * the way the ledger state folds it.
 */
final class Regression_w49_pool_owners_need_not_sign_a_bls_only_reregistration {

  private static final HexFormat HEX = HexFormat.of();
  private static final String POOL = "00ed161c10e082ed8e27da68088aa3dc0db417c5bfccf276f7caa59a";
  private static final String OWNER = "85fa8716763b712348589ea5aa55c70bf13be7ca5822c75875fd1d02";
  private static final String PAYMENT = "f7517743e55c8cd4336b1ff99d04ebbe5ea65f94c4e124f2fe13ca5b";
  private static final String SPENT_TX =
      "18b4d9055a19de7ddd46a2a1481e7bf7cb283c699c1ec9cf54e872cc8b331a39";

  /** 9 497 227 644 paid out plus the 211 393 fee: a re-registration pays no pool deposit. */
  private static final long INPUT_LOVELACE = 9_497_439_037L;

  @BeforeEach
  void armW49() {
    LeiosPrototype.resetForTesting();
    LeiosPrototype.arm(LeiosPrototype.W49);
  }

  @AfterEach
  void reset() {
    LeiosPrototype.resetForTesting();
  }

  // ---- fixtures -----------------------------------------------------------------------------

  private static byte[] resource(String name) {
    try (InputStream in =
        Regression_w49_pool_owners_need_not_sign_a_bls_only_reregistration.class
            .getResourceAsStream("/musashi-w49/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing test resource " + name);
      }
      return HEX.parseHex(new String(in.readAllBytes()).trim());
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static DijkstraTx.DecodedTransaction realTx() {
    byte[] tx =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(resource("tx-79d8caea-body.hex"))
            .writeEncoded(resource("tx-79d8caea-witnesses.hex"))
            .writeNull()
            .toByteArray();
    return DijkstraTx.decodeTransaction(tx, LeiosPrototype.W49);
  }

  /** The pool's earlier registration, as the ledger state holds it: (vrf hex, parameters). */
  private static StakeDelegationCerts.PoolRegistration originalRegistration() {
    byte[] body =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(4)
            .writeArrayHeader(1)
            .writeEncoded(resource("pool-00ed161c-original-registration-cert.hex"))
            .toByteArray();
    return StakeDelegationCerts.fromTxBody(body).poolRegistrations().get(0);
  }

  private static String fingerprint(
      PoolParameters params, StakeDelegationCerts.PoolRegistration r) {
    return PoolParamsFingerprint.of(HEX.formatHex(r.vrfKeyHash()), params);
  }

  private static CertState state(Map<String, String> active, Map<String, String> pending) {
    Map<String, Long> pools = active.isEmpty() ? Map.of() : Map.of(POOL, 500_000_000L);
    return new CertState(
        Map.of(),
        Map.of(),
        pools,
        Map.of(),
        Map.of(),
        Map.of(),
        Map.of(),
        Map.of(),
        Map.of(),
        active,
        pending,
        ConstitutionalCommitteeState.UNKNOWN);
  }

  private static void validate(CertState certs) {
    validate(certs, true);
  }

  private static void validate(CertState certs, boolean phase2Valid) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(HEX.parseHex(SPENT_TX), 0),
        new UtxoEntry(INPUT_LOVELACE, Credential.keyHash(HEX.parseHex(PAYMENT)), MultiAsset.EMPTY));
    DijkstraLedgerValidator validator =
        new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo.get(input)));
    validator.setCertState(certs);
    validator.validate(realTx(), 201_226L, phase2Valid);
  }

  private static PoolParameters withCost(PoolParameters p, long cost) {
    return new PoolParameters(
            p.pledge(), cost, p.margin(), p.rewardAccount(), p.owners(), p.relays())
        .withRawWire(p.rawRelays(), p.rawMetadata());
  }

  // ---- the divergence -----------------------------------------------------------------------

  /** The defect: bean required owner 85fa8716... to sign the BLS-only re-registration. */
  @Test
  void theLiveBlsOnlyReregistrationIsAccepted() {
    StakeDelegationCerts.PoolRegistration original = originalRegistration();
    CertState certs = state(Map.of(POOL, fingerprint(original.params(), original)), Map.of());
    assertDoesNotThrow(() -> validate(certs));
  }

  /** The pending re-registration is "latest": it is compared instead of the active parameters. */
  @Test
  void aPendingRegistrationEqualToTheCertificateIsEnoughEvenWhenTheActiveOneDiffers() {
    StakeDelegationCerts.PoolRegistration original = originalRegistration();
    String same = fingerprint(original.params(), original);
    String other = fingerprint(withCost(original.params(), 1L), original);
    assertDoesNotThrow(() -> validate(state(Map.of(POOL, other), Map.of(POOL, same))));
  }

  // ---- the rule still binds -----------------------------------------------------------------

  private static void assertOwnerMissing(CertState certs) {
    ValidationException e = assertThrows(ValidationException.class, () -> validate(certs));
    assertTrue(
        e.getMessage().contains("missing required vkey witness") && e.getMessage().contains(OWNER),
        e.getMessage());
  }

  @Test
  void aChangedParameterStillNeedsTheOwner() {
    StakeDelegationCerts.PoolRegistration original = originalRegistration();
    String other = fingerprint(withCost(original.params(), 1L), original);
    assertOwnerMissing(state(Map.of(POOL, other), Map.of()));
  }

  @Test
  void aPendingRegistrationThatDiffersNeedsTheOwnerEvenWhenTheActiveOneMatches() {
    StakeDelegationCerts.PoolRegistration original = originalRegistration();
    String same = fingerprint(original.params(), original);
    String other = fingerprint(withCost(original.params(), 1L), original);
    assertOwnerMissing(state(Map.of(POOL, same), Map.of(POOL, other)));
  }

  @Test
  void aNewPoolStillNeedsTheOwner() {
    assertOwnerMissing(state(Map.of(), Map.of()));
  }

  @Test
  void aPoolWhoseParametersAreNotTrackedStillNeedsTheOwner() {
    assertOwnerMissing(state(Map.of(POOL, PoolParamsFingerprint.UNKNOWN), Map.of()));
  }

  // ---- a phase-2-invalid transaction needs no owner (Utxow.hs:512-527, Phase2Invalid -> const
  // False)

  /** Any owner-signature gap is forgiven on the invalid arm, whatever the pool state. */
  @Test
  void aPhase2InvalidTransactionNeedsNoPoolOwner() {
    assertDoesNotThrow(() -> validate(state(Map.of(), Map.of()), false), "a new pool");
    StakeDelegationCerts.PoolRegistration original = originalRegistration();
    String other = fingerprint(withCost(original.params(), 1L), original);
    assertDoesNotThrow(() -> validate(state(Map.of(POOL, other), Map.of()), false), "changed");
  }

  /** The same state on the valid arm still needs the owner (the rule is not switched off). */
  @Test
  void theSameStateOnTheValidArmStillNeedsTheOwner() {
    assertOwnerMissing(state(Map.of(), Map.of()));
  }
}
