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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Regression (BEAN-AR-20260818-26, in-scope half) — the phase-2 <b>monitor</b> must cost scripts
 * under the ENACTED protocol major, not the compiled-in constant.
 *
 * <p>BEAN-AR-20260818-41 threaded the enacted major into the enforcing block path ({@code
 * BlockValidator.divergences} → {@code LedgerValidator.setProtocolMajor}) but left {@code
 * phase2Divergences} calling the five-argument {@code Phase2Validator.evaluateScripts}, which keys
 * to {@link Phase2Validator#DEFAULT_PROTOCOL_MAJOR} (PV11). On a pre-PV11 network the monitor
 * therefore costed V1/V2 scripts under the wrong cost-model variant and reported "divergences" bean's
 * own follow path would never produce.
 *
 * <p>Both call sites now read one accessor, so the two halves of the block path can no longer drift
 * apart.
 */
final class Regression_ar26_phase2_monitor_uses_enacted_major {

  @Test
  void anUnwiredValidatorKeepsTheCompiledInDefault() {
    BlockValidator v = new BlockValidator(new HashMap<>(), null, -1);

    assertEquals(
        Phase2Validator.DEFAULT_PROTOCOL_MAJOR,
        v.enactedProtocolMajorOrDefault(),
        "an unwired path must stay byte-identical to before the threading");
  }

  @Test
  void aWiredSourceSuppliesTheEnactedMajorAndFallsBackWhenItReadsNull() {
    BlockValidator v = new BlockValidator(new HashMap<>(), null, -1);

    v.setEnactedProtocolMajor(() -> 10);
    assertEquals(10, v.enactedProtocolMajorOrDefault(), "the wired enacted major wins");

    // The served pparams may not be readable yet (boot, or an empty array): fail back to the
    // constant rather than to a guess.
    v.setEnactedProtocolMajor(() -> null);
    assertEquals(
        Phase2Validator.DEFAULT_PROTOCOL_MAJOR,
        v.enactedProtocolMajorOrDefault(),
        "an unreadable source falls back to the constant, never to a fabricated version");
  }

  /**
   * The behavioural half: running the phase-2 monitor over a Plutus-bearing block must CONSULT the
   * enacted-major source. Before the fix the monitor never read it — the constant was compiled into
   * the five-argument overload — so this counter stayed at zero.
   */
  @Test
  void thePhase2MonitorReadsTheEnactedMajorSource() {
    AtomicInteger reads = new AtomicInteger();
    BlockValidator v = new BlockValidator(new HashMap<>(), null, -1);
    v.setEnactedProtocolMajor(
        () -> {
          reads.incrementAndGet();
          return 10;
        });

    v.phase2Divergences(plutusBearingBlock());

    assertTrue(
        reads.get() > 0,
        "the phase-2 monitor must ask for the enacted protocol major before costing a script");
  }

  /**
   * A Plutus-bearing block: tx1 creates a script-locked output, tx2 spends it with a redeemer, so
   * {@code witnessSet().hasPlutus()} is true and the monitor evaluates.
   */
  private static ConwayBlockBody plutusBearingBlock() {
    WitnessSet.PlutusScript validator =
        new WitnessSet.PlutusScript(
            WitnessSet.PlutusScript.Language.V3, HexFormat.of().parseHex("010100248001"));
    byte[] scriptAddr = new byte[29];
    scriptAddr[0] = 0x50; // enterprise, script-payment, testnet
    System.arraycopy(validator.scriptHash(), 0, scriptAddr, 1, 28);

    byte[] tx1Id = Blake2b.hash256(new byte[] {0x26, 1});
    Transaction tx1 =
        new Transaction(
            tx1Id,
            List.of(new Transaction.Input(filled(32, 0x0A), 0)),
            List.of(new Transaction.Output(scriptAddr, Transaction.Value.ada(2_000_000))),
            0);
    byte[] tx2Id = Blake2b.hash256(new byte[] {0x26, 2});
    Transaction tx2 =
        new Transaction(
            tx2Id,
            List.of(new Transaction.Input(tx1Id, 0)),
            List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(1_000_000))),
            0);
    WitnessSet ws2 =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(validator),
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND,
                    0,
                    new byte[0],
                    new byte[] {0x00},
                    100_000_000,
                    100_000_000)));
    return new ConwayBlockBody(List.of(blockTx(tx1), blockTxWith(tx2, ws2)));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx) {
    return blockTxWith(tx, new WitnessSet(List.of()));
  }

  private static ConwayBlockBody.BlockTransaction blockTxWith(Transaction tx, WitnessSet ws) {
    return new ConwayBlockBody.BlockTransaction(tx, filled(10, 0), ws, filled(10, 0), null, true);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
