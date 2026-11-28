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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
 * The adoption-latency flag is default-off. With it unset, the gate keeps no recorder and the
 * verdict matches the untimed judge. With it set, the same branch produces the same verdict and
 * the same phase lists, and the recorder has a sample.
 */
final class MultiPeerGateTimingTest {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);
  private static final byte[] TRIVIAL_V3 = HexFormat.of().parseHex("450101002499");
  private static final byte[] COLLATERAL_SEED = SyntheticConwayChain.filled(32, 0x3C);
  private static final byte[] COLLATERAL_VKEY = Ed25519.derivePublicKey(COLLATERAL_SEED);
  private static final Transaction.Input SCRIPT_INPUT =
      new Transaction.Input(SyntheticConwayChain.filled(32, 0x5C), 0);
  private static final Transaction.Input COLLATERAL_INPUT =
      new Transaction.Input(SyntheticConwayChain.filled(32, 0x5D), 0);

  @Test
  void timingFlagDefaultsOff() {
    String previous = System.getProperty(MultiPeerGateTiming.PROPERTY);
    System.clearProperty(MultiPeerGateTiming.PROPERTY);
    try {
      assertFalse(MultiPeerGateTiming.enabled());
    } finally {
      restore(previous);
    }
  }

  @Test
  void flagOffInstallsNoRecorderAndStillSeesThePhase2Divergence() {
    String previous = System.getProperty(MultiPeerGateTiming.PROPERTY);
    System.clearProperty(MultiPeerGateTiming.PROPERTY);
    try {
      assertFalse(MultiPeerGateTiming.enabled());
      Fixture fixture = fixture();
      MultiPeerBranchLedgerGate gate =
          MultiPeerBranchLedgerGate.configure(
              fixture.validator(), MultiPeerBranchLedgerGate.Mode.MONITOR, false);
      assertNotNull(gate);
      assertNull(gate.timing(), "flag off must not install a recorder");

      var verdict = gate.validate(true, List.of(fixture.fork()));
      BlockValidator.BranchJudgement direct =
          fixture.validator().judgeBranchFromLiveTip(List.of(fixture.branchBlock()));

      assertEquals(1, direct.phase2().size(), direct.phase2().toString());
      assertTrue(direct.phase1().isEmpty(), direct.phase1().toString());
      assertEquals(
          ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID, verdict.decision());
      assertTrue(verdict.detail().contains("phase-2"), verdict.detail());
      assertFalse(verdict.refuse());
      assertEquals(0, gate.validatedBranches());
      assertEquals(1, gate.divergentBranches());
      assertEquals(1, gate.phase2DivergentBranches());
      assertEquals(0, gate.refusedBranches());
      assertEquals(0, gate.unavailableBranches());
    } finally {
      restore(previous);
    }
  }

  @Test
  void flagOnRecordsPhasesWithoutChangingTheVerdictOrTheJudgementLists() {
    String previous = System.getProperty(MultiPeerGateTiming.PROPERTY);
    System.clearProperty(MultiPeerGateTiming.PROPERTY);
    try {
      Fixture fixture = fixture();
      MultiPeerBranchLedgerGate off =
          MultiPeerBranchLedgerGate.configure(
              fixture.validator(), MultiPeerBranchLedgerGate.Mode.MONITOR, false);
      var offVerdict = off.validate(true, List.of(fixture.fork()));

      System.setProperty(MultiPeerGateTiming.PROPERTY, "true");
      assertTrue(MultiPeerGateTiming.enabled());
      BlockValidator fresh = fixture.validator();
      MultiPeerBranchLedgerGate on =
          MultiPeerBranchLedgerGate.configure(
              fresh, MultiPeerBranchLedgerGate.Mode.MONITOR, false);
      assertNotNull(on.timing());
      var onVerdict = on.validate(true, List.of(fixture.fork()));

      assertEquals(offVerdict.decision(), onVerdict.decision());
      assertEquals(offVerdict.detail(), onVerdict.detail());
      assertEquals(offVerdict.refuse(), onVerdict.refuse());
      assertEquals(off.validatedBranches(), on.validatedBranches());
      assertEquals(off.divergentBranches(), on.divergentBranches());
      assertEquals(off.phase2DivergentBranches(), on.phase2DivergentBranches());
      assertEquals(off.refusedBranches(), on.refusedBranches());
      assertEquals(off.unavailableBranches(), on.unavailableBranches());

      MultiPeerGateTiming timing = on.timing();
      assertEquals(1, timing.blockCount());
      assertEquals(1, timing.blockAt(0).redeemers());
      assertTrue(timing.phase2Nanos() > 0L, "phase-2 evaluated a script");
      assertTrue(timing.phase1Nanos() >= 0L);
      assertEquals(0L, timing.reconstructNanos(), "a forward extension does not reconstruct");
      assertEquals(0, timing.reconstructCalls());
      assertTrue(timing.gateTotalNanos() >= timing.phase1Nanos() + timing.phase2Nanos());

      BlockValidator.BranchJudgement untimed =
          fresh.judgeBranchFromLiveTip(List.of(fixture.branchBlock()));
      MultiPeerGateTiming direct = new MultiPeerGateTiming();
      BlockValidator.BranchJudgement timed =
          fresh.judgeBranchFromLiveTip(List.of(fixture.branchBlock()), direct);
      assertEquals(untimed.phase1(), timed.phase1());
      assertEquals(untimed.phase2(), timed.phase2());
      assertFalse(timed.phase2().isEmpty());
    } finally {
      restore(previous);
    }
  }

  @Test
  void reconstructionSampleDoesNotChangeTheUnavailableOutcome() {
    BlockValidator validator = new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), 0);
    AnchoredBranchLedger ledger = new AnchoredBranchLedger(null, validator, null, null);
    LedgerPoint anchor = new LedgerPoint(1L, new byte[32]);
    AnchoredBranchLedger.BlockJudge accept = (fork, block) -> true;
    AnchoredBranchLedger.Outcome untimed =
        ledger.judge(anchor, List.of(), slot -> 0L, accept);
    MultiPeerGateTiming timing = new MultiPeerGateTiming();
    AnchoredBranchLedger.Outcome timed =
        ledger.judge(anchor, List.of(), slot -> 0L, accept, timing);
    assertEquals(AnchoredBranchLedger.Outcome.STATE_UNAVAILABLE, untimed);
    assertEquals(untimed, timed);
    assertEquals(1, timing.reconstructCalls());
    assertTrue(timing.reconstructNanos() >= 0L);
    assertEquals(0, timing.blockCount());
  }

  private static void restore(String previous) {
    if (previous == null) {
      System.clearProperty(MultiPeerGateTiming.PROPERTY);
    } else {
      System.setProperty(MultiPeerGateTiming.PROPERTY, previous);
    }
  }

  // ── round 11 item 3: the per-interval summary line ───────────────────────────────────────

  @Test
  void summaryIsEmptyUntilAFulllIntervalThenReportsMarginalRates() {
    MultiPeerGateTiming timing = new MultiPeerGateTiming();
    assertTrue(timing.summaryIfDue(2).isEmpty(), "nothing judged yet");
    timing.addGateTotal(10_000_000L);
    timing.recordBlock(1L, 0, 6_000_000L, 3_000_000L);
    timing.addReconstruct(1_000_000L);
    assertTrue(timing.summaryIfDue(2).isEmpty(), "one block is below the interval");
    timing.addGateTotal(20_000_000L);
    timing.recordBlock(2L, 0, 12_000_000L, 4_000_000L);
    timing.addReconstruct(2_000_000L);
    String line = timing.summaryIfDue(2).orElseThrow();
    // Interval totals over 2 blocks: gate 30 ms, phase-1 18 ms, phase-2 7 ms, reconstruct 3
    // ms — decode-rest 2 ms.
    assertTrue(line.startsWith("[gate-timers] judged 1..2 per block wall ms: "), line);
    assertTrue(
        line.contains("gate=15.000 phase1=9.000 phase2=3.500 reconstruct=1.500 decode-rest=1.000"),
        line);
    assertTrue(timing.summaryIfDue(2).isEmpty(), "cadence: silent until the next interval");
    // The next interval is marginal, not cumulative.
    timing.addGateTotal(4_000_000L);
    timing.recordBlock(3L, 0, 2_000_000L, 2_000_000L);
    timing.recordBlock(4L, 0, 0L, 0L);
    String second = timing.summaryIfDue(2).orElseThrow();
    assertTrue(second.startsWith("[gate-timers] judged 3..4 per block wall ms: "), second);
    assertTrue(
        second.contains(
            "gate=2.000 phase1=1.000 phase2=1.000 reconstruct=0.000 decode-rest=0.000"),
        second);
  }

  private record Fixture(
      BlockValidator validator, ReorgCoordinator.ForkBlock fork, BlockValidator.BranchBlock branchBlock) {}

  /** Phase-1 clean, one phase-2 divergence: bean's trivial V3 script passes, the block says invalid. */
  private static Fixture fixture() {
    byte[] raw = block(300, SyntheticConwayChain.filled(32, 0x01));
    BlockView view = BlockView.decode(raw);
    ConwayBlockBody body = ConwayShapedBody.of(view, false);
    BlockValidator validator = new BlockValidator(liveView(), new ProtocolParams(0, 0), 0);
    return new Fixture(
        validator,
        forkBlock(raw),
        new BlockValidator.BranchBlock(view.header().slot(), body));
  }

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

  private static byte[] scriptAddress() {
    byte[] address = new byte[29];
    address[0] = 0x70;
    byte[] hash =
        new WitnessSet.PlutusScript(WitnessSet.PlutusScript.Language.V3, TRIVIAL_V3).scriptHash();
    System.arraycopy(hash, 0, address, 1, 28);
    return address;
  }

  private static byte[] keyAddress(byte[] vkey) {
    byte[] address = new byte[29];
    address[0] = 0x60;
    System.arraycopy(Blake2b.hash224(vkey), 0, address, 1, 28);
    return address;
  }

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
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(100_000_000)
        .writeUInt(100_000_000)
        .writeUInt(7)
        .writeArrayHeader(1)
        .writeBytes(TRIVIAL_V3)
        .toByteArray();
  }

  private static byte[] block(long slot, byte[] prev) {
    byte[] header = SyntheticConwayChain.header(3, slot, prev, 7, ISSUER, 0);
    byte[] body = txBody();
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
        .writeEncoded(new CborWriter().writeArrayHeader(1).writeUInt(0).toByteArray())
        .toByteArray();
  }

  private static ReorgCoordinator.ForkBlock forkBlock(byte[] raw) {
    BlockHeader header = BlockView.decode(raw).header();
    return new ReorgCoordinator.ForkBlock(
        new ChainDb.Block(
            header.blockNo(),
            header.slot(),
            header.headerHash(),
            header.prevHash(),
            header.rawHeader(),
            raw),
        new LedgerPoint(header.slot(), header.headerHash()),
        raw);
  }
}
