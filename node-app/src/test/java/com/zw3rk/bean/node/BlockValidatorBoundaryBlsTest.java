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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationRule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.testkit.TestAddresses;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Ordinary {@link BlockValidator} legs crossing an epoch boundary must judge W49 BLS key
 * uniqueness against {@code boundary.bls} (the ticked boundary state), not the stale pre-boundary
 * {@code poolBlsKeyHashSource}.
 */
final class BlockValidatorBoundaryBlsTest {

  private static final HexFormat HEX = HexFormat.of();

  private static final long POOL_DEPOSIT = 500_000_000L;
  private static final long FEE = 2_000_000L;
  private static final long OUTPUT = 490_000_000L;
  private static final long INPUT_COIN = OUTPUT + FEE;
  private static final ProtocolParams PP = new ProtocolParams(0, 0, 0, POOL_DEPOSIT, 0, 0);

  private static final byte[] POOL_A = filled(28, 0x11);
  private static final byte[] POOL_B = filled(28, 0x22);
  private static final byte[] VRF = filled(32, 0x44);
  private static final byte[] BLS_KEY = filled(192, 0xBB);
  private static final byte[] BLS_POP = filled(96, 0xCC);
  private static final String HEX_A = HEX.formatHex(POOL_A);
  private static final String HEX_B = HEX.formatHex(POOL_B);
  private static final String BLS_HASH = HEX.formatHex(Blake2b.hash256(BLS_KEY));

  private static final long LEG_SLOT = 5_000L;
  private static final byte[] LEG_HASH = filled(32, 0x55);

  private String priorEnforce;

  @BeforeEach
  void armW49AndVerifier() {
    priorEnforce = System.getProperty(MonitoredRule.POOL_BLS_DUPLICATE.property());
    System.clearProperty(MonitoredRule.POOL_BLS_DUPLICATE.property());
    LeiosPrototype.resetForTesting();
    LeiosPrototype.arm(LeiosPrototype.W49);
    LeiosKeyRegistrationRule.install(identityVerifier());
  }

  @AfterEach
  void reset() {
    LeiosPrototype.resetForTesting();
    LeiosKeyRegistrationRule.resetForTesting();
    if (priorEnforce == null) {
      System.clearProperty(MonitoredRule.POOL_BLS_DUPLICATE.property());
    } else {
      System.setProperty(MonitoredRule.POOL_BLS_DUPLICATE.property(), priorEnforce);
    }
  }

  @Test
  void boundaryReleaseSuppressesStaleLiveOwnerOnOrdinaryBlockPath() {
    System.setProperty(MonitoredRule.POOL_BLS_DUPLICATE.property(), "true");
    Transaction.Input in = new Transaction.Input(filled(32, 0x01), 0);
    // Live pre-boundary source still attributes BLS_HASH to POOL_A; ticked boundary released it.
    BlockValidator validator =
        validator(
            in,
            (hash, excl) ->
                BLS_HASH.equals(hash) && !HEX_A.equals(excl)
                    ? Optional.of(HEX_A)
                    : Optional.empty(),
            tickedSource(Map.of(new TickedLedgerView.BlsQuery(BLS_HASH, HEX_B), Optional.empty())));

    boolean accepted = validator.check(LEG_SLOT, LEG_HASH, blockWithPoolReg(in));
    assertTrue(accepted, "ticked release at epoch boundary must not be rejected by stale live BLS");
    assertEquals(0L, validator.monitoredDivergenceCount(MonitoredRule.POOL_BLS_DUPLICATE));
  }

