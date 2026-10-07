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

import static com.zw3rk.bean.node.Regression_cbd_indefinite_record_block_path.bytes;
import static com.zw3rk.bean.node.Regression_cbd_indefinite_record_block_path.conwayBlock;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.node.replay.MultiEraStakingReplay;
import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * CBD T2-B, blast radius of the certificate fold readers ({@code StakeDelegationCerts.fromTxBody},
 * {@code DelegationCerts.fromTxBody}). One Conway block carries a transaction whose first
 * certificate, {@code stake_vote_deleg_cert} {@code [10, stake_credential, pool, drep]}, is spelled
 * as an indefinite-length array, followed by a second, definite one. Every production fold that
 * reads the body (the live sigma fold, the governance fold, the from-genesis replay) must keep
 * both: a reader that leaves the break unread ends the certificate list one record too soon and
 * loses the second delegation. Each is run beside its definite twin. Hand-built bytes; the shape of
 * the dataset's {@code conway:certificate} samples.
 */
final class IndefiniteCertificateFoldCallersTest {

  private static final byte[] STAKER_1 = bytes(0x31, 28);
  private static final byte[] STAKER_2 = bytes(0x32, 28);
  private static final byte[] POOL = bytes(0x41, 28);
  private static final byte[] DREP = bytes(0x51, 28);

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  /** {@code {0: [], 1: [], 2: 0, 4: [cert_1, cert_2]}}, the first certificate spelled as asked. */
  private static byte[] body(boolean indefinite) {
    String cred1 = "8200581c" + hex(STAKER_1);
    String cred2 = "8200581c" + hex(STAKER_2);
    String drep = "8200581c" + hex(DREP);
    String pool = "581c" + hex(POOL);
    String first =
        indefinite
            ? "9f0a" + cred1 + pool + drep + "ff"
            : "840a" + cred1 + pool + drep;
    String second = "840a" + cred2 + pool + drep;
    return HexFormat.of().parseHex("a4" + "00" + "80" + "01" + "80" + "0200" + "04" + "82" + first + second);
  }

  private static byte[] block(boolean indefinite) {
    return conwayBlock(7, 2000, bytes(6, 32), new RawTx(body(indefinite), new byte[] {(byte) 0xa0}, null, true))
        .raw();
  }

  private static final LedgerPoint POINT = new LedgerPoint(2000, bytes(1, 32));

  @Test
  void theLiveSigmaFoldKeepsBothDelegations() {
    for (boolean indefinite : new boolean[] {true, false}) {
      LedgerStateTracker tracker = new LedgerStateTracker();
      tracker.applyBlock(POINT, block(indefinite));
      Optional<String> expected = Optional.of(hex(POOL));
      assertEquals(expected, tracker.ledgerState().delegatedPool(Credential.keyHash(STAKER_1)));
      assertEquals(
          expected,
          tracker.ledgerState().delegatedPool(Credential.keyHash(STAKER_2)),
          "the certificate after the indefinite one is kept (indefinite=" + indefinite + ")");
    }
  }

  @Test
  void theGovernanceFoldKeepsBothVoteDelegations() {
    for (boolean indefinite : new boolean[] {true, false}) {
      GovernanceTracker tracker = new GovernanceTracker();
      tracker.applyBlock(POINT, block(indefinite));
      DRep expected = new DRep.Credentialed(Credential.keyHash(DREP));
      assertEquals(
          expected,
          tracker.delegationState().delegationOf(Credential.keyHash(STAKER_1)).orElseThrow());
      assertEquals(
          expected,
          tracker.delegationState().delegationOf(Credential.keyHash(STAKER_2)).orElseThrow(),
          "indefinite=" + indefinite);
    }
  }

  @Test
  void theFromGenesisReplayKeepsBothDelegations() {
    for (boolean indefinite : new boolean[] {true, false}) {
      LedgerState state = new LedgerState();
      MultiEraStakingReplay.applyBlock(state, block(indefinite));
      Optional<String> expected = Optional.of(hex(POOL));
      assertEquals(expected, state.delegatedPool(Credential.keyHash(STAKER_1)));
      assertEquals(expected, state.delegatedPool(Credential.keyHash(STAKER_2)), "indefinite=" + indefinite);
      assertEquals(0, state.sigmaFoldCensus().total(), "no transaction was dropped");
      assertTrue(state.sigmaFoldCensus().clean());
    }
  }
}
