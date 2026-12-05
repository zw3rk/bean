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
 * Regression for <b>L-A1</b> (2026-09-18 review; re-ranked 2026-09-21 as "the blocker is wiring,
 * not machinery"): {@link MultiPeerBranchLedgerGate} answered {@code STATE_UNAVAILABLE} for every
 * branch that was not a forward extension of our tip — every genuine reorg and the bootstrap branch
 * of every fresh snapshot boot — claiming the ancestor state was "not reconstructible here". {@code
 * SinglePeerValidationWindow.prepare} already reconstructed exactly that state (the UTxO handle at
 * the ancestor, reward/cert/governance history, per-epoch parameters), fail-closed. So under an
 * operator-chosen ENFORCE the node could never switch forks and never adopt its first branch.
 *
 * <p>The fix shares that machinery ({@link AnchoredBranchLedger}) with the gate, and has the
 * executor hand over the exact ancestor point. <b>No default changes</b>: MONITOR still adopts
 * whatever it finds; these tests pin what ENFORCE would do if an operator chose it.
 *
 * <p>The discriminating cases judge a fork whose verdict against the ancestor differs from its
 * verdict against the live tip, in both directions, so a gate that quietly fell back to the live
 * view cannot pass.
 */
final class Regression_la1_gate_reconstructs_ancestor_state {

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

  // ── (−) was STATE_UNAVAILABLE; (+) now judged against the exact ancestor ─────────────────────

  @Test
  void aValidForkBelowTheTipIsValidEvenThoughTheLiveTipAlreadySpentItsInput() {
    BuiltBlock c2 = doubleSpendOfOurSpend();
    BuiltBlock c3 = emptyBlock(3, 400, c2.hash(), 11);

    for (MultiPeerBranchLedgerGate.Mode mode :
        List.of(MultiPeerBranchLedgerGate.Mode.MONITOR, MultiPeerBranchLedgerGate.Mode.ENFORCE)) {
      var verdict = judgeFork(mode, c2, c3);
      assertEquals(
          ChainDbReorgExecutor.BranchLedgerValidator.Decision.VALID,
          verdict.decision(),
          mode + ": judged at b1, where the settled output is unspent: " + verdict);
      assertFalse(verdict.refuse(), mode + ": an enforcing node can now switch forks");
    }
  }

  @Test
  void aForkSpendingAnOutputOnlyOurBranchCreatedIsInvalidAndEnforceRefusesIt() {
    BuiltBlock c2 = spendOfOurOwnOutput();

    var monitor = judgeFork(MultiPeerBranchLedgerGate.Mode.MONITOR, c2);
    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID,
        monitor.decision(),
        "the live tip HAS this output; the ancestor does not — judged at the ancestor: " + monitor);
    assertFalse(monitor.refuse(), "MONITOR is persist-only — unchanged default");

    var enforce = judgeFork(MultiPeerBranchLedgerGate.Mode.ENFORCE, c2);
    assertEquals(ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID, enforce.decision());
    assertTrue(enforce.refuse(), "ENFORCE refuses a fork that is invalid at its ancestor");
  }

  /**
   * C5-PP (review of f11efccf3, item 4): a fork leg the per-epoch validator cannot judge is HELD on
   * the anchored path, never passed as clean. Before f11efccf3 the gate's anchored per-block judge
   * read only the phase lists and dropped {@code unjudgeable}. FS-J2's boundary-view case cannot
   * arise on a per-epoch fork (it has no epoch map and no ticked ledger,
   * BlockValidator#boundaryViews), so the reachable trigger is parameters that may not be the
   * chain's: an invalid fork is then STATE_UNAVAILABLE carrying the leg's reason, and a valid one
   * stays VALID.
   */
  @Test
  void underUnknownParametersAnInvalidForkIsHeldWithTheLegsReasonAndAValidOneStaysValid() {
    BlockValidator v = validator();
    v.markProtocolParamsUncertain(
        EpochSchedule.forNetwork("preview").epochOf(b1.point().slot()),
        "test: this epoch's parameters are not known");
    MultiPeerBranchLedgerGate g =
        MultiPeerBranchLedgerGate.configure(
            v,
            MultiPeerBranchLedgerGate.Mode.ENFORCE,
            false,
            new AnchoredBranchLedger(sink, v, null, null));

    var held = g.validate(b1.point(), false, List.of(spendOfOurOwnOutput().forkBlock()));
    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.STATE_UNAVAILABLE,
        held.decision(),
        "held, not refused as invalid: " + held);
    assertTrue(held.refuse(), "ENFORCE still does not adopt it");
    assertTrue(
        held.detail().contains("test: this epoch's parameters are not known"),
        "the leg's own reason, propagated from the fork's judgement: " + held.detail());

    var valid = g.validate(b1.point(), false, List.of(doubleSpendOfOurSpend().forkBlock()));
    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.VALID, valid.decision(), "" + valid);
  }

  // ── Fail-closed ──────────────────────────────────────────────────────────────────────────────

  @Test
  void anAncestorWhoseStateIsNotRetainedStaysUnavailableAndEnforceRefuses() {
    LedgerPoint unknown = new LedgerPoint(200, SyntheticConwayChain.filled(32, 0x7F));
    var verdict =
        gate(MultiPeerBranchLedgerGate.Mode.ENFORCE)
            .validate(unknown, false, List.of(doubleSpendOfOurSpend().forkBlock()));

    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.STATE_UNAVAILABLE, verdict.decision());
    assertTrue(verdict.refuse(), "never judged against a guessed state");
  }

  @Test
  void withNoSlotToEpochScheduleTheEffectiveParametersAreUnknownSoItIsUnavailable() {
    BlockValidator v = new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), 0);
    MultiPeerBranchLedgerGate g =
        MultiPeerBranchLedgerGate.configure(
            v,
            MultiPeerBranchLedgerGate.Mode.ENFORCE,
            false,
            new AnchoredBranchLedger(sink, v, null, null));

    var verdict = g.validate(b1.point(), false, List.of(doubleSpendOfOurSpend().forkBlock()));

    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.STATE_UNAVAILABLE, verdict.decision());
    assertTrue(verdict.refuse());
  }

  @Test
  void withoutAncestorReconstructionTheGateBehavesExactlyAsBefore() {
    // The 3-arg configure (used by the older characterization tests) wires no reconstruction.
    var verdict =
        MultiPeerBranchLedgerGate.configure(
                validator(), MultiPeerBranchLedgerGate.Mode.ENFORCE, false)
            .validate(b1.point(), false, List.of(doubleSpendOfOurSpend().forkBlock()));

    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.STATE_UNAVAILABLE, verdict.decision());
    assertTrue(verdict.refuse());
  }

  // ── Bootstrap: an empty chain store, the sink at the snapshot point ──────────────────────────

  @Test
  void aBootstrapBranchIsJudgedAgainstTheSnapshotPointTheLedgerIsAppliedAt() {
    byte[] snapshotHash = SyntheticConwayChain.filled(32, 0x5E);
    MemorySettled snap = new MemorySettled();
    snap.put(SETTLED_ID, 0, keyTxOut(1_000), 0);
    MultiForkUtxoSink atSnapshot =
        new MultiForkUtxoSink(
            new MultiForkUtxo(snap, "main"), "main", null, new LedgerPoint(50, snapshotHash), 8, 8);
    BlockValidator v = validator();
    MultiPeerBranchLedgerGate g =
        MultiPeerBranchLedgerGate.configure(
            v,
            MultiPeerBranchLedgerGate.Mode.ENFORCE,
            false,
            new AnchoredBranchLedger(atSnapshot, v, null, null));

    BuiltBlock first =
        signedBlock(0, 100, snapshotHash, 1, spendTx(SETTLED_ID, 0, keyTxOut(1_000)));
    var valid = g.validate(null, false, List.of(first.forkBlock()));
    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.VALID,
        valid.decision(),
        "ENFORCE no longer refuses the first branch of a fresh boot: " + valid);
    assertFalse(valid.refuse());

    BuiltBlock bad =
        signedBlock(
            0,
            100,
            snapshotHash,
            2,
            spendTx(SyntheticConwayChain.filled(32, 0x7A), 0, keyTxOut(1)));
    var invalid = g.validate(null, false, List.of(bad.forkBlock()));
    assertEquals(ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID, invalid.decision());
    assertTrue(invalid.refuse());

    BuiltBlock foreign = emptyBlock(0, 100, SyntheticConwayChain.filled(32, 0x5F), 3);
    var unlinked = g.validate(null, false, List.of(foreign.forkBlock()));
    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.STATE_UNAVAILABLE,
        unlinked.decision(),
        "a bootstrap branch that does not extend the applied point has no known ancestor");
    assertTrue(unlinked.refuse());
  }

  // ── Through the real executor: the ancestor point reaches the gate ───────────────────────────

  @Test
  void anEnforcingExecutorSwitchesToAValidForkAndRefusesAnInvalidOne(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      for (BuiltBlock b : List.of(b0, b1, own2)) {
        db.addBlock(b.stored());
      }
      BuiltBlock bad = spendOfOurOwnOutput();
      BuiltBlock badNext = emptyBlock(3, 400, bad.hash(), 12);
      Map<String, ReorgCoordinator.ForkBlock> byHash = new HashMap<>();
      BuiltBlock good = doubleSpendOfOurSpend();
      BuiltBlock goodNext = emptyBlock(3, 400, good.hash(), 11);
      for (BuiltBlock b : List.of(bad, badNext, good, goodNext)) {
        byHash.put(HexFormat.of().formatHex(b.hash()), b.forkBlock());
      }
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(
              db,
              new ReorgCoordinator(db, sink),
              headers ->
                  Optional.of(
                      headers.stream()
                          .map(h -> byHash.get(HexFormat.of().formatHex(h.headerHash())))
                          .toList()));
      executor.setBranchLedgerValidator(gate(MultiPeerBranchLedgerGate.Mode.ENFORCE));

      var refused =
          executor.executeReport(
              b0.hash(), List.of(b0.header(), b1.header(), bad.header(), badNext.header()));
      assertEquals(ChainSelection.Outcome.REJECTED_INVALID, refused.outcome());
      assertArrayEquals(own2.hash(), db.tip().orElseThrow().hash(), "ChainDb untouched");
      assertEquals(own2.point(), sink.appliedPoint().orElseThrow(), "sink untouched");

      var switched =
          executor.executeReport(
              b0.hash(), List.of(b0.header(), b1.header(), good.header(), goodNext.header()));
      assertEquals(
          ChainSelection.Outcome.SWITCHED,
          switched.outcome(),
          "before L-A1 an enforcing executor refused every genuine reorg as unjudgeable");
      assertArrayEquals(goodNext.hash(), db.tip().orElseThrow().hash());
    }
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
