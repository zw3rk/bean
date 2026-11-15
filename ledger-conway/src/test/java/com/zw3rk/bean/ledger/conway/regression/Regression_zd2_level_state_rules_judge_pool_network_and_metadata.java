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

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * ZD2: {@code requireLevelStateRules}, the only state-dependent POOL/GOV entry a Dijkstra
 * hierarchy level reaches, ran neither {@code WrongNetworkPOOL} (POOL Sum 4) nor {@code
 * PoolMedataHashTooBig} (POOL Sum 5), so a level's pool registration skipped both at every level.
 * Both are rules of the one POOL transition ({@code Shelley/Rules/Pool.hs:229-250}, shared by
 * Dijkstra's {@code poolTransition}, {@code Dijkstra/Rules/Pool.hs} at cardano-ledger {@code
 * 9df9f98c}); {@code applyTransaction} and the block path already judge them.
 */
final class Regression_zd2_level_state_rules_judge_pool_network_and_metadata {

  private static final int MAINNET = 1;
  private static final long FUNDED = 10_000_000L;
  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0x01), 0);
  private static final byte[] POOL_ID = filled(28, 0xA7);

  private static byte[] account(int header) {
    byte[] account = filled(29, 0x33);
    account[0] = (byte) header;
    return account;
  }

  private static Cert.PoolRegister.MetadataRef metadata(int hashLength) {
    return new Cert.PoolRegister.MetadataRef("https://pool.example/m.json", filled(hashLength, 9));
  }

  private static Transaction tx(byte[] rewardAccount, Cert.PoolRegister.MetadataRef metadata) {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x55);
    address[0] = (byte) (0x60 | MAINNET);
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
                new Cert.PoolRegister(
                    POOL_ID,
                    filled(32, 0x44),
                    metadata,
                    0,
                    0,
                    0.0,
                    rewardAccount,
                    List.of(),
                    List.of()))),
        Transaction.Collateral.NONE);
  }

  private static LedgerValidator validator() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(FUNDED));
    ProtocolParams pparams =
        new ProtocolParams(
            0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, null, Ratio.ZERO, Ratio.ZERO, 0, 0, 0,
            0, 18);
    LedgerValidator validator = new LedgerValidator(utxo, pparams, MAINNET);
    validator.setCertState(CertState.EMPTY);
    validator.setProtocolMajor(12);
    return validator;
  }

  /** (−) A level whose pool registration names another network's reward account is refused. */
  @Test
  void aLevelRegistrationWithAnotherNetworksRewardAccountIsRefused() {
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator().requireLevelStateRules(tx(account(0xE0), null)));
    assertInstanceOf(
        ConwayApplyTxErr.WrongNetworkPool.class,
        refused.structuredError().orElse(null),
        refused.getMessage());
  }

  /** (−) A level whose pool registration carries a metadata hash over 32 bytes is refused. */
  @Test
  void aLevelRegistrationWithAnOversizedMetadataHashIsRefused() {
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator().requireLevelStateRules(tx(account(0xE1), metadata(33))));
    assertInstanceOf(
        ConwayApplyTxErr.PoolMetadataHashTooBig.class,
        refused.structuredError().orElse(null),
        refused.getMessage());
  }

  /** (+) This network's reward account and a hash of at most 32 bytes register. */
  @Test
  void aWellFormedLevelRegistrationIsAccepted() {
    for (Cert.PoolRegister.MetadataRef metadata :
        new Cert.PoolRegister.MetadataRef[] {metadata(32), metadata(16), null}) {
      assertDoesNotThrow(() -> validator().requireLevelStateRules(tx(account(0xE1), metadata)));
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
