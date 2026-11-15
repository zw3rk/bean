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

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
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
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * WS64 item 1: {@link BlockValidator#check(long, byte[], ConwayBlockBody)} carries the block's
 * identity (hash, slot, era) and the rejection's cause + kill-switch in the {@link
 * ValidationException} it throws, instead of the pre-WS64 bare {@code "adopted block fails phase-1
 * at slot N"}. {@link BlockValidator#lastRejectionCause()} is the structured counterpart the follow
 * loop's forensics catch reads directly (never by parsing the message).
 */
final class Regression_ws64_block_validator_rejection_cause {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Output out(long coin) {
    return new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(coin));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, true);
  }

  @Test
  void beforeAnyCheckTheCauseIsEmpty() {
    BlockValidator v = new BlockValidator(new HashMap<>(), null, -1);
    assertTrue(v.lastRejectionCause().isEmpty());
  }

  @Test
  void aBaselineRejectionReportsThePhase1BaselineCauseAndTheGeneralSwitch() {
    Transaction.Input ghost = new Transaction.Input(filled(32, 0xFF), 0);
    Transaction tx = new Transaction(filled(32, 2), List.of(ghost), List.of(out(1000)), 0);
    ConwayBlockBody body = new ConwayBlockBody(List.of(blockTx(tx)));
    byte[] blockHash = filled(32, 0x77);

    BlockValidator enforcing = new BlockValidator(new HashMap<>(), null, -1, true);
    ValidationException rejected =
        assertThrows(ValidationException.class, () -> enforcing.check(10, blockHash, body));

    assertEquals(
        BlockValidator.PHASE1_BASELINE_CAUSE, enforcing.lastRejectionCause().orElseThrow());
    assertTrue(
        BlockValidator.killSwitchPropertyFor(BlockValidator.PHASE1_BASELINE_CAUSE).isEmpty(),
        "a baseline rule has no per-rule switch, only the general one");
    assertTrue(
        rejected.getMessage().contains(HexFormat.of().formatHex(blockHash)), rejected.getMessage());
    assertTrue(rejected.getMessage().contains("slot=10"), rejected.getMessage());
    assertTrue(
        rejected.getMessage().contains(BlockValidator.GENERAL_KILL_SWITCH), rejected.getMessage());
  }

  @Test
  void theTwoArgOverloadReportsAnUnknownBlockRatherThanOmittingIt() {
    Transaction.Input ghost = new Transaction.Input(filled(32, 0xFE), 0);
    Transaction tx = new Transaction(filled(32, 3), List.of(ghost), List.of(out(1000)), 0);
    ConwayBlockBody body = new ConwayBlockBody(List.of(blockTx(tx)));

    BlockValidator enforcing = new BlockValidator(new HashMap<>(), null, -1, true);
    ValidationException rejected =
        assertThrows(ValidationException.class, () -> enforcing.check(10, body));
    assertTrue(rejected.getMessage().contains("block=unknown"), rejected.getMessage());
  }

  private static WitnessSet.PlutusScript trivialV3Validator() {
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3, HexFormat.of().parseHex("450101002499"));
  }

  @Test
  void aPhase2RejectionReportsThePhase2CauseAndItsOwnSwitch() {
    // Same shape as BlockValidatorTest#phase2EnforceHaltsOnAnIsValidDivergence (HE-C6): a trivial
    // V3 validator SUCCEEDS, but the spending tx is marked is_valid=false — a phase-2 divergence
    // bean's recomputed verdict disagrees with.
    WitnessSet.PlutusScript validator = trivialV3Validator();
    byte[] scriptAddr = new byte[29];
    scriptAddr[0] = 0x50; // enterprise, script-payment, testnet
    System.arraycopy(validator.scriptHash(), 0, scriptAddr, 1, 28);

    byte[] tx1Id = com.zw3rk.bean.crypto.Blake2b.hash256(new byte[] {11});
    Transaction tx1 =
        new Transaction(
            tx1Id,
            List.of(new Transaction.Input(filled(32, 0x0A), 0)),
            List.of(new Transaction.Output(scriptAddr, Transaction.Value.ada(2_000_000))),
            0);
    byte[] tx2Id = com.zw3rk.bean.crypto.Blake2b.hash256(new byte[] {12});
    Transaction tx2 =
        new Transaction(
            tx2Id, List.of(new Transaction.Input(tx1Id, 0)), List.of(out(1_000_000)), 0);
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
    // tx2 marked is_valid=FALSE despite the validator succeeding → a phase-2 divergence.
    ConwayBlockBody.BlockTransaction bt2 =
        new ConwayBlockBody.BlockTransaction(tx2, filled(10, 0), ws2, filled(10, 0), null, false);
    ConwayBlockBody body = new ConwayBlockBody(List.of(blockTx(tx1), bt2));

    BlockValidator enforcing = new BlockValidator(new HashMap<>(), null, -1);
    enforcing.setPhase2Enforce(true);
    ValidationException rejected =
        assertThrows(ValidationException.class, () -> enforcing.check(10, body));
    assertEquals(BlockValidator.PHASE2_CAUSE, enforcing.lastRejectionCause().orElseThrow());
    assertTrue(
        rejected.getMessage().contains(BlockValidator.PHASE2_ENFORCE_PROPERTY),
        rejected.getMessage());
  }

  @Test
  void killSwitchPropertyLooksUpEveryKnownCauseCorrectly() {
    assertEquals(
        Optional.of(MonitoredRule.TREASURY_VALUE.property()),
        BlockValidator.killSwitchPropertyFor(MonitoredRule.TREASURY_VALUE.name()));
    assertEquals(
        Optional.of(LedgerValidator.SCRIPT_INTEGRITY_BLOCK_ENFORCE),
        BlockValidator.killSwitchPropertyFor(LedgerValidator.SCRIPT_INTEGRITY_CAUSE));
    assertTrue(
        BlockValidator.killSwitchPropertyFor(BlockValidator.PHASE1_BASELINE_CAUSE).isEmpty());
    assertTrue(BlockValidator.killSwitchPropertyFor(BlockValidator.PHASE2_CAUSE).isEmpty());
    assertTrue(BlockValidator.killSwitchPropertyFor("HEADER").isEmpty());
    assertTrue(BlockValidator.killSwitchPropertyFor(null).isEmpty());
    assertTrue(BlockValidator.killSwitchPropertyFor("not-a-real-cause").isEmpty());
  }

  @Test
  void anEnforcedMonitoredRuleNamesItselfAsTheCause() {
    long treasury = 1_500_000_000_000_000L;
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(spent, UtxoEntry.ofCoin(10_000_000L));
    Transaction tx =
        new Transaction(
            filled(32, 0x5A),
            List.of(spent),
            List.of(out(10_000_000L)),
            0,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(), null, 0),
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            treasury - 1, // declares the WRONG treasury
            List.of(),
            List.of());
    ConwayBlockBody body = new ConwayBlockBody(List.of(blockTx(tx)));

    BlockValidator enforcing = new BlockValidator(live, null, -1, true);
    enforcing.setTreasury(epoch -> OptionalLong.of(treasury));
    enforcing.setEpochOfSlot(slot -> 0L);
    String property = MonitoredRule.TREASURY_VALUE.property();
    System.setProperty(property, "true");
    try {
      // LedgerValidator reads MonitoredRule.enforcementConfigured() (the system property) once per
      // construction, and BlockValidator.divergencesOver builds a fresh LedgerValidator per
      // check(),
      // so setting the property before check() is enough — no instance-level setter exists on
      // BlockValidator (every TREASURY_VALUE-enforcement test lives at the LedgerValidator layer;
      // this one proves the wiring THROUGH BlockValidator.check() attributes the cause correctly).
      ValidationException rejected =
          assertThrows(ValidationException.class, () -> enforcing.check(10, body));
      assertEquals(
          MonitoredRule.TREASURY_VALUE.name(), enforcing.lastRejectionCause().orElseThrow());
      assertTrue(rejected.getMessage().contains(property), rejected.getMessage());
    } finally {
      System.clearProperty(property);
    }
  }
}
