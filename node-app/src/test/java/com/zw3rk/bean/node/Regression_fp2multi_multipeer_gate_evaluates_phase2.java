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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>F-P2MULTI</b> (2026-09-21 adversarial review): phase-2 was never evaluated on
 * the {@code --peers} follow path.
 *
 * <p>{@code BlockValidator.check} is the only caller of {@code phase2Divergences}, and only the
 * single-peer sinks call {@code check}. The multi-peer path's sole ledger stage, {@link
 * MultiPeerBranchLedgerGate}, judged a branch through {@code branchDivergencesFromLiveTip}, which
 * is phase-1 only. A branch whose {@code is_valid} flag disagrees with bean's recomputed script
 * verdict therefore came back {@code VALID} in every gate mode, while the banner said "phase-2 :
 * follow enforce (halts)".
 *
 * <p>The fixture is a real era-tagged Conway block whose one transaction is <em>phase-1 clean</em>
 * (key-locked collateral, signed; the script witness is present) and carries an always-succeeding
 * V3 validator, but is marked {@code is_valid=false}. Bean recomputes VALID; the block says
 * invalid: a phase-2 divergence and nothing else. Each case first proves that about the fixture, so
 * no verdict can pass for the vacuous reason that the branch was clean or was phase-1-invalid.
 *
 * <p>The refusal policy pinned here is deliberately conservative: the gate's own mode remains the
 * outer authority (MONITOR adopts whatever it finds), and inside ENFORCE a phase-2 divergence
 * refuses only when the phase-2 posture ({@code -Dcardano.bean.phase2.enforce}, resolved into
 * {@link BlockValidator#setPhase2Enforce}) also enforces — exactly the single-peer semantics. No
 * default changes.
 */
final class Regression_fp2multi_multipeer_gate_evaluates_phase2 {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);

  /** Always succeeds (the same trivial V3 validator {@code BlockValidatorTest} uses). */
  private static final byte[] TRIVIAL_V3 = HexFormat.of().parseHex("46010100248001");

  private static final byte[] COLLATERAL_SEED = SyntheticConwayChain.filled(32, 0x3C);
  private static final byte[] COLLATERAL_VKEY = Ed25519.derivePublicKey(COLLATERAL_SEED);

  private static final Transaction.Input SCRIPT_INPUT =
      new Transaction.Input(SyntheticConwayChain.filled(32, 0x5C), 0);
  private static final Transaction.Input COLLATERAL_INPUT =
      new Transaction.Input(SyntheticConwayChain.filled(32, 0x5D), 0);

  private static byte[] scriptAddress() {
    byte[] address = new byte[29];
    address[0] = 0x70; // testnet enterprise, script payment credential
    byte[] hash =
        new WitnessSet.PlutusScript(WitnessSet.PlutusScript.Language.V3, TRIVIAL_V3).scriptHash();
    System.arraycopy(hash, 0, address, 1, 28);
    return address;
  }

  private static byte[] keyAddress(byte[] vkey) {
    byte[] address = new byte[29];
    address[0] = 0x60; // testnet enterprise, key payment credential
    System.arraycopy(Blake2b.hash224(vkey), 0, address, 1, 28);
    return address;
  }

  /** The live UTxO: the script-locked output being spent, and the key-locked collateral. */
  private static Map<Transaction.Input, UtxoEntry> liveView() {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(SCRIPT_INPUT, entry(scriptAddress(), 2_000_000));
    live.put(COLLATERAL_INPUT, entry(keyAddress(COLLATERAL_VKEY), 5_000_000));
    return live;
  }

  private static UtxoEntry entry(byte[] address, long coin) {
    return com.zw3rk.bean.ledger.conway.LedgerValidator.entryOf(
        new Transaction.Output(address, Transaction.Value.ada(coin)));
  }

  /** {@code {0: {script input}, 1: [output], 2: fee, 13: {collateral input}}}. */
  private static byte[] txBody() {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(SCRIPT_INPUT.txId())
        .writeUInt(SCRIPT_INPUT.index())
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(keyAddress(COLLATERAL_VKEY))
        .writeUInt(1)
        .writeUInt(2_000_000)
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(13)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(COLLATERAL_INPUT.txId())
        .writeUInt(COLLATERAL_INPUT.index())
        .toByteArray();
  }

  /** {@code {0: [[vkey, sig]], 5: [[spend, 0, 0, [mem, steps]]], 7: [script]}}. */
  private static byte[] witnessSet(byte[] body) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(COLLATERAL_VKEY)
        .writeBytes(Ed25519.sign(COLLATERAL_SEED, ConwayTx.txId(body)))
        .writeUInt(5)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(0) // spend
        .writeUInt(0)
        .writeUInt(0) // redeemer data: the integer 0
        .writeArrayHeader(2)
        .writeUInt(100_000_000)
        .writeUInt(100_000_000)
        .writeUInt(7)
        .writeArrayHeader(1)
        .writeBytes(TRIVIAL_V3)
        .toByteArray();
  }

  /** An era-tagged Conway block extending {@code prev}; {@code chainInvalid} marks tx 0 invalid. */
  private static byte[] block(long slot, byte[] prev, boolean chainInvalid) {
    byte[] header = SyntheticConwayChain.header(3, slot, prev, 7, ISSUER, 0);
    byte[] body = txBody();
    CborWriter invalid = new CborWriter().writeArrayHeader(chainInvalid ? 1 : 0);
    if (chainInvalid) {
      invalid.writeUInt(0);
    }
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(header)
        .writeArrayHeader(1)
        .writeEncoded(body)
        .writeArrayHeader(1)
        .writeEncoded(witnessSet(body))
        .writeMapHeader(0)
        .writeEncoded(invalid.toByteArray())
        .toByteArray();
  }

  private static ReorgCoordinator.ForkBlock forkBlock(byte[] raw) {
    BlockHeader h = BlockView.decode(raw).header();
    return new ReorgCoordinator.ForkBlock(
        new ChainDb.Block(h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), h.rawHeader(), raw),
        new LedgerPoint(h.slot(), h.headerHash()),
        raw);
  }

  private static BlockValidator validator(boolean phase2Enforce) {
    BlockValidator v = new BlockValidator(liveView(), new ProtocolParams(0, 0), 0);
    v.setPhase2Enforce(phase2Enforce);
    return v;
  }

  /**
   * Proves what the fixture is before any gate sees it: phase-1 clean, and a phase-2 divergence
   * exactly when {@code chainInvalid}.
   */
  private static List<ReorgCoordinator.ForkBlock> branch(boolean chainInvalid) {
    byte[] raw = block(300, SyntheticConwayChain.filled(32, 0x01), chainInvalid);
    ConwayBlockBody body = ConwayShapedBody.of(BlockView.decode(raw), false);
    BlockValidator probe = validator(false);
    assertEquals(
        List.of(),
        probe.branchDivergencesFromLiveTip(List.of(new BlockValidator.BranchBlock(300, body))),
        "the fixture must be phase-1 clean, else a refusal could be phase-1's doing");
    List<String> phase2 = probe.phase2Divergences(body);
    if (chainInvalid) {
      assertEquals(1, phase2.size(), "and it must carry exactly one phase-2 divergence: " + phase2);
    } else {
      assertEquals(List.of(), phase2, "the positive control agrees with is_valid");
    }
    return List.of(forkBlock(raw));
  }

  private static ChainDbReorgExecutor.BranchLedgerValidator.Verdict judge(
      MultiPeerBranchLedgerGate.Mode mode, boolean phase2Enforce, boolean chainInvalid) {
    MultiPeerBranchLedgerGate gate =
        MultiPeerBranchLedgerGate.configure(validator(phase2Enforce), mode, false);
    return gate.validate(/* forwardExtend= */ true, branch(chainInvalid));
  }

  // ── (−) The defect: phase-2 was not consulted at all ─────────────────────────────────────────

  @Test
  void monitorRecordsAPhase2DivergenceAndStillAdopts() {
    var verdict = judge(MultiPeerBranchLedgerGate.Mode.MONITOR, true, true);

    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID,
        verdict.decision(),
        "the gate must SEE a phase-2 divergence; before the fix it reported VALID: " + verdict);
    assertTrue(verdict.detail().contains("phase-2"), "and say it was phase-2: " + verdict);
    assertFalse(verdict.refuse(), "MONITOR is still persist-only — no default changes here");
  }

  @Test
  void enforceWithPhase2EnforceRefusesThePhase2DivergentBranch() {
    var verdict = judge(MultiPeerBranchLedgerGate.Mode.ENFORCE, true, true);

    assertEquals(ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID, verdict.decision());
    assertTrue(
        verdict.refuse(),
        "an operator who armed the gate AND phase-2 enforce must get a refusal: " + verdict);
  }

  @Test
  void enforceWithPhase2MonitorRecordsButDoesNotRefuse() {
    // -Dcardano.bean.phase2.enforce=false is the phase-2 kill-switch on the single-peer path; the
    // multi-peer gate must honour the same switch rather than invent a stricter phase-2 posture.
    var verdict = judge(MultiPeerBranchLedgerGate.Mode.ENFORCE, false, true);

    assertEquals(ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID, verdict.decision());
    assertFalse(verdict.refuse(), "phase-2 monitor-only: recorded, not refused: " + verdict);
  }

  // ── (+) An agreeing Plutus branch is valid in every posture ──────────────────────────────────

  @Test
  void aPlutusBranchThatAgreesWithIsValidIsValidInEveryPosture() {
    for (MultiPeerBranchLedgerGate.Mode mode :
        List.of(MultiPeerBranchLedgerGate.Mode.MONITOR, MultiPeerBranchLedgerGate.Mode.ENFORCE)) {
      for (boolean phase2Enforce : List.of(false, true)) {
        var verdict = judge(mode, phase2Enforce, false);
        assertEquals(
            ChainDbReorgExecutor.BranchLedgerValidator.Decision.VALID,
            verdict.decision(),
            mode + "/phase2Enforce=" + phase2Enforce + ": " + verdict);
        assertFalse(verdict.refuse());
      }
    }
  }
}
