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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * CONS-2: phase-1 validation of an adopted block's transactions against the live UTxO. A block
 * whose tx spends a non-existent input (e.g. a fabricated/double-spending block from a malicious
 * peer) is a divergence; a block of valid txs is not.
 */
final class BlockValidatorTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A script-locked output (header 0x10) — spendable without a vkey witness, to focus on inputs.
   */
  private static Transaction.Output out(long coin) {
    return new Transaction.Output(
        com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(coin));
  }

  private static final byte[] SEED = filled(32, 0x01);

  /** {@code tx} with no witnesses but a ring signature per key voter it has (RV1). */
  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx) {
    return blockTxWith(tx, MempoolTxs.voterSignatures(tx));
  }

  private static ConwayBlockBody.BlockTransaction blockTxWith(Transaction tx, WitnessSet ws) {
    return new ConwayBlockBody.BlockTransaction(tx, filled(10, 0), ws, filled(10, 0), null, true);
  }

  private static ConwayBlockBody.BlockTransaction blockTxInvalid(Transaction tx, WitnessSet ws) {
    return new ConwayBlockBody.BlockTransaction(tx, filled(10, 0), ws, filled(10, 0), null, false);
  }

  /** A ProtocolParams that sets only govActionDeposit (for the GOV proposal-deposit check). */
  private static ProtocolParams govDeposit(long deposit) {
    return new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, deposit);
  }

  /**
   * A governance tx submitting the given proposals (mirrors LedgerValidatorTest.txWithProposals).
   */
  private static Transaction txWithProposals(
      byte[] txId,
      List<Transaction.Input> inputs,
      List<Transaction.Output> outputs,
      long fee,
      List<Governance.ProposalProcedure> proposals) {
    return new Transaction(
        txId,
        inputs,
        outputs,
        fee,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        true,
        new Governance.TxGovernance(proposals, Map.of()));
  }

  /** A governance tx casting the given votes (no proposals). */
  private static Transaction txWithVotes(
      byte[] txId,
      List<Transaction.Input> inputs,
      List<Transaction.Output> outputs,
      long fee,
      Map<Governance.Voter, Map<Governance.GovActionId, Governance.Vote>> votes) {
    return new Transaction(
        txId,
        inputs,
        outputs,
        fee,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        true,
        new Governance.TxGovernance(List.of(), votes));
  }

  @Test
  void governanceDivergencesDetectVoteOnUnknownActionMonitorOnly() {
    // HE-B3: a vote on a gov-action id bean has never seen tabled is GovActionsDoNotExist —
    // detected
    // monitor-only (a catch-up follower can legitimately lag the chain's proposals, so it must
    // never
    // halt an enforce-mode follower).
    Governance.GovActionId tabledId = new Governance.GovActionId(filled(32, 0x01), 0);
    Governance.GovActionId unknownId = new Governance.GovActionId(filled(32, 0x02), 0);
    Governance.ProposalProcedure tabled =
        new Governance.ProposalProcedure(
            100, filled(29, 0xE0), new Governance.GovAction.InfoAction());
    GovState govState = GovState.seeded(Map.of(tabledId, tabled), Map.of());
    Governance.Voter drep =
        new Governance.Voter(Governance.Role.DREP_KEY, MempoolTxs.keyHash(0x09));

    Transaction.Input spent = new Transaction.Input(filled(32, 0x05), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(spent, UtxoEntry.ofCoin(1_000_000));
    Transaction tx =
        txWithVotes(
            Blake2b.hash256(new byte[] {9}),
            List.of(spent),
            List.of(new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(999_900))),
            100,
            Map.of(drep, Map.of(unknownId, Governance.Vote.YES)));
    ConwayBlockBody body = new ConwayBlockBody(List.of(blockTx(tx)));

    // Enforce mode — to prove the gov-state check is STILL monitor-only.
    BlockValidator v = new BlockValidator(live, null, -1, true);
    v.setGovStateSource(() -> govState);

    List<String> diverge = v.governanceDivergences(body);
    assertEquals(1, diverge.size(), diverge.toString());
    assertTrue(diverge.get(0).contains("GovActionsDoNotExist"), diverge.get(0));

    // check() must not throw on it even in enforce mode (phase-1 agrees → returns true).
    assertTrue(v.check(10, body), "gov-state divergences are monitor-only, never enforced");
  }

  @Test
  void governanceDivergencesEmptyWhenVoteTargetsAKnownAction() {
    Governance.GovActionId tabledId = new Governance.GovActionId(filled(32, 0x01), 0);
    Governance.ProposalProcedure tabled =
        new Governance.ProposalProcedure(
            100, filled(29, 0xE0), new Governance.GovAction.InfoAction());
    GovState govState = GovState.seeded(Map.of(tabledId, tabled), Map.of());
    Governance.Voter drep =
        new Governance.Voter(Governance.Role.DREP_KEY, MempoolTxs.keyHash(0x09));

    Transaction tx =
        txWithVotes(
            Blake2b.hash256(new byte[] {10}),
            List.of(),
            List.of(),
            0,
            Map.of(drep, Map.of(tabledId, Governance.Vote.YES)));
    ConwayBlockBody body = new ConwayBlockBody(List.of(blockTx(tx)));

    BlockValidator v = new BlockValidator(new HashMap<>(), null, -1);
    v.setGovStateSource(() -> govState);
    assertEquals(List.of(), v.governanceDivergences(body), "a vote on a tabled action agrees");
  }

  @Test
  void refreshProtocolParamsUpdatesTheGovDepositCheck() {
    // Regression for the live Preview divergence (slot 114946925, epoch 1330): governance LOWERED
    // govActionDeposit (1e11 -> 1e9), but a follower bootstrapped from an earlier snapshot kept
    // enforcing the STALE value -> ProposalDepositIncorrect false-reject of a valid proposal tx
    // that paid the new (correct) deposit -> halts an enforce-mode follower. The fix applies
    // enacted
    // pparam changes to the validator via BlockValidator.refreshProtocolParams (wired into the
    // GovernanceEnactor's enact consumer alongside the N2C-served pparams). Conservation balances
    // (in 1_000_000 == out 999_900 + fee 0 + deposit 100), so the GOV deposit check is what
    // decides.
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(spent, UtxoEntry.ofCoin(1_000_000));
    Governance.ProposalProcedure proposal =
        new Governance.ProposalProcedure(
            100, filled(29, 0xE0), new Governance.GovAction.InfoAction());
    Transaction tx =
        txWithProposals(
            Blake2b.hash256(new byte[] {7}),
            List.of(spent),
            List.of(new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(999_900))),
            0,
            List.of(proposal));
    ConwayBlockBody body = new ConwayBlockBody(List.of(blockTx(tx)));

    // STALE govActionDeposit (200) != the proposal's 100 -> the GOV check false-rejects.
    BlockValidator v = new BlockValidator(live, govDeposit(200), 0);
    List<String> stale = v.divergences(10, body);
    assertEquals(1, stale.size(), stale.toString());
    assertTrue(stale.get(0).contains("ProposalDepositIncorrect"), stale.get(0));

    // After governance enacts the change, refreshing the pparams (govActionDeposit -> 100) makes
    // bean agree with the chain again — no divergence.
    v.refreshProtocolParams(govDeposit(100));
    assertEquals(
        List.of(),
        v.divergences(10, body),
        "refreshed govActionDeposit matches the proposal's deposit -> no divergence");
  }

  @Test
  void enforceDoesNotHaltOnRedundantStaleGovDepositCheck() {
    // The GOV ProposalDepositIncorrect check is monitor-only on the follow path: it is redundant
    // (the block is already on-chain → the proposal paid the right deposit) and only fires when
    // bean's govActionDeposit is stale (bean enacts pparam changes only at the first post-snapshot
    // boundary). So even in ENFORCE mode a block whose ONLY divergence is a stale govActionDeposit
    // must NOT halt the follower — the live Preview e1330 halt (slot 114946925). Other phase-1
    // divergences still halt enforce (covered by the existing enforce tests).
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(spent, UtxoEntry.ofCoin(1_000_000));
    Governance.ProposalProcedure proposal =
        new Governance.ProposalProcedure(
            100, filled(29, 0xE0), new Governance.GovAction.InfoAction());
    Transaction tx =
        txWithProposals(
            Blake2b.hash256(new byte[] {7}),
            List.of(spent),
            List.of(new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(999_900))),
            0,
            List.of(proposal));
    ConwayBlockBody body = new ConwayBlockBody(List.of(blockTx(tx)));
    // STALE govActionDeposit (200) != the proposal's 100 → ProposalDepositIncorrect, the ONLY
    // divergence. In ENFORCE mode this must NOT throw (monitor-only), though it still reports
    // phase-1 disagreement (returns false + logs).
    BlockValidator enforcing = new BlockValidator(live, govDeposit(200), 0, true);
    assertFalse(
        enforcing.check(10, body),
        "a stale-govActionDeposit-only divergence is monitor-only — must not halt an enforce"
            + " follower");
  }

  /**
   * A trivial V3 validator {@code (lam x (con unit ()))} — ignores its arg and ends in unit, as a
   * V3 script must (X54); canonical uplc flat.
   */
  private static WitnessSet.PlutusScript trivialV3Validator() {
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3, HexFormat.of().parseHex("450101002499"));
  }

  @Test
  void resolvesAnIntraBlockPlutusSpend() {
    // tx1 (non-plutus) creates a script-locked output; tx2 (plutus) spends it IN THE SAME BLOCK.
    // Against the static pre-block view tx2's SPEND validator is unresolvable ("no Plutus script
    // found (tag=SPEND)"); the evolving working view must surface tx1's output so tx2 resolves.
    WitnessSet.PlutusScript validator = trivialV3Validator();
    byte[] scriptAddr = new byte[29];
    scriptAddr[0] = 0x50; // enterprise, script-payment, testnet → payment credential = script hash
    System.arraycopy(validator.scriptHash(), 0, scriptAddr, 1, 28);

    byte[] tx1Id = Blake2b.hash256(new byte[] {1});
    Transaction tx1 =
        new Transaction(
            tx1Id,
            List.of(new Transaction.Input(filled(32, 0x0A), 0)),
            List.of(new Transaction.Output(scriptAddr, Transaction.Value.ada(2_000_000))),
            0);

    byte[] tx2Id = Blake2b.hash256(new byte[] {2});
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

    // The live view does NOT contain tx1's output — it is created intra-block.
    BlockValidator v = new BlockValidator(new HashMap<>(), null, -1);
    ConwayBlockBody body = new ConwayBlockBody(List.of(blockTx(tx1), blockTxWith(tx2, ws2)));
    List<String> div = v.phase2Divergences(body);
    assertTrue(
        div.isEmpty(), "intra-block Plutus spend must resolve against the evolving view: " + div);
  }

  /**
   * WB-11 (Astra R2): the enforcing block path missed the floor — its phase-2 call passed the
   * enacted major as both majors, so V1 contexts built as Babbage on a Conway-born major-8 chain. A
   * V1 spend carrying a reference input is the differential: the floored validator (floor 9)
   * translates the ref input and the block judges clean, while the unfloored one refuses it,
   * disagreeing with the mempool that admitted it.
   */
  @Test
  void blockPathBuildsV1ContextsAtTheBirthEraFloor() {
    WitnessSet.PlutusScript validator = trivialV1Validator();
    byte[] scriptAddr = new byte[29];
    scriptAddr[0] = 0x50; // enterprise, script-payment, testnet → payment credential = script hash
    System.arraycopy(validator.scriptHash(), 0, scriptAddr, 1, 28);

    Transaction.Input scriptLocked = new Transaction.Input(filled(32, 0x0A), 0);
    Transaction.Input refOnly = new Transaction.Input(filled(32, 0x0B), 0);
    Transaction.Input collateralIn = new Transaction.Input(filled(32, 0x0C), 0);
    // The reference input's output needs a well-formed address: the V1 context resolves the
    // full TxOut, and an empty enterprise payload misclassifies (ByronTxOutInContext).
    byte[] refAddr = new byte[29];
    refAddr[0] = 0x61; // enterprise, key-hash payment, testnet
    System.arraycopy(Blake2b.hash224(filled(32, 0x04)), 0, refAddr, 1, 28);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(
        scriptLocked,
        LedgerValidator.entryOf(
            new Transaction.Output(scriptAddr, Transaction.Value.ada(2_000_000))));
    live.put(
        refOnly,
        LedgerValidator.entryOf(new Transaction.Output(refAddr, Transaction.Value.ada(1_000_000))));
    live.put(collateralIn, UtxoEntry.ofCoin(5_000_000));

    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx =
        new Transaction(
            txId,
            List.of(scriptLocked),
            List.of(out(2_000_000)),
            0L, // fee
            0L, // withdrawals total
            0L, // donation
            Certificates.NONE,
            new Transaction.Collateral(List.of(collateralIn), null, 0),
            List.of(), // requiredSigners
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(refOnly), // referenceInputs
            -1, // networkId
            -1L, // currentTreasuryValue
            List.of(), // requiredKeyWitnesses
            List.of(), // withdrawalEntries
            List.of(), // requiredScriptWitnesses
            false, // hasGovernanceActions
            Governance.TxGovernance.EMPTY,
            false, // currentTreasuryValuePresent
            List.of()); // directDeposits
    WitnessSet ws =
        new WitnessSet(
            List.of(),
            List.of(),
            false,
            List.of(),
            List.of(validator),
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND,
                    0,
                    new byte[] {0x00},
                    new byte[] {0x00},
                    100_000_000,
                    100_000_000)));
    ConwayBlockBody body = new ConwayBlockBody(List.of(blockTxWith(tx, ws)));

    BlockValidator floored = new BlockValidator(live, null, -1);
    floored.setEnactedProtocolMajor(() -> 8);
    floored.setEraFloorMajor(9);
    assertEquals(
        List.of(), floored.divergences(10, body), "floored: the ref input translates: " + body);

    // Direct gate probe: a V1 context at major 8 with reference inputs must refuse.
    com.zw3rk.bean.ledger.conway.SlotTime slotTime =
        new com.zw3rk.bean.ledger.conway.SlotTime(0L, 0L, 1000L, 100_000L);
    assertThrows(
        com.zw3rk.bean.ledger.conway.ScriptContextBuilder.ContextError.class,
        () ->
            com.zw3rk.bean.ledger.conway.ScriptContextBuilder.buildContext(
                WitnessSet.PlutusScript.Language.V1,
                ws.redeemers().get(0),
                tx,
                ws,
                live,
                slotTime,
                8),
        "V1 with reference inputs refuses below Conway");

    List<String> flooredPhase2 = floored.phase2Divergences(body);
    assertEquals(List.of(), flooredPhase2, "direct phase-2 floored is clean");
    BlockValidator unflooredDirect = new BlockValidator(live, null, -1);
    unflooredDirect.setEnactedProtocolMajor(() -> 8);
    List<String> unflooredPhase2 = unflooredDirect.phase2Divergences(body);
    assertFalse(unflooredPhase2.isEmpty(), "direct phase-2 unfloored must diverge");
    assertTrue(
        unflooredPhase2.stream().anyMatch(d -> d.contains("reference input")),
        "direct phase-2 names the V1 ref-input refusal: " + unflooredPhase2);

    // The enforcing block path: check() runs phase2DivergencesOver before phase-1 and rejects
    // on disagreement when phase2Enforce is set. Without the birth-era floor the V1 context
    // build refuses, so the unfloored enforcing check must throw naming the refusal; with the
    // floor armed the same check accepts. divergences() alone stays clean either way: it is the
    // phase-1 monitor, and phase-2 has its own probe above.
    BlockValidator unflooredEnforce = new BlockValidator(live, null, -1);
    unflooredEnforce.setEnactedProtocolMajor(() -> 8);
    unflooredEnforce.setPhase2Enforce(true);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> unflooredEnforce.check(10, body),
            "unfloored enforcing check must reject the untranslatable V1 ref input");
    assertTrue(
        refused.getMessage().contains("reference input"),
        "the rejection names the V1 ref-input refusal: " + refused.getMessage());

    BlockValidator flooredEnforce = new BlockValidator(live, null, -1);
    flooredEnforce.setEnactedProtocolMajor(() -> 8);
    flooredEnforce.setEraFloorMajor(9);
    flooredEnforce.setPhase2Enforce(true);
    ConwayBlockBody invalidBody = new ConwayBlockBody(List.of(blockTxInvalid(tx, ws)));
    assertThrows(
        ValidationException.class,
        () -> flooredEnforce.check(10, invalidBody),
        "phase-2 must run on this path: an is_valid=false block of a succeeding script is"
            + " rejected");
    assertTrue(flooredEnforce.check(10, body), "floored enforcing check accepts");
  }

  /** A trivial V1 SPEND validator: {@code (lam d (lam r (lam c (con integer 0))))}. */
  private static WitnessSet.PlutusScript trivialV1Validator() {
    byte[] flat =
        UplcFlatEncoder.encode(
            UplcParser.parse("(program 1.0.0 (lam d (lam r (lam c (con integer 0)))))"));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V1,
        new com.zw3rk.bean.cbor.CborWriter().writeBytes(flat).toByteArray());
  }

  @Test
  void phase2EnforceHaltsOnAnIsValidDivergence() {
    // HE-C6: the trivial V3 validator SUCCEEDS, but the spending tx is marked is_valid=false — so
    // bean recomputes VALID while the block says invalid: a phase-2 divergence. Monitor mode logs
    // and adopts (it trusts is_valid); phase-2 enforce recomputes and HALTS (stops trusting it).
    WitnessSet.PlutusScript validator = trivialV3Validator();
    byte[] scriptAddr = new byte[29];
    scriptAddr[0] = 0x50; // enterprise, script-payment, testnet
    System.arraycopy(validator.scriptHash(), 0, scriptAddr, 1, 28);

    byte[] tx1Id = Blake2b.hash256(new byte[] {11});
    Transaction tx1 =
        new Transaction(
            tx1Id,
            List.of(new Transaction.Input(filled(32, 0x0A), 0)),
            List.of(new Transaction.Output(scriptAddr, Transaction.Value.ada(2_000_000))),
            0);
    byte[] tx2Id = Blake2b.hash256(new byte[] {12});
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
    ConwayBlockBody body = new ConwayBlockBody(List.of(blockTx(tx1), blockTxInvalid(tx2, ws2)));

    BlockValidator monitor = new BlockValidator(new HashMap<>(), null, -1);
    assertFalse(monitor.phase2Divergences(body).isEmpty(), "the is_valid divergence is detected");
    assertDoesNotThrow(() -> monitor.check(10, body), "monitor mode never throws on phase-2");

    BlockValidator enforcing = new BlockValidator(new HashMap<>(), null, -1);
    enforcing.setPhase2Enforce(true);
    assertThrows(
        ValidationException.class,
        () -> enforcing.check(10, body),
        "phase-2 enforce halts on an is_valid divergence (stops trusting the flag)");
  }

  @Test
  void agreesWithABlockOfValidTransactions() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(a, UtxoEntry.ofCoin(1000));
    Transaction tx =
        new Transaction(Blake2b.hash256(new byte[] {1}), List.of(a), List.of(out(1000)), 0);

    BlockValidator validator = new BlockValidator(live, null, -1);
    ConwayBlockBody body = new ConwayBlockBody(List.of(blockTx(tx)));
    assertEquals(
        List.of(), validator.divergences(10, body), "a block of valid txs has no divergence");
    assertTrue(validator.check(10, body));
  }

  @Test
  void flagsABlockSpendingANonExistentInput() {
    // A fabricated block: its tx spends an input not in the UTxO (a double-spend / invented input).
    Transaction.Input ghost = new Transaction.Input(filled(32, 0xFF), 0);
    Transaction tx =
        new Transaction(Blake2b.hash256(new byte[] {2}), List.of(ghost), List.of(out(1000)), 0);
    BlockValidator monitor = new BlockValidator(new HashMap<>(), null, -1);
    ConwayBlockBody body = new ConwayBlockBody(List.of(blockTx(tx)));

    // Monitor mode: detected but adoption is allowed (returns false = diverged, does not throw).
    assertEquals(1, monitor.divergences(10, body).size());
    assertFalse(monitor.check(10, body));

    // Enforce mode: the same block is rejected.
    BlockValidator enforcing = new BlockValidator(new HashMap<>(), null, -1, true);
    assertThrows(ValidationException.class, () -> enforcing.check(10, body));
  }

  @Test
  void flagsABlockWithAnInvalidVkeyWitness() {
    // The T2 parallel witness pre-pass verifies the whole block's witnesses up front. A block whose
    // tx carries a bad signature makes the pre-pass return false, so the per-tx UTXOW path runs and
    // pinpoints the offending tx — the bad-witness block is still detected after the optimisation.
    // Its valid-witness counterpart (pre-pass true → per-tx vkey check skipped) has no divergence.
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(a, UtxoEntry.ofCoin(1000));
    byte[] txId = Blake2b.hash256(new byte[] {4});
    Transaction tx = new Transaction(txId, List.of(a), List.of(out(1000)), 0);
    byte[] vkey = Ed25519.derivePublicKey(SEED);

    // Valid witness: pre-pass verifies it, the per-tx re-verify is skipped, no divergence.
    WitnessSet good =
        new WitnessSet(List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))));
    BlockValidator agreeing = new BlockValidator(live, null, -1);
    assertEquals(
        List.of(),
        agreeing.divergences(10, new ConwayBlockBody(List.of(blockTxWith(tx, good)))),
        "a valid witness must not diverge");

    // Invalid witness (signs a different id): pre-pass returns false → per-tx path flags this tx.
    byte[] wrongSig = Ed25519.sign(SEED, Blake2b.hash256(new byte[] {99}));
    WitnessSet bad = new WitnessSet(List.of(new WitnessSet.VkeyWitness(vkey, wrongSig)));
    BlockValidator monitor = new BlockValidator(live, null, -1);
    List<String> div = monitor.divergences(10, new ConwayBlockBody(List.of(blockTxWith(tx, bad))));
    assertEquals(1, div.size(), "the bad-witness tx must be reported: " + div);
    assertTrue(div.get(0).contains("vkey witness"), "names the bad witness: " + div);
  }

  @Test
  void doesNotMutateTheLiveView() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(a, UtxoEntry.ofCoin(1000));
    Transaction tx =
        new Transaction(Blake2b.hash256(new byte[] {3}), List.of(a), List.of(out(1000)), 0);

    BlockValidator validator = new BlockValidator(live, null, -1);
    validator.divergences(10, new ConwayBlockBody(List.of(blockTx(tx))));
    assertTrue(live.containsKey(a), "validation must not spend the input from the live view");
    assertEquals(1, live.size(), "validation must not mutate the live view");
  }

  /** A vote-only governance tx spending {@code a} (1000) into a 1000 output (conserves). */
  private static Transaction voteTx(
      Transaction.Input a,
      Map<Governance.Voter, Map<Governance.GovActionId, Governance.Vote>> votes) {
    return new Transaction(
        Blake2b.hash256(new byte[] {4}),
        List.of(a),
        List.of(out(1000)),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        true,
        new Governance.TxGovernance(List.of(), votes));
  }

  @Test
  void flagsADisallowedVoteWhenTheGovResolverIsWired() {
    // A stake pool votes on a (resolved) TreasuryWithdrawals action — DisallowedVoters. The wired
    // gov resolver (live GovState) lets the block monitor catch it on a followed block.
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(a, UtxoEntry.ofCoin(1000));
    Governance.GovActionId actionId = new Governance.GovActionId(filled(32, 0x09), 0);
    Governance.Voter spo = new Governance.Voter(Governance.Role.POOL_KEY, MempoolTxs.keyHash(0xAA));
    Transaction tx = voteTx(a, Map.of(spo, Map.of(actionId, Governance.Vote.YES)));
    // The live GovState tables the voted action as a TreasuryWithdrawals (SPO disallowed).
    Governance.ProposalProcedure tabled =
        new Governance.ProposalProcedure(
            0, filled(29, 0xE0), new Governance.GovAction.TreasuryWithdrawals());
    GovState govState = GovState.seeded(Map.of(actionId, tabled), Map.of());
    BlockValidator validator = new BlockValidator(live, null, -1);
    validator.setGovStateSource(() -> govState);
    List<String> divergences = validator.divergences(10, new ConwayBlockBody(List.of(blockTx(tx))));
    assertEquals(1, divergences.size(), divergences.toString());
    assertTrue(divergences.get(0).contains("DisallowedVoters"), divergences.toString());
  }

  @Test
  void defersTheVoteWhenNoGovResolverIsWired() {
    // Without a resolver the action is unresolved, so the vote check defers — never a false reject.
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(a, UtxoEntry.ofCoin(1000));
    Governance.GovActionId actionId = new Governance.GovActionId(filled(32, 0x09), 0);
    Governance.Voter spo = new Governance.Voter(Governance.Role.POOL_KEY, MempoolTxs.keyHash(0xAA));
    Transaction tx = voteTx(a, Map.of(spo, Map.of(actionId, Governance.Vote.YES)));
    BlockValidator validator = new BlockValidator(live, null, -1); // no setGovStateSource
    assertEquals(
        List.of(),
        validator.divergences(10, new ConwayBlockBody(List.of(blockTx(tx)))),
        "a vote on an unresolved action defers (no divergence)");
  }

  @Test
  void candidateForkPreservesRequiredGovernanceStateAndKnownVoteLiveness() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0B), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(a, UtxoEntry.ofCoin(1000));
    Governance.GovActionId actionId = new Governance.GovActionId(filled(32, 0x19), 0);
    Governance.Voter drep =
        new Governance.Voter(Governance.Role.DREP_KEY, MempoolTxs.keyHash(0xAB));
    Transaction tx = voteTx(a, Map.of(drep, Map.of(actionId, Governance.Vote.YES)));
    ConwayBlockBody body = new ConwayBlockBody(List.of(blockTx(tx)));
    BlockValidator parent = new BlockValidator(live, null, -1);
    parent.requireGovState();

    BlockValidator missing = parent.forkFor(live, null, GovState.seeded(Map.of(), Map.of()), null);
    List<String> rejected = missing.divergences(10, body);
    assertEquals(1, rejected.size(), rejected.toString());
    assertTrue(rejected.get(0).contains("GovActionsDoNotExist"), rejected.toString());

    Governance.ProposalProcedure tabled =
        new Governance.ProposalProcedure(
            0, filled(29, 0xE0), new Governance.GovAction.InfoAction());
    GovState known = GovState.seeded(Map.of(actionId, tabled), Map.of());
    BlockValidator valid = parent.forkFor(live, null, known, null);
    assertEquals(List.of(), valid.divergences(10, body), "known DRep vote remains live");
  }

  @Test
  void candidateForkUsesFixedParentAndPostCertificatesProposalState() {
    Credential account = Credential.keyHash(filled(28, 0x5A));
    Transaction.Input registrationIn = new Transaction.Input(filled(32, 0x5B), 0);
    Transaction.Input proposalIn = new Transaction.Input(filled(32, 0x5C), 0);
    Transaction.Input deregistrationIn = new Transaction.Input(filled(32, 0x5D), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(registrationIn, UtxoEntry.ofCoin(1_000));
    live.put(proposalIn, UtxoEntry.ofCoin(1_000));
    live.put(deregistrationIn, UtxoEntry.ofCoin(1_000));
    BlockValidator parent = new BlockValidator(live, new ProtocolParams(0, 0), -1, true);
    parent.requireValidationCertState();

    BlockValidator emptyFork = parent.forkFor(live, null, null, CertState.EMPTY);
    ConwayBlockBody registeredThenProposed =
        new ConwayBlockBody(
            List.of(
                blockTx(certificateProposalTx(0x5E, registrationIn, account, true, false)),
                blockTx(certificateProposalTx(0x5F, proposalIn, account, null, true))));
    assertEquals(
        List.of(),
        emptyFork.divergences(10, registeredThenProposed),
        "candidate validation must sequence an earlier registration into a later proposal");

    BlockValidator registeredFork =
        parent.forkFor(live, null, null, CertState.EMPTY.registerStakeKey(account, 0));
    List<String> rejected =
        registeredFork.divergences(
            10,
            new ConwayBlockBody(
                List.of(
                    blockTx(certificateProposalTx(0x60, deregistrationIn, account, false, true)))));
    assertEquals(1, rejected.size(), rejected.toString());
    assertTrue(rejected.get(0).contains("ProposalReturnAccountDoesNotExist"), rejected.toString());
  }

  private static Transaction certificateProposalTx(
      int tag, Transaction.Input input, Credential account, Boolean register, boolean proposal) {
    Certificates certificates =
        register == null
            ? Certificates.NONE
            : new Certificates(
                register ? 1 : 0,
                register ? 0 : 1,
                false,
                0,
                0,
                List.of(
                    register
                        ? new Cert.RegStaking(account, OptionalLong.empty())
                        : new Cert.UnRegStaking(account, OptionalLong.empty())));
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(account.hash(), 0, rewardAccount, 1, 28);
    List<Governance.ProposalProcedure> proposals =
        proposal
            ? List.of(
                new Governance.ProposalProcedure(
                    0, rewardAccount, new Governance.GovAction.InfoAction()))
            : List.of();
    return new Transaction(
        Blake2b.hash256(new byte[] {(byte) tag}),
        List.of(input),
        List.of(out(1_000)),
        0,
        0,
        0,
        certificates,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        proposal,
        new Governance.TxGovernance(proposals, Map.of()));
  }

  @Test
  void measuresPhase2VerdictAgainstIsValid() {
    // The M5.5 cross-check signal: for each Plutus tx, compare bean's phase-2 verdict to the
    // chain's is_valid. Here a redeemer whose validator cannot be found (no witness script, no
    // reference script — empty UTxO) makes bean's evaluateScripts mark the tx INVALID (a Plutus tx
    // must run its scripts, not auto-pass), while is_valid=true on the chain → one measured phase-2
    // divergence. A non-Plutus tx is not a phase-2 candidate (not measured).
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Transaction tx =
        new Transaction(Blake2b.hash256(new byte[] {7}), List.of(a), List.of(out(900)), 100);
    WitnessSet plutusWs =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND, 0, new byte[0], new byte[] {0x00}, 1000, 1000)));
    ConwayBlockBody.BlockTransaction plutusTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(10, 0), plutusWs, filled(10, 0), null, /* is_valid */ true);

    BlockValidator v = new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), 0);
    assertEquals(
        1,
        v.phase2Divergences(new ConwayBlockBody(List.of(plutusTx))).size(),
        "bean phase-2 INVALID (script unfindable) but is_valid=true is a divergence");
    assertEquals(
        0,
        v.phase2Divergences(new ConwayBlockBody(List.of(blockTx(tx)))).size(),
        "a non-Plutus tx is not a phase-2 candidate");
  }

  /**
   * The three lifetime detail lists must not grow with every divergence. 10k samples stay at the
   * cap. The counters stay exact, and a second rule keeps its own cap.
   */
  @Test
  void divergenceDetailListsKeepTheFirst64WhileCountsStayExact() {
    BlockValidator v = new BlockValidator(new HashMap<>(), null, -1);
    List<String> samples = new ArrayList<>(10_000);
    for (int i = 0; i < 10_000; i++) {
      samples.add("d" + i);
    }
    v.recordMonitored(MonitoredRule.TREASURY_VALUE, 10_000, 10_000, samples);
    v.recordScriptIntegrity(10_000, 10_000, samples);
    v.recordScriptPlan(10_000, 10_000, samples);
    v.recordMonitored(MonitoredRule.TREASURY_VALUE, 1, 1, List.of("later"));
    v.recordScriptIntegrity(1, 1, List.of("later"));
    v.recordScriptPlan(1, 1, List.of("later"));
    v.recordMonitored(MonitoredRule.OUTPUT_ADDRESS, 3, 3, List.of("a", "b", "c"));

    assertEquals(64, BlockValidator.DIVERGENCE_DETAIL_CAP);
    assertEquals(10_001, v.monitoredJudged(MonitoredRule.TREASURY_VALUE));
    assertEquals(10_001, v.monitoredDivergenceCount(MonitoredRule.TREASURY_VALUE));
    List<String> kept = v.monitoredDivergenceDetails(MonitoredRule.TREASURY_VALUE);
    assertEquals(BlockValidator.DIVERGENCE_DETAIL_CAP, kept.size());
    assertEquals("d0", kept.get(0));
    assertEquals("d63", kept.get(63));
    assertFalse(kept.contains("later"));

    assertEquals(10_001, v.scriptIntegrityJudged());
    assertEquals(10_001, v.scriptIntegrityDivergenceCount());
    assertEquals(BlockValidator.DIVERGENCE_DETAIL_CAP, v.scriptIntegrityDivergenceDetails().size());
    assertEquals("d0", v.scriptIntegrityDivergenceDetails().get(0));
    assertEquals("d63", v.scriptIntegrityDivergenceDetails().get(63));

    assertEquals(10_001, v.scriptPlanJudged());
    assertEquals(10_001, v.scriptPlanDivergenceCount());
    assertEquals(BlockValidator.DIVERGENCE_DETAIL_CAP, v.scriptPlanDivergenceDetails().size());
    assertEquals("d0", v.scriptPlanDivergenceDetails().get(0));
    assertEquals("d63", v.scriptPlanDivergenceDetails().get(63));

    assertEquals(3, v.monitoredDivergenceCount(MonitoredRule.OUTPUT_ADDRESS));
    assertEquals(
        List.of("a", "b", "c"), v.monitoredDivergenceDetails(MonitoredRule.OUTPUT_ADDRESS));
  }

  /**
   * LED36-1: a governed {@code maxTxExUnits} of {@code 0} binds (upstream {@code ExUnitsTooBigUTxO}
   * enforces {@code 0} limits) while a defaulted one skips the check. The same redeemer-bearing tx
   * is CEK-evaluated (script unfindable vs {@code is_valid=true} → one divergence) under defaulted
   * caps, but the declared units exceed the governed zero so Phase-1 rejects it before the CEK (no
   * divergence).
   */
  @Test
  void governedZeroExUnitsSkipsCekWhileDefaultedZeroEvaluates() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0B), 0);
    Transaction tx =
        new Transaction(Blake2b.hash256(new byte[] {8}), List.of(a), List.of(out(900)), 100);
    WitnessSet plutusWs =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND, 0, new byte[0], new byte[] {0x00}, 1000, 1000)));
    ConwayBlockBody.BlockTransaction plutusTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(10, 0), plutusWs, filled(10, 0), null, /* is_valid */ true);
    ConwayBlockBody body = new ConwayBlockBody(List.of(plutusTx));

    // The spend must resolve. An empty view is NOT JUDGED before either ex-units rule runs, so it
    // cannot tell a governed zero cap from a defaulted one.
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    view.put(a, UtxoEntry.ofCoin(1_000));

    // (+) defaulted (presence-unset) zero caps: the CEK runs, the script is unfindable.
    BlockValidator defaulted = new BlockValidator(new HashMap<>(view), new ProtocolParams(0, 0), 0);
    assertEquals(
        1,
        defaulted.phase2Divergences(body).size(),
        "defaulted zero caps must not skip the CEK evaluation");

    // (-) governed zero caps: declared (1000, 1000) exceeds (0, 0) → rejected pre-CEK.
    ProtocolParams governedZero =
        new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0).withMaxTxExUnitsPresent();
    BlockValidator governed = new BlockValidator(new HashMap<>(view), governedZero, 0);
    assertEquals(
        0,
        governed.phase2Divergences(body).size(),
        "governed zero caps must reject the declared units before CEK evaluation");
  }
}
