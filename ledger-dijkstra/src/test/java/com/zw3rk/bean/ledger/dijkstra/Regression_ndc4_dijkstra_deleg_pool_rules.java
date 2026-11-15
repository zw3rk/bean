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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * NDC-4 DELEG/POOL on the Dijkstra path (the magic-164 producer, protocol major 12): the rules live
 * in {@code LedgerValidator} and reach a Dijkstra transaction only through {@link
 * DijkstraLedgerValidator}'s Conway delegate, which must carry the certificate state and arm the
 * registration rules. No Dijkstra test exercised that wiring for these rules; a seam change that
 * dropped {@code enforceRegistrationRules} or the cert-state pass would have gone unnoticed.
 *
 * <p>Upstream: Dijkstra pin {@code d93c6546} reuses the Conway DELEG transition and its {@code
 * ConwayDelegPredFailure} ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Deleg.hs:
 * 8-17}); {@code DelegateeStakePoolNotRegisteredDELEG} is {@code Conway/Rules/Deleg.hs:218-222} at
 * {@code a8202cd7f3}. {@code StakePoolCostTooLowPOOL} is {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Pool.hs:131-140} at the pin (Shelley's
 * {@code Pool.hs:252-261} at {@code a8202cd7f3}).
 *
 * <p>The spent input, the delegating stake credential and the registering pool's cold key are all
 * the fixture's one signing key, so the single vkey witness satisfies every witness requirement and
 * a refusal can only come from the rule under test.
 */
final class Regression_ndc4_dijkstra_deleg_pool_rules {

  private static final byte[] SEED = filled(32, 0x42);
  private static final byte[] VKEY = Ed25519.derivePublicKey(SEED);
  private static final byte[] KEY_HASH = Blake2b.hash224(VKEY);
  private static final Credential KEY_CRED = Credential.keyHash(KEY_HASH);
  private static final byte[] INPUT_ID = filled(32, 0xAB);
  private static final byte[] POOL = filled(28, 0x77);
  private static final String POOL_HEX = HexFormat.of().formatHex(POOL);
  private static final long MIN_POOL_COST = 170_000_000L;
  private static final long INPUT = 1_170_000L;
  private static final long FEE = 170_000L;

  // ---- DelegateeStakePoolNotRegisteredDELEG ---------------------------------------------------

  /** (-) A delegation to a pool the tip does not hold is refused with the structured error. */
  @Test
  void aDelegationToAnUnregisteredPoolIsRefused() {
    DijkstraLedgerValidator validator =
        armed(CertState.EMPTY.registerStakeKey(KEY_CRED, 2_000_000L));
    byte[] tx = signed(bodyWithCert(delegationCert(POOL)));
    ValidationException refused =
        assertThrows(
            ValidationException.class, () -> validator.validate(DijkstraTx.decodeTransaction(tx)));
    assertTrue(
        refused.getMessage().contains("DelegateeStakePoolNotRegisteredDELEG"),
        refused.getMessage());
    ConwayApplyTxErr.DelegateeStakePoolNotRegistered failure =
        assertInstanceOf(
            ConwayApplyTxErr.DelegateeStakePoolNotRegistered.class,
            refused.structuredError().orElse(null),
            refused.getMessage());
    assertTrue(Arrays.equals(POOL, failure.poolKeyHash()));
  }

  /** (+) The same delegation is admitted once the pool is registered at the tip. */
  @Test
  void aDelegationToARegisteredPoolIsAdmitted() {
    DijkstraLedgerValidator validator =
        armed(CertState.EMPTY.registerStakeKey(KEY_CRED, 2_000_000L).registerPool(POOL_HEX, 0L));
    byte[] tx = signed(bodyWithCert(delegationCert(POOL)));
    assertDoesNotThrow(() -> validator.validate(DijkstraTx.decodeTransaction(tx)));
  }

  // ---- StakePoolCostTooLowPOOL ----------------------------------------------------------------

  /** (-) A pool registration declaring a cost below {@code minPoolCost} is refused. */
  @Test
  void aPoolRegistrationBelowTheMinimumCostIsRefused() {
    DijkstraLedgerValidator validator = armed(CertState.EMPTY);
    byte[] tx = signed(bodyWithCert(poolRegistrationCert(MIN_POOL_COST - 1)));
    ValidationException refused =
        assertThrows(
            ValidationException.class, () -> validator.validate(DijkstraTx.decodeTransaction(tx)));
    ConwayApplyTxErr.StakePoolCostTooLow failure =
        assertInstanceOf(
            ConwayApplyTxErr.StakePoolCostTooLow.class,
            refused.structuredError().orElse(null),
            refused.getMessage());
    assertEquals(MIN_POOL_COST - 1, failure.declared());
    assertEquals(MIN_POOL_COST, failure.minimum());
  }

