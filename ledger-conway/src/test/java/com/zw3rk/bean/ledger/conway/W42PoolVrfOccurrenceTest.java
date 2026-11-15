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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * W42-7-R1 ({@code 9df9f98c} {@code Dijkstra/Rules/Pool.hs:265-274}). A re-registration of a VRF
 * that is the pool's own active or future key must occur exactly once. A new VRF must be absent.
 * Below W42 the active-key exemption stays.
 */
final class W42PoolVrfOccurrenceTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final long POOL_DEPOSIT = 500_000_000L;
  private static final long FEE = 2_000_000L;
  private static final long OUTPUT = 490_000_000L;
  private static final ProtocolParams PP = new ProtocolParams(0, 0, 0, POOL_DEPOSIT, 0, 0);

  private static final byte[] POOL_A = filled(28, 0x11);
  private static final byte[] POOL_B = filled(28, 0x22);
  private static final byte[] POOL_C = filled(28, 0x33);
  private static final byte[] VRF_K = filled(32, 0xAA);
  private static final byte[] VRF_K2 = filled(32, 0xBB);
  private static final String HEX_A = HEX.formatHex(POOL_A);
  private static final String HEX_B = HEX.formatHex(POOL_B);
  private static final String HEX_K = HEX.formatHex(VRF_K);
  private static final String HEX_K2 = HEX.formatHex(VRF_K2);

  @Test
  void admissionAndForgeRefuseASharedActiveKeyUnderW42() {
    LedgerState ls = twoHolders();
    assertEquals(2, ls.poolVrfKeyHashOccurrences(HEX_K, Set.of()));
    Transaction tx = registration(POOL_A, VRF_K, 0x01, OUTPUT);
    int[] calls = new int[1];
    LedgerValidator v =
        validator(ls, activeOf(HEX_A, HEX_K), tx, OUTPUT + FEE, LeiosPrototype.W42, calls);
    ValidationException forged =
        assertThrows(ValidationException.class, () -> v.requireLevelStateRules(tx));
    assertOccurrence(forged, POOL_A, VRF_K);
    ValidationException admitted =
        assertThrows(
            ValidationException.class, () -> v.applyTransaction(tx, new WitnessSet(List.of())));
    assertOccurrence(admitted, POOL_A, VRF_K);
    assertTrue(admitted.getMessage().contains("occurs 2"));
    assertTrue(admitted.getMessage().contains("expected 1"));
    assertTrue(calls[0] > 0, "the W42 rule asks the source for a count");
  }

  @Test
  void admissionAcceptsASharedActiveKeyBelowW42() {
    Transaction tx = registration(POOL_A, VRF_K, 0x02, OUTPUT);
    LedgerValidator v =
        validator(
            twoHolders(),
            activeOf(HEX_A, HEX_K),
            tx,
            OUTPUT + FEE,
            LeiosPrototype.NONE,
            new int[1]);
    assertDoesNotThrow(() -> v.applyTransaction(tx, new WitnessSet(List.of())));
  }

  @Test
  void admissionAcceptsASoleHoldersOwnKeyUnderW42() {
    LedgerState ls = new LedgerState();
    register(ls, POOL_A, VRF_K);
    assertEquals(1, ls.poolVrfKeyHashOccurrences(HEX_K, Set.of()));
    assertEquals(0, ls.poolVrfKeyHashOccurrences(HEX_K, Set.of(HEX_A)));
    Transaction tx = registration(POOL_A, VRF_K, 0x03, OUTPUT);
    LedgerValidator v =
        validator(ls, activeOf(HEX_A, HEX_K), tx, OUTPUT + FEE, LeiosPrototype.W42, new int[1]);
    assertDoesNotThrow(() -> v.requireLevelStateRules(tx));
    assertDoesNotThrow(() -> v.applyTransaction(tx, new WitnessSet(List.of())));
  }

  @Test
  void theBlockPathCountsASharedActiveKeyUnderW42AndAppliesIt() {
    Transaction tx = registration(POOL_A, VRF_K, 0x04, OUTPUT);
    LedgerValidator v =
        validator(
            twoHolders(), activeOf(HEX_A, HEX_K), tx, OUTPUT + FEE, LeiosPrototype.W42, new int[1]);
    assertDoesNotThrow(() -> v.applyBlockTransaction(block(tx), 0L));
    assertEquals(1, v.monitoredDivergenceCount(MonitoredRule.LEIOS_POOL_VRF_OCCURRENCE));
    assertEquals(0, v.monitoredDivergenceCount(MonitoredRule.POOL_VRF_DUPLICATE));
  }

  @Test
  void theBlockPathRejectsASharedActiveKeyWhenTheOccurrenceRuleIsEnforced() {
    Transaction tx = registration(POOL_A, VRF_K, 0x05, OUTPUT);
    LedgerValidator v =
        validator(
            twoHolders(), activeOf(HEX_A, HEX_K), tx, OUTPUT + FEE, LeiosPrototype.W42, new int[1]);
    v.setBlockEnforce(MonitoredRule.LEIOS_POOL_VRF_OCCURRENCE, true);
    ValidationException rejected =
        assertThrows(ValidationException.class, () -> v.applyBlockTransaction(block(tx), 0L));
    assertOccurrence(rejected, POOL_A, VRF_K);
  }

  @Test
  void theBlockPathAcceptsASharedActiveKeyBelowW42WithoutCounting() {
    Transaction tx = registration(POOL_A, VRF_K, 0x06, OUTPUT);
    LedgerValidator v =
        validator(
            twoHolders(),
            activeOf(HEX_A, HEX_K),
            tx,
            OUTPUT + FEE,
            LeiosPrototype.NONE,
            new int[1]);
    assertDoesNotThrow(() -> v.applyBlockTransaction(block(tx), 0L));
    assertEquals(0, v.monitoredDivergenceCount(MonitoredRule.POOL_VRF_DUPLICATE));
    assertEquals(0, v.monitoredDivergenceCount(MonitoredRule.LEIOS_POOL_VRF_OCCURRENCE));
  }

  @Test
  void aSharedKeyStaysTakenAfterOneHolderMovesAndTheBoundaryPasses() {
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(LeiosPrototype.W42);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of(), Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 300L);
    register(s, POOL_A, VRF_K);
    register(s, POOL_B, VRF_K);
    assertEquals(2, s.poolVrfKeyHashOccurrences(HEX_K, Set.of()));
    register(s, POOL_A, VRF_K2);
    s.tickEpoch();
    assertArrayEquals(VRF_K2, s.poolVrfKeyHash(HEX_A).orElseThrow());
    assertEquals(1, s.poolVrfKeyHashOccurrences(HEX_K, Set.of()));
    assertEquals(0, s.poolVrfKeyHashOccurrences(HEX_K, Set.of(HEX_B)));
    Transaction tx = registration(POOL_C, VRF_K, 0x07, OUTPUT);
    LedgerValidator v =
        validator(
            s, CertState.EMPTY, tx, OUTPUT + FEE + POOL_DEPOSIT, LeiosPrototype.W42, new int[1]);
    ValidationException rejected =
        assertThrows(
            ValidationException.class, () -> v.applyTransaction(tx, new WitnessSet(List.of())));
    assertOccurrence(rejected, POOL_C, VRF_K);
    assertTrue(rejected.getMessage().contains("occurs 1"));
    assertTrue(rejected.getMessage().contains("expected 0"));
  }

  @Test
  void anOwnFutureKeyWithOneReferenceIsAllowedUnderW42AndRefusedBelow() {
    LedgerState empty = new LedgerState();
    CertState staged =
        new CertState(
            Map.of(),
            Map.of(),
            Map.of(HEX_A, POOL_DEPOSIT),
            Map.of(),
            Map.of(),
            Map.of(HEX_A, HEX_K),
            Map.of(HEX_A, HEX_K2));
    Transaction tx = registration(POOL_A, VRF_K2, 0x08, OUTPUT);
    LedgerValidator w42 =
        validator(empty, staged, tx, OUTPUT + FEE, LeiosPrototype.W42, new int[1]);
    assertDoesNotThrow(() -> w42.requireLevelStateRules(tx));
    assertDoesNotThrow(() -> w42.applyTransaction(tx, new WitnessSet(List.of())));
    LedgerValidator w36 =
        validator(empty, staged, tx, OUTPUT + FEE, LeiosPrototype.NONE, new int[1]);
    ValidationException rejected =
        assertThrows(ValidationException.class, () -> w36.requireLevelStateRules(tx));
    assertTrue(rejected.getMessage().contains("VRFKeyHashAlreadyRegistered"));
  }

  private static void assertOccurrence(ValidationException rejected, byte[] pool, byte[] vrf) {
    ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered err =
        assertInstanceOf(
            ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered.class,
            rejected.structuredError().orElseThrow());
    assertTrue(Arrays.equals(pool, err.poolKeyHash()));
    assertTrue(Arrays.equals(vrf, err.vrfKeyHash()));
    assertTrue(rejected.getMessage().contains("VRFKeyHashAlreadyRegistered"));
  }

  private static LedgerState twoHolders() {
    LedgerState ls = new LedgerState();
    register(ls, POOL_A, VRF_K);
    register(ls, POOL_B, VRF_K);
    return ls;
  }

  private static void register(LedgerState s, byte[] pool, byte[] vrf) {
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRegistration(pool, vrf, poolParams())),
            List.of()));
  }

  private static PoolParameters poolParams() {
    return new PoolParameters(0L, 0L, Ratio.ZERO, Credential.keyHash(filled(28, 0x44)), List.of());
  }

  private static CertState activeOf(String poolHex, String vrfHex) {
    return new CertState(
        Map.of(),
        Map.of(),
        Map.of(poolHex, POOL_DEPOSIT),
        Map.of(),
        Map.of(),
        Map.of(poolHex, vrfHex),
        Map.of());
  }

  private static LedgerValidator validator(
      LedgerState ls,
      CertState certs,
      Transaction tx,
      long inputCoin,
      LeiosPrototype prototype,
      int[] occurrenceCalls) {
    LedgerValidator v = new LedgerValidator(utxoWith(tx.inputs().get(0), inputCoin), PP);
    v.setCertState(certs);
    v.setProtocolMajor(11);
    v.setWithdrawalPrototype(prototype);
    v.setPoolVrfKeyHashSource(
        new LedgerValidator.PoolVrfKeyHashSource() {
          @Override
          public Optional<String> owner(String vrfHex, String excludePoolIdHex) {
            return ls.poolVrfKeyHashOwner(vrfHex, excludePoolIdHex);
          }

          @Override
          public int occurrencesExcluding(String vrfHex, Set<String> excludePoolIds) {
            occurrenceCalls[0]++;
            return ls.poolVrfKeyHashOccurrences(vrfHex, excludePoolIds);
          }
        });
    return v;
  }

  private static Transaction registration(byte[] pool, byte[] vrf, int fill, long outputCoin) {
    Certificates certs =
        new Certificates(0, 0, true, 0, 0, List.of(new Cert.PoolRegister(pool, vrf)));
    Transaction.Input spent = new Transaction.Input(filled(32, fill), 0);
    return new Transaction(
        filled(32, 0x40 + fill),
        List.of(spent),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(outputCoin))),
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
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
