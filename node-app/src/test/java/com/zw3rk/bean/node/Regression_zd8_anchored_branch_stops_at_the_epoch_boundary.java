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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD8: the anchored branch route judged a block past the anchor's epoch against the anchor's
 * pre-transition accounts, governance and UTxO (only the committee was masked), so a canonical
 * first block of an epoch could report a false divergence, and an enforcing gate refused it. With
 * {@link AnchoredBranchLedger#withBoundaryCut()} the walk stops at the boundary: the leading blocks
 * are judged; the rest are boundary-unjudged, held under ENFORCE without a false divergence.
 */
final class Regression_zd8_anchored_branch_stops_at_the_epoch_boundary {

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
  private static final long EPOCH1_SLOT = 86_400L * 5 + 7;

  private MultiPeerBranchLedgerGate gate(MultiPeerBranchLedgerGate.Mode mode, boolean cut) {
    BlockValidator v = validator();
    AnchoredBranchLedger ledger = new AnchoredBranchLedger(sink, v, null, null);
    return MultiPeerBranchLedgerGate.configure(
        v, mode, false, cut ? ledger.withBoundaryCut() : ledger);
  }

  /** A fork at b1: epoch-0 block c2 (fine), then c3 in epoch 1 that spends a missing output. */
  private List<ReorgCoordinator.ForkBlock> forkAcrossTheBoundary() {
    BuiltBlock c2 = signedBlock(2, 301, b1.hash(), 9, spendTx(SETTLED_ID, 0, keyTxOut(1_000)));
    BuiltBlock c3 =
        signedBlock(
            3,
            EPOCH1_SLOT,
            c2.hash(),
            11,
            spendTx(SyntheticConwayChain.filled(32, 0x7C), 0, keyTxOut(1)));
    assertTrue(
        EpochSchedule.forNetwork("preview").epochOf(EPOCH1_SLOT)
            > EpochSchedule.forNetwork("preview").epochOf(b1.point().slot()));
    return List.of(c2.forkBlock(), c3.forkBlock());
  }

  /** The cut reports missing state under ENFORCE while MONITOR remains non-refusing. */
  @Test
  void aBlockPastTheBoundaryIsCountedUnjudgedAndHeldUnderEnforce() {
    for (MultiPeerBranchLedgerGate.Mode mode :
        List.of(MultiPeerBranchLedgerGate.Mode.MONITOR, MultiPeerBranchLedgerGate.Mode.ENFORCE)) {
      MultiPeerBranchLedgerGate g = gate(mode, true);
      var verdict = g.validate(b1.point(), false, forkAcrossTheBoundary());
      boolean enforce = mode == MultiPeerBranchLedgerGate.Mode.ENFORCE;
      assertEquals(
          enforce
              ? ChainDbReorgExecutor.BranchLedgerValidator.Decision.STATE_UNAVAILABLE
              : ChainDbReorgExecutor.BranchLedgerValidator.Decision.VALID,
          verdict.decision(),
          "" + mode);
      assertEquals(enforce, verdict.refuse(), mode + ": an unjudged suffix is held under ENFORCE");
      assertEquals(1, g.boundaryUnjudged(), mode + ": one block lies past the boundary");
      assertEquals(0, g.divergentBranches(), mode + ": no false divergence");
      // C5: a branch with an unjudged block is not "validated"; it has its own counter.
      assertEquals(0, g.validatedBranches(), mode + ": not counted as validated");
      assertEquals(enforce ? 0 : 1, g.validatedPartialBranches(), mode + ": monitor-only partial");
    }
  }

  /** (+) a fork wholly before the boundary is a plain validation (the partial counter stays 0). */
  @Test
  void aForkBeforeTheBoundaryIsStillCountedValidated() {
    MultiPeerBranchLedgerGate g = gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, true);
    g.validate(b1.point(), false, List.of(doubleSpendOfOurSpend().forkBlock()));
    assertEquals(1, g.validatedBranches());
    assertEquals(0, g.validatedPartialBranches());
  }

  /** (-) without the cut the same fork is judged against pre-boundary state (the old behaviour). */
  @Test
  void withoutTheCutTheBlockPastTheBoundaryIsJudgedAgainstPreBoundaryState() {
    MultiPeerBranchLedgerGate g = gate(MultiPeerBranchLedgerGate.Mode.MONITOR, false);
    g.validate(b1.point(), false, forkAcrossTheBoundary());
    assertEquals(0, g.boundaryUnjudged(), "nothing is cut");
    assertTrue(
        g.divergentBranches() + g.unavailableBranches() > 0,
        "the epoch-1 block is judged (here: divergent or unavailable), which the cut avoids");
  }

  /**
   * Q5: a fork whose FIRST block starts an epoch would be judged against the balances from before
   * the payout (a reachable false refusal under ENFORCE). The production composition wires the cut,
   * which stops the walk at that block: nothing is judged and the branch is held. Here the block
   * spends an output the pre-boundary state does not hold, standing for any rule the boundary
   * changes the answer of.
   */
  @Test
  void aForkWhoseFirstBlockStartsAnEpochIsNotJudgedAgainstPreBoundaryState() {
    BuiltBlock first =
        signedBlock(
            2,
            EPOCH1_SLOT,
            b1.hash(),
            11,
            spendTx(SyntheticConwayChain.filled(32, 0x7D), 0, keyTxOut(1)));
    var fork = List.of(first.forkBlock());

    MultiPeerBranchLedgerGate cut = gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, true);
    var verdict = cut.validate(b1.point(), false, fork);
    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.STATE_UNAVAILABLE,
        verdict.decision(),
        "" + verdict);
    assertTrue(verdict.refuse(), "hold without falsely declaring the branch invalid");
    assertEquals(1, cut.boundaryUnjudged());
    assertEquals(0, cut.validatedBranches(), "an unjudged branch is not validated");
    assertEquals(0, cut.validatedPartialBranches());

    // (-) without the cut the same block is judged on the pre-boundary state: the reachable
    // false divergence the cut exists to prevent.
    MultiPeerBranchLedgerGate uncut = gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, false);
    uncut.validate(b1.point(), false, fork);
    assertTrue(uncut.divergentBranches() + uncut.unavailableBranches() > 0);
  }

  /** (+) a divergence in the leading blocks, before the boundary, is still found and refused. */
  @Test
  void aDivergenceBeforeTheBoundaryIsStillReportedAndRefusedByEnforce() {
    BuiltBlock bad =
        signedBlock(
            2, 301, b1.hash(), 9, spendTx(SyntheticConwayChain.filled(32, 0x7A), 0, keyTxOut(1)));
    BuiltBlock c3 = emptyBlock(3, EPOCH1_SLOT, bad.hash(), 11);
    MultiPeerBranchLedgerGate g = gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, true);
    var verdict = g.validate(b1.point(), false, List.of(bad.forkBlock(), c3.forkBlock()));
    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID, verdict.decision());
    assertTrue(verdict.refuse(), "the leading block is judged and refused");
    assertEquals(1, g.boundaryUnjudged());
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