  @Test
  void boundaryOwnerDetectsDuplicateEvenWhenLiveSourceIsEmpty() {
    Transaction.Input in = new Transaction.Input(filled(32, 0x02), 0);
    // Live source reports nobody, but ticked boundary reports POOL_A owns BLS_HASH.
    BlockValidator counted =
        validator(
            in,
            (hash, excl) -> Optional.empty(),
            tickedSource(Map.of(new TickedLedgerView.BlsQuery(BLS_HASH, HEX_B), Optional.of(HEX_A))));
    assertTrue(counted.check(LEG_SLOT, LEG_HASH, blockWithPoolReg(in)), "monitor posture keeps block");
    assertEquals(1L, counted.monitoredDivergenceCount(MonitoredRule.POOL_BLS_DUPLICATE));

    System.setProperty(MonitoredRule.POOL_BLS_DUPLICATE.property(), "true");
    Transaction.Input in2 = new Transaction.Input(filled(32, 0x03), 0);
    BlockValidator enforced =
        validator(
            in2,
            (hash, excl) -> Optional.empty(),
            tickedSource(Map.of(new TickedLedgerView.BlsQuery(BLS_HASH, HEX_B), Optional.of(HEX_A))));
    com.zw3rk.bean.ledger.conway.ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> enforced.check(LEG_SLOT, LEG_HASH, blockWithPoolReg(in2)),
            "enforced boundary duplicate rejects");
    assertTrue(rejected.getMessage().contains("BlsKeyAlreadyRegistered"), rejected.getMessage());
    assertTrue(rejected.getMessage().contains("POOL_BLS_DUPLICATE"), rejected.getMessage());
  }

  private static BlockValidator validator(
      Transaction.Input in,
      LedgerValidator.PoolBlsKeyHashSource liveBls,
      TickedLedgerView.Source tickedSource) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, UtxoEntry.ofCoin(INPUT_COIN));
    BlockValidator v = new BlockValidator(utxo, PP, 0, true);
    CertState certs = certsWithDeposit(HEX_B);
    v.setValidationCertStateSource((credentials, pools) -> certs);
    v.setGovStateSource(() -> com.zw3rk.bean.ledger.conway.GovState.EMPTY);
    v.setEpochOfSlot(slot -> 5L);
    v.setEnactedProtocolMajor(() -> 11);
    v.setPoolBlsKeyHashSource(liveBls);
    v.setTickedLedger(tickedSource);
    return v;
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

  private static TickedLedgerView.Source tickedSource(
      Map<TickedLedgerView.BlsQuery, Optional<String>> blsOwners) {
    CertState certs = certsWithDeposit(HEX_B);
    return new TickedLedgerView.Source() {
      @Override
      public long currentEpoch() {
        return 4L;
      }

      @Override
      public Optional<TickedLedgerView> tickedView(TickedLedgerView.Request request) {
        return Optional.of(
            new TickedLedgerView(
                4L,
                5L,
                new RewardAccountView.Accounts(Set.of(), Map.of(), 0L, Set.of()),
                certs,
                Map.of(),
                blsOwners,
                OptionalLong.empty(),
                false,
                Set.of(),
                false));
      }

      @Override
      public Set<String> poolsChangedAtBoundary(long epoch) {
        return Set.of();
      }
    };
  }

  private static ConwayBlockBody blockWithPoolReg(Transaction.Input in) {
    byte[] leiosSlot = PoolParameters.encodeBlsKeyW49(BLS_KEY, BLS_POP);
    Cert.PoolRegister reg =
        new Cert.PoolRegister(
            POOL_B,
            VRF,
            null,
            0L,
            0L,
            0.0,
            null,
            List.of(),
            List.of(),
            null,
            null,
            Optional.of(leiosSlot));
    byte[] txId = Blake2b.hash256(in.txId());
    Transaction tx =
        new Transaction(
            txId,
            List.of(in),
            List.of(new Transaction.Output(TestAddresses.enterprise(0x00), Transaction.Value.ada(OUTPUT))),
            FEE,
            0,
            0,
            new Certificates(0, 0, true, 0, 0, List.of(reg)),
            new Transaction.Collateral(List.of(), null, 0),
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of());
    byte[] emptyMap = new byte[] {(byte) 0xa0};
    return new ConwayBlockBody(
        List.of(
            new ConwayBlockBody.BlockTransaction(
                tx, emptyMap, new WitnessSet(List.of()), emptyMap, null, true)));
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

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
