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
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.BoundaryViewHandle;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * CN44 (ZD8 follow-up): the first block of an anchored branch, when it starts the epoch right after
 * its anchor, is judged on the tracker's own transition (a handle on it, read-only) instead of
 * stopping the walk unjudged. Gate {@link AnchoredBranchLedger#BOUNDARY_JUDGE_ENFORCE_PROPERTY}
 * default off: the branch is admitted as before and the disagreement is counted; on: the judge's
 * verdict stands. Nothing is ticked on the live state: the fake source fails the test on any call
 * that would run a transition.
 */
final class Regression_cn44_anchored_branch_judges_the_first_block_past_the_boundary {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);

  private static final byte[] SEED = SyntheticConwayChain.filled(32, 0x33);
  private static final byte[] VKEY = Ed25519.derivePublicKey(SEED);
  private static final byte[] KEY_HASH = Blake2b.hash224(VKEY);

  /** A key-locked output present in the settled base, i.e. at every ancestor below. */
  private static final byte[] SETTLED_ID = SyntheticConwayChain.filled(32, 0x6A);

  // ── Fixture: b0 ← b1 ← own2 is our chain; candidates fork at b1 ──────────────────────────────

  private final MemorySettled settled = new MemorySettled();
  private final MultiForkUtxoSink sink =
      new MultiForkUtxoSink(new MultiForkUtxo(settled, "main"), "main", null, null, 8, 8);

  private final BuiltBlock b0 = emptyBlock(0, 100, new byte[0], 1);
  private final BuiltBlock b1 = emptyBlock(1, 200, b0.hash(), 2);

  /** Our own block 2: spends the settled output and creates one our key can spend. */
  private final byte[] ownSpendBody = spendTx(SETTLED_ID, 0, keyTxOut(1_000));

  private final BuiltBlock own2 = signedBlock(2, 300, b1.hash(), 3, ownSpendBody);

  {
    settled.put(SETTLED_ID, 0, keyTxOut(1_000), 0);
    for (BuiltBlock b : List.of(b0, b1, own2)) {
      sink.applyBlock(b.point(), b.raw());
    }
  }

  private BlockValidator validator() {
    BlockValidator v = new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), 0);
    v.setEpochOfSlot(EpochSchedule.forNetwork("preview")::epochOf);
    return v;
  }

  private MultiPeerBranchLedgerGate gate(MultiPeerBranchLedgerGate.Mode mode) {
    BlockValidator v = validator();
    return MultiPeerBranchLedgerGate.configure(
        v, mode, false, new AnchoredBranchLedger(sink, v, null, null));
  }

  private ChainDbReorgExecutor.BranchLedgerValidator.Verdict judgeFork(
      MultiPeerBranchLedgerGate.Mode mode, BuiltBlock... candidate) {
    return gate(mode)
        .validate(
            b1.point(),
            /* forwardExtend= */ false,
            java.util.Arrays.stream(candidate).map(BuiltBlock::forkBlock).toList());
  }

  /** A fork at b1 that spends the settled output our own2 also spent — fine at the ancestor. */
  private BuiltBlock doubleSpendOfOurSpend() {
    return signedBlock(2, 301, b1.hash(), 9, spendTx(SETTLED_ID, 0, keyTxOut(1_000)));
  }

  /** A fork at b1 spending the output only our own2 created — absent at the ancestor. */
  private BuiltBlock spendOfOurOwnOutput() {
    return signedBlock(
        2, 301, b1.hash(), 10, spendTx(ConwayTx.txId(ownSpendBody), 0, keyTxOut(1_000)));
  }

  /** A slot in epoch 1 of preview, so a block there is past the boundary after the ancestor. */
  private static final long EPOCH1_SLOT = 86_400L + 7; // epoch 1 on preview

  private MultiPeerBranchLedgerGate gate(MultiPeerBranchLedgerGate.Mode mode, boolean cut) {
    BlockValidator v = validator();
    AnchoredBranchLedger ledger = new AnchoredBranchLedger(sink, v, null, null);
    return MultiPeerBranchLedgerGate.configure(
        v, mode, false, cut ? ledger.withBoundaryCut() : ledger);
  }

  /** Counts every call that could tick or read the live state beyond the handle. */
  private static final class FakeSource implements TickedLedgerView.Source {
    final AtomicInteger ticks = new AtomicInteger();
    final AtomicInteger handleReads = new AtomicInteger();
    final BoundaryViewHandle handle;

    FakeSource(BoundaryViewHandle handle) {
      this.handle = handle;
    }

    @Override
    public long currentEpoch() {
      return 0;
    }

    @Override
    public Optional<TickedLedgerView> tickedView(TickedLedgerView.Request request) {
      ticks.incrementAndGet(); // would run (and undo) a transition on the live state
      return Optional.empty();
    }

    @Override
    public Set<String> poolsChangedAtBoundary(long epoch) {
      ticks.incrementAndGet();
      return Set.of();
    }

    @Override
    public Optional<BoundaryViewHandle> boundaryView(long enteredEpoch, LedgerPoint parent) {
      handleReads.incrementAndGet();
      return handle != null && handle.enteredEpoch() == enteredEpoch && handle.parent().equals(parent)
          ? Optional.of(handle)
          : Optional.empty();
    }
  }

  private BoundaryViewHandle handleAtB1() {
    return new BoundaryViewHandle(0, 1, b1.point(), EPOCH1_SLOT, Map.of(), Map.of());
  }

  private AnchoredBranchLedger ledger;
  private BlockValidator v;

  private MultiPeerBranchLedgerGate gate(
      MultiPeerBranchLedgerGate.Mode mode, FakeSource source, boolean enforce) {
    v = validator();
    v.setTickedLedger(source);
    ledger =
        new AnchoredBranchLedger(sink, v, null, null)
            .withBoundaryCut()
            .withBoundaryJudgeEnforce(enforce);
    return MultiPeerBranchLedgerGate.configure(v, mode, false, ledger);
  }

  /** A first block of epoch 1, parent b1: fine ({@code good}) or spending a missing output. */
  private BuiltBlock crossing(boolean good) {
    return signedBlock(
        2,
        EPOCH1_SLOT,
        b1.hash(),
        11,
        spendTx(good ? SETTLED_ID : SyntheticConwayChain.filled(32, 0x7D), 0, keyTxOut(good ? 1_000 : 1)));
  }

  private static final ChainDbReorgExecutor.BranchLedgerValidator.Decision UNAVAILABLE =
      ChainDbReorgExecutor.BranchLedgerValidator.Decision.STATE_UNAVAILABLE;

  /** (-) gate off: a bad first block is admitted as before (held under ENFORCE) and counted. */
  @Test
  void gateOffCountsTheDisagreementAndKeepsTheOldAnswer() {
    FakeSource source = new FakeSource(handleAtB1());
    MultiPeerBranchLedgerGate g = gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, source, false);
    var verdict = g.validate(b1.point(), false, List.of(crossing(false).forkBlock()));
    assertEquals(UNAVAILABLE, verdict.decision(), "" + verdict);
    assertTrue(verdict.refuse(), "held, exactly as before the row");
    assertEquals(1, ledger.boundaryLegsJudged());
    assertEquals(1, ledger.boundaryLegDisagreements(), "the judge would have refused it");
    assertEquals(0, g.divergentBranches(), "gate off: no divergence reaches the verdict");
    assertEquals(1, g.boundaryUnjudged());
    assertEquals(0, source.ticks.get(), "nothing was ticked on the live state");
  }

  /** (+) gate off: a good first block is judged, agrees, and the old answer is unchanged. */
  @Test
  void gateOffAGoodFirstBlockIsJudgedWithoutADisagreement() {
    FakeSource source = new FakeSource(handleAtB1());
    MultiPeerBranchLedgerGate g = gate(MultiPeerBranchLedgerGate.Mode.MONITOR, source, false);
    var verdict = g.validate(b1.point(), false, List.of(crossing(true).forkBlock()));
    assertEquals(1, ledger.boundaryLegsJudged());
    assertEquals(0, ledger.boundaryLegDisagreements());
    assertEquals(1, g.validatedPartialBranches(), "still a partial validation: " + verdict);
    assertEquals(0, source.ticks.get());
  }

  /** (-) gate on: the divergence on the ticked state refuses the branch with the judge's reason. */
  @Test
  void gateOnARefusableFirstBlockIsRefused() {
    FakeSource source = new FakeSource(handleAtB1());
    MultiPeerBranchLedgerGate g = gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, source, true);
    var verdict = g.validate(b1.point(), false, List.of(crossing(false).forkBlock()));
    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID,
        verdict.decision(),
        "" + verdict);
    assertTrue(verdict.refuse());
    assertEquals(1, g.divergentBranches());
    assertEquals(0, source.ticks.get());
  }

  /** (+) gate on: a good first block makes the whole one-block branch validated, not partial. */
  @Test
  void gateOnAGoodFirstBlockIsValidated() {
    FakeSource source = new FakeSource(handleAtB1());
    MultiPeerBranchLedgerGate g = gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, source, true);
    var verdict = g.validate(b1.point(), false, List.of(crossing(true).forkBlock()));
    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.VALID,
        verdict.decision(),
        "" + verdict);
    assertFalse(verdict.refuse());
    assertEquals(1, g.validatedBranches());
    assertEquals(0, g.validatedPartialBranches());
    assertEquals(0, g.boundaryUnjudged());
  }

  /** Regression: no handle held for this transition leaves the walk cut, whatever the gate. */
  @Test
  void withoutAHandleTheBlockStaysUnjudged() {
    for (FakeSource source : List.of(new FakeSource(null), new FakeSource(handleOf(b0.point())))) {
      MultiPeerBranchLedgerGate g = gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, source, true);
      var verdict = g.validate(b1.point(), false, List.of(crossing(false).forkBlock()));
      assertEquals(UNAVAILABLE, verdict.decision(), "" + verdict);
      assertEquals(1, ledger.boundaryLegsNoHandle());
      assertEquals(0, ledger.boundaryLegsJudged());
      assertEquals(0, g.divergentBranches());
    }
  }

  private BoundaryViewHandle handleOf(LedgerPoint parent) {
    return new BoundaryViewHandle(0, 1, parent, EPOCH1_SLOT, Map.of(), Map.of());
  }

  /** Regression: only the FIRST block of the branch is judged on the handle; later ones stay cut. */
  @Test
  void aLeadingBlockKeepsTheOldCut() {
    FakeSource source = new FakeSource(handleAtB1());
    BuiltBlock c2 = signedBlock(2, 301, b1.hash(), 9, spendTx(SETTLED_ID, 0, keyTxOut(1_000)));
    BuiltBlock c3 =
        signedBlock(
            3,
            EPOCH1_SLOT,
            c2.hash(),
            11,
            spendTx(SyntheticConwayChain.filled(32, 0x7D), 0, keyTxOut(1)));
    MultiPeerBranchLedgerGate g = gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, source, true);
    var verdict = g.validate(b1.point(), false, List.of(c2.forkBlock(), c3.forkBlock()));
    assertEquals(UNAVAILABLE, verdict.decision(), "" + verdict);
    assertEquals(0, ledger.boundaryLegsJudged());
    assertEquals(1, g.boundaryUnjudged());
    assertEquals(0, g.divergentBranches());
  }

  /** Isolation: judging across the boundary leaves the live sink and the handle as they were. */
  @Test
  void judgingAcrossTheBoundaryLeavesLiveStateAndHandleUntouched() {
    BoundaryViewHandle handle = handleAtB1();
    FakeSource source = new FakeSource(handle);
    var appliedBefore = sink.appliedPoint();
    for (boolean enforce : new boolean[] {false, true}) {
      MultiPeerBranchLedgerGate g = gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, source, enforce);
      g.validate(b1.point(), false, List.of(crossing(true).forkBlock()));
      g.validate(b1.point(), false, List.of(crossing(false).forkBlock()));
    }
    assertEquals(appliedBefore, sink.appliedPoint(), "the live UTxO sink did not move");
    assertTrue(
        sink.handleAt(own2.point()).isPresent() && sink.handleAt(b1.point()).isPresent(),
        "every retained point is still there (rollback of the branch left no trace)");
    assertEquals(0, source.ticks.get(), "no transition was run on the live state");
    assertTrue(source.handleReads.get() > 0, "the handle was read");
    assertEquals(Map.of(), handle.updateRewards());
    assertEquals(Map.of(), handle.otherCredits());
  }

  // ── Fixture helpers (mirrors SinglePeerValidationWindowTest) ─────────────────────────────────

  private static BuiltBlock emptyBlock(long blockNo, long slot, byte[] prevHash, int vrfByte) {
    byte[] header = SyntheticConwayChain.header(blockNo, slot, prevHash, vrfByte, ISSUER, 0);
    byte[] raw =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header)
            .writeArrayHeader(0)
            .writeArrayHeader(0)
            .writeMapHeader(0)
            .writeArrayHeader(0) // invalid_transactions
            .toByteArray();
    return built(raw);
  }

  /** A block carrying {@code txBody}, witnessed by the fixture key. */
  private static BuiltBlock signedBlock(
      long blockNo, long slot, byte[] prevHash, int vrfByte, byte[] txBody) {
    byte[] header = SyntheticConwayChain.header(blockNo, slot, prevHash, vrfByte, ISSUER, 0);
    byte[] witnesses =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(VKEY)
            .writeBytes(Ed25519.sign(SEED, ConwayTx.txId(txBody)))
            .toByteArray();
    byte[] raw =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header)
            .writeArrayHeader(1)
            .writeEncoded(txBody)
            .writeArrayHeader(1)
            .writeEncoded(witnesses)
            .writeMapHeader(0)
            .writeArrayHeader(0)
            .toByteArray();
    return built(raw);
  }

  private static byte[] spendTx(byte[] txId, long index, byte[] output) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(txId)
        .writeUInt(index)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(output)
        .writeUInt(2)
        .writeUInt(0)
        .toByteArray();
  }

  /** An output locked by the fixture key. */
  private static byte[] keyTxOut(long coin) {
    byte[] address = new byte[29];
    address[0] = 0x60; // testnet enterprise key address
    System.arraycopy(KEY_HASH, 0, address, 1, 28);
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static BuiltBlock built(byte[] rawBlock) {
    BlockHeader header = BlockView.decode(rawBlock).header();
    byte[] storedHeader =
        SyntheticConwayChain.ns8Header(
            header.blockNo(),
            header.slot(),
            header.prevHash(),
            (int) header.vrfOutput()[0],
            ISSUER,
            header.opcertCounter());
    ChainDb.Block stored =
        new ChainDb.Block(
            header.blockNo(),
            header.slot(),
            header.headerHash(),
            header.prevHash(),
            storedHeader,
            rawBlock);
    LedgerPoint point = new LedgerPoint(header.slot(), header.headerHash());
    return new BuiltBlock(
        rawBlock, header, stored, point, new ReorgCoordinator.ForkBlock(stored, point, rawBlock));
  }

  private record BuiltBlock(
      byte[] raw,
      BlockHeader header,
      ChainDb.Block stored,
      LedgerPoint point,
      ReorgCoordinator.ForkBlock forkBlock) {
    byte[] hash() {
      return header.headerHash();
    }
  }

  private static final class MemorySettled implements SettledStore {
    private final Map<com.zw3rk.bean.storage.UtxoKey, UtxoLookup> values = new HashMap<>();
    private long slot = Long.MIN_VALUE;

    @Override
    public UtxoLookup lookup(byte[] txId, long ix) {
      return values.getOrDefault(
          new com.zw3rk.bean.storage.UtxoKey(txId, ix), UtxoLookup.ABSENT);
    }

    @Override
    public void put(byte[] txId, long ix, byte[] value, long slot) {
      values.put(new com.zw3rk.bean.storage.UtxoKey(txId, ix), new UtxoLookup.Present(value));
    }

    @Override
    public void delete(byte[] txId, long ix, long slot) {
      values.put(new com.zw3rk.bean.storage.UtxoKey(txId, ix), UtxoLookup.TOMBSTONE);
    }

    @Override
    public UtxoRun flush(long slot) {
      this.slot = slot;
      return null;
    }

    @Override
    public long highestFlushedSlot() {
      return slot;
    }
  }
}
