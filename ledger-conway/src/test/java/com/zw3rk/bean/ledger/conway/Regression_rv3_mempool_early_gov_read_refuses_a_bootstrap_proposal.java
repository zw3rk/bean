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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * RV3 review N3-2: the mempool's early phase-1 GOV read (NDC-12) refuses a non-bootstrap proposal
 * at protocol major 9 ahead of the scripts.
 *
 * <p>cardano-ledger {@code a8202cd7f3}: LEDGER runs GOV ({@code Conway/Rules/Ledger.hs:426}) before
 * UTXOW ({@code :445}), whose UTXOS runs the scripts, and {@code processProposal} tests {@code
 * checkBootstrapProposal} first ({@code Conway/Rules/Gov.hs:435-443, 483-484}). So a Plutus
 * transaction at pv 9 that tables a NoConfidence and whose script also fails is reported as {@code
 * DisallowedProposalDuringBootstrap}, not {@code ValidationTagMismatch}. The mempool reaches this
 * for a Plutus transaction only, through its early GOV read; a transaction without Plutus is
 * refused by full validation instead ({@code
 * Regression_rv3_disallowed_proposal_during_bootstrap.theMempoolRefusesANonBootstrapProposalAtMajorNine}).
 */
final class Regression_rv3_mempool_early_gov_read_refuses_a_bootstrap_proposal {

  private static final long MIN_FEE = 1_000L;
  private static final long MAX_MEM = 14_000_000L;
  private static final long MAX_STEPS = 10_000_000_000L;
  private static final long COIN = 3_000_000L;

  /** Fails whenever it runs. */
  private static final String FAILING = "(program 1.0.0 (lam ctx (error)))";

  private static final ProtocolParams PP =
      new ProtocolParams(0, MIN_FEE, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, MAX_MEM, MAX_STEPS);

  private static Mempool mempool(WitnessSet.PlutusScript script, Transaction.Input in, int major) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, Phase2AdmitFixture.scriptLocked(script, COIN));
    utxo.put(collateral(), UtxoEntry.ofCoin(5_000_000L));
    Mempool mempool = new Mempool(utxo, PP, -1, 1L << 26);
    mempool.setPhase2Enforce(true);
    mempool.setProtocolMajor(major);
    return mempool;
  }

  private static Transaction.Input collateral() {
    return Phase2AdmitFixture.input(0xCD, 7);
  }

  /**
   * {@code [body, wits, true, null]}: spends {@code in} with {@code script}, and tables one
   * NoConfidence proposal ({@code [0, reward_account, [3, null], anchor]}, deposit 0).
   */
  private static byte[] plutusTxProposingNoConfidence(
      Transaction.Input in, WitnessSet.PlutusScript script) {
    byte[] address = new byte[29];
    Arrays.fill(address, (byte) 0x11);
    address[0] = (byte) 0x60;
    byte[] rewardAccount = new byte[29];
    Arrays.fill(rewardAccount, (byte) 0x12);
    rewardAccount[0] = (byte) 0xE0;
    byte[] output =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(COIN - MIN_FEE)
            .toByteArray();
    byte[] proposals =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(0) // deposit
            .writeBytes(rewardAccount)
            .writeArrayHeader(2)
            .writeUInt(3) // no_confidence
            .writeNull()
            .writeArrayHeader(2)
            .writeText("https://a.example")
            .writeBytes(new byte[32])
            .toByteArray();
    byte[] body =
        new CborWriter()
            .writeMapHeader(5)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(in.txId())
            .writeUInt(in.index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(output)
            .writeUInt(2)
            .writeUInt(MIN_FEE)
            .writeUInt(13)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(collateral().txId())
            .writeUInt(collateral().index())
            .writeUInt(20)
            .writeEncoded(proposals)
            .toByteArray();
    byte[] redeemers =
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0) // spend
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0) // I 0
            .writeArrayHeader(2)
            .writeUInt(1_000_000L)
            .writeUInt(1_000_000L)
            .toByteArray();
    byte[] wits =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(5)
            .writeEncoded(redeemers)
            .writeUInt(7)
            .writeArrayHeader(1)
            .writeBytes(script.cbor())
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  @Test
  @DisplayName(
      "(-) pv 9, Plutus, failing script: DisallowedProposalDuringBootstrap, before phase 2")
  void theEarlyReadRefusesTheProposalAheadOfTheScripts() {
    WitnessSet.PlutusScript script = Phase2AdmitFixture.v3(FAILING);
    Transaction.Input in = Phase2AdmitFixture.input(0x81, 0);
    Mempool mempool = mempool(script, in, 9);
    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class, mempool.admit(plutusTxProposingNoConfidence(in, script)));
    assertInstanceOf(
        ConwayApplyTxErr.DisallowedProposalDuringBootstrap.class,
        rejected.structured().orElseThrow(),
        rejected.reason());
    assertEquals(0, mempool.size());
  }

  /** (control) At pv 10 the proposal is not judged there, and the script verdict comes first. */
  @Test
  @DisplayName("(control) pv 10, the same tx: the failing script is what is reported")
  void atMajorTenTheScriptVerdictIsReported() {
    WitnessSet.PlutusScript script = Phase2AdmitFixture.v3(FAILING);
    Transaction.Input in = Phase2AdmitFixture.input(0x82, 0);
    Mempool mempool = mempool(script, in, 10);
    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class, mempool.admit(plutusTxProposingNoConfidence(in, script)));
    assertInstanceOf(
        ConwayApplyTxErr.ValidationTagMismatch.class,
        rejected.structured().orElseThrow(),
        rejected.reason());
  }
}
