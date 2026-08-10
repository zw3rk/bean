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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.node.BlockValidator;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** H-03 followed-block liveness and the production construction-site pin. */
final class Regression_adversarial_h03_block_cert_wiring {

  @Test
  void validPoolRegistrationStillValidatesWithTheLiveParentState() {
    Transaction.Input in = new Transaction.Input(filled(32, 1), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(in, UtxoEntry.ofCoin(992_000_000L));
    BlockValidator validator =
        new BlockValidator(live, new ProtocolParams(0, 0, 0, 500_000_000L, 0, 0), -1, true);
    validator.setValidationCertStateSource((credentials, pools) -> CertState.EMPTY);
    validator.requireValidationCertState();

    assertEquals(
        List.of(),
        validator.divergences(10, body(registration(in))),
        "wiring the fail-closed rule must preserve valid pool-registration liveness");
  }

  @Test
  void fullNodeMainWiresEveryProductionValidationConstructionSite() throws IOException {
    String source =
        Files.readString(Path.of("src/main/java/com/zw3rk/bean/node/FullNodeMain.java"));
    assertTrue(
        source.contains("mempool.setCertStateSource(ledgerStateTracker::certStateForValidation)"),
        "mempool admission must receive the live certificate snapshot");
    assertTrue(
        source.contains("blockValidator.setValidationCertStateSource(")
            && source.contains("ledgerStateTracker::certStateForValidation"),
        "followed-block LedgerValidator construction must receive targeted certificate state");
    int leiosAt = source.indexOf("new LeiosEbValidatingGate(");
    assertTrue(
        leiosAt >= 0
            && source.indexOf("ledgerStateTracker::certStateForValidation", leiosAt) > leiosAt,
        "the ledger-bearing Leios closure gate must receive the same targeted live source");
    int sourceAt = source.indexOf("mempool.setCertStateSource(");
    int armAt = source.indexOf("mempool.requireCertState()", sourceAt);
    assertTrue(sourceAt >= 0 && armAt > sourceAt, "wire the state before arming fail-closed");
  }

  private static Transaction registration(Transaction.Input in) {
    Certificates certs =
        new Certificates(
            0, 0, true, 0, 0, List.of(new Cert.PoolRegister(filled(28, 0x77), new byte[32], null)));
    return new Transaction(
        Blake2b.hash256(new byte[] {2}),
        List.of(in),
        List.of(new Transaction.Output(filled(29, 0x80), Transaction.Value.ada(490_000_000L))),
        2_000_000L,
        0,
        0,
        certs);
  }

  private static ConwayBlockBody body(Transaction tx) {
    return new ConwayBlockBody(
        List.of(
            new ConwayBlockBody.BlockTransaction(
                tx, new byte[1], new WitnessSet(List.of()), new byte[1], null, true)));
  }

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }
}