  /** (+) A pool registration at exactly the minimum is admitted. */
  @Test
  void aPoolRegistrationAtTheMinimumCostIsAdmitted() {
    DijkstraLedgerValidator validator = armed(CertState.EMPTY);
    byte[] tx = signed(bodyWithCert(poolRegistrationCert(MIN_POOL_COST)));
    assertDoesNotThrow(() -> validator.validate(DijkstraTx.decodeTransaction(tx)));
  }

  // ---- fixture --------------------------------------------------------------------------------

  /**
   * A Dijkstra validator wired as the magic-164 producer's admission wires it: parameters that
   * carry the network's {@code minPoolCost}, the tip's certificate state, the reward-account view
   * the delegator rule reads, and the registration rules armed.
   */
  private static DijkstraLedgerValidator armed(CertState tip) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(new Transaction.Input(INPUT_ID, 0), new UtxoEntry(INPUT, KEY_CRED, MultiAsset.EMPTY));
    DijkstraLedgerValidator validator =
        new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo.get(input)), pparams());
    validator.setCertState(tip);
    validator.requireCertState();
    validator.setRewardAccounts(
        new RewardAccountView() {
          @Override
          public Accounts lookup(Collection<Credential> credentials) {
            Set<Credential> queried = new LinkedHashSet<>(credentials);
            Map<Credential, Long> resolved = new HashMap<>();
            for (Credential c : queried) {
              if (tip.isStakeRegistered(c)) {
                resolved.put(c, 0L);
              }
            }
            return new Accounts(queried, resolved, 0);
          }

          @Override
          public long accountsVersion() {
            return 0;
          }
        });
    validator.enforceRegistrationRules();
    return validator;
  }

  /** Zero parameters (every size/fee rule inert) except the minimum pool cost under test. */
  private static ProtocolParams pparams() {
    return new ProtocolParams(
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
        CostModels.EMPTY,
        Ratio.ZERO,
        Ratio.ZERO,
        0,
        0,
        0,
        0,
        0,
        0,
        0,
        ProtocolParams.MAX_BLOCK_HEADER_SIZE_UNSET,
        MIN_POOL_COST,
        false, // LED36-1: zero caps, presence unset
        ProtocolParams.REF_SCRIPT_COST_STRIDE, // LED40-1
        ProtocolParams.REF_SCRIPT_COST_MULTIPLIER); // LED40-1
  }

  /** {@code stake_delegation = (2, stake_credential, pool_keyhash)} from the fixture key. */
  private static byte[] delegationCert(byte[] poolId) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(KEY_HASH)
        .writeBytes(poolId)
        .toByteArray();
  }

  /** A minimal {@code pool_registration} (tag 3) operated by the fixture key, at {@code cost}. */
  private static byte[] poolRegistrationCert(long cost) {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(KEY_HASH, 0, rewardAccount, 1, 28);
    return new CborWriter()
        .writeArrayHeader(10)
        .writeUInt(3)
        .writeBytes(KEY_HASH) // operator: the fixture key, so its witness is present
        .writeBytes(filled(32, 0x72)) // vrf keyhash
        .writeUInt(0) // pledge
        .writeUInt(cost)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(1) // margin 1/1
        .writeBytes(rewardAccount)
        .writeTag(258)
        .writeArrayHeader(0) // owners
        .writeArrayHeader(0) // relays
        .writeNull() // metadata
        .toByteArray();
  }

  /** {@code {0: inputs, 1: outputs, 2: fee, 4: [cert]}}; the certificate moves no coin. */
  private static byte[] bodyWithCert(byte[] cert) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(INPUT_ID)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
        .writeUInt(1)
        .writeUInt(INPUT - FEE)
        .writeUInt(2)
        .writeUInt(FEE)
        .writeUInt(4)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeEncoded(cert)
        .toByteArray();
  }

  /** The 3-element Dijkstra envelope with one vkey witness over the body hash. */
  private static byte[] signed(byte[] rawBody) {
    byte[] bodyId = Blake2b.hash256(rawBody);
    byte[] wits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(VKEY)
            .writeBytes(Ed25519.sign(SEED, bodyId))
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(wits)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
