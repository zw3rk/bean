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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ChainExtension;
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
 * Regression for <b>C5</b> (DEFECTS.md; FR fork-risk triage, Tier 1): the multi-peer branch ledger
 * gate shipped as MONITOR, so a header-bound branch whose block fails phase-1 was adopted through
 * {@code ReorgCoordinator} and judged only afterwards, on the async worker. Owner decision of
 * 2026-11-14: the default is ENFORCE — judge before adopting, as upstream's chain selection
 * validates a candidate through the LedgerDB before {@code switchTo} (ouroboros-consensus {@code
 * Storage/ChainDB/Impl/ChainSel.hs:1287-1347} at {@code release-ouroboros-consensus-4.2.0.0}).
 *
 * <p>Every case uses the <em>shipped default</em>, {@code Mode.parse(null)}, through the production
 * install decision ({@link MultiPeerBranchLedgerGate#configure}) and a real {@link
 * ChainDbReorgExecutor} over a real {@link ChainDb} and {@link MultiForkUtxoSink}, never the system
 * property (another test in the same JVM must not be able to make this one lie). The
 * forward-extension cases are {@link Regression_la1_multipeer_ledger_gate_default_admits}.
 *
 * <ul>
 *   <li>(−) a fork below the tip that fails phase-1 at its ancestor is not adopted;
 *   <li>(+) a valid fork below the tip is adopted;
 *   <li>a fork whose ancestor state is not available <em>yet</em> is held ({@code HELD_UNJUDGED}),
 *       not rejected, and the same branch is adopted once its state is there;
 *   <li>the first block of a snapshot-less chain (its parent is the origin) is judged, not held for
 *       ever, and an invalid one is still refused;
 *   <li>the default degrades without a validator; only an explicit {@code enforce} refuses to boot.
 * </ul>
 */
final class Regression_c5_default_gate_judges_before_adopt {

  private static final MultiPeerBranchLedgerGate.Mode SHIPPED_DEFAULT =
      MultiPeerBranchLedgerGate.Mode.parse(null);

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);

  private static final byte[] SEED = SyntheticConwayChain.filled(32, 0x33);
  private static final byte[] VKEY = Ed25519.derivePublicKey(SEED);
  private static final byte[] KEY_HASH = Blake2b.hash224(VKEY);

  /** A key-locked output present in the settled base, i.e. at every ancestor below. */
  private static final byte[] SETTLED_ID = SyntheticConwayChain.filled(32, 0x6A);

  // ── The default ──────────────────────────────────────────────────────────────────────────────

  @Test
  void theShippedDefaultIsEnforceAndOnlyMonitorOrOffRelaxIt() {
    // (−) before C5: parse(null), parse("") and an unrecognised value all resolved to MONITOR.
    assertEquals(MultiPeerBranchLedgerGate.Mode.ENFORCE, SHIPPED_DEFAULT);
    assertEquals(MultiPeerBranchLedgerGate.Mode.ENFORCE, MultiPeerBranchLedgerGate.Mode.parse(" "));
    assertEquals(
        MultiPeerBranchLedgerGate.Mode.ENFORCE, MultiPeerBranchLedgerGate.Mode.parse("monitr"));
    assertEquals(
        MultiPeerBranchLedgerGate.Mode.ENFORCE, MultiPeerBranchLedgerGate.Mode.parse("enforce"));
    // (+) the escape hatch that already existed stays.
    assertEquals(
        MultiPeerBranchLedgerGate.Mode.MONITOR, MultiPeerBranchLedgerGate.Mode.parse(" Monitor "));
    assertEquals(MultiPeerBranchLedgerGate.Mode.OFF, MultiPeerBranchLedgerGate.Mode.parse("off"));
    assertTrue(
        MultiPeerBranchLedgerGate.installReport(SHIPPED_DEFAULT, true).contains("HELD"),
        "the boot line says an unjudgeable branch is held, not rejected");
  }

  // ── A fork below the tip, judged at its exact ancestor ───────────────────────────────────────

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
  }

  private static BlockValidator validator(Map<Transaction.Input, UtxoEntry> live) {
    BlockValidator v = new BlockValidator(live, new ProtocolParams(0, 0), 0);
    v.setEpochOfSlot(EpochSchedule.forNetwork("preview")::epochOf);
    return v;
  }

  private static MultiPeerBranchLedgerGate defaultGate(BlockValidator v, MultiForkUtxoSink over) {
    return MultiPeerBranchLedgerGate.configure(
        v, SHIPPED_DEFAULT, false, new AnchoredBranchLedger(over, v, null, null));
  }

  private ChainDbReorgExecutor executor(
      ChainDb db, MultiForkUtxoSink over, MultiPeerBranchLedgerGate gate, BuiltBlock... fetchable) {
    Map<String, ReorgCoordinator.ForkBlock> byHash = new HashMap<>();
    for (BuiltBlock b : fetchable) {
      byHash.put(HexFormat.of().formatHex(b.hash()), b.forkBlock());
    }
    ChainDbReorgExecutor executor =
        new ChainDbReorgExecutor(
            db,
            new ReorgCoordinator(db, over),
            headers ->
                Optional.of(
                    headers.stream()
                        .map(h -> byHash.get(HexFormat.of().formatHex(h.headerHash())))
                        .toList()));
    executor.setBranchLedgerValidator(gate);
    return executor;
  }

  private void storeOurChain(ChainDb db) {
    for (BuiltBlock b : List.of(b0, b1, own2)) {
      db.addBlock(b.stored());
    }
  }

  private void foldOurChain(BuiltBlock... blocks) {
    for (BuiltBlock b : blocks) {
      sink.applyBlock(b.point(), b.raw());
    }
  }

  @Test
  void theDefaultRefusesAForkThatFailsPhase1AtItsAncestor(@TempDir Path dir) {
    // (−) before C5 the default was MONITOR: this fork (it spends the output only OUR own2
    // created, so it is invalid at b1) was SWITCHED to and judged after the fact.
    foldOurChain(b0, b1, own2);
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      storeOurChain(db);
      BuiltBlock bad =
          signedBlock(
              2, 301, b1.hash(), 10, spendTx(ConwayTx.txId(ownSpendBody), 0, keyTxOut(1_000)));
      BuiltBlock badNext = emptyBlock(3, 400, bad.hash(), 12);
      MultiPeerBranchLedgerGate gate = defaultGate(validator(new HashMap<>()), sink);

      var report =
          executor(db, sink, gate, bad, badNext)
              .executeReport(
                  b0.hash(), List.of(b0.header(), b1.header(), bad.header(), badNext.header()));

      assertEquals(ChainSelection.Outcome.REJECTED_INVALID, report.outcome());
      assertArrayEquals(own2.hash(), db.tip().orElseThrow().hash(), "ChainDb untouched");
      assertEquals(own2.point(), sink.appliedPoint().orElseThrow(), "the UTxO sink untouched");
      assertEquals(1, gate.divergentBranches());
      assertEquals(1, gate.refusedBranches());
      assertEquals(0, gate.monitorJudged(), "judged on the follow thread, before the switch");
      gate.close();
    }
  }

  @Test
  void theDefaultSwitchesToAValidFork(@TempDir Path dir) {
    // (+) the valid sibling: it double-spends what our own2 spent, which is fine at b1.
    foldOurChain(b0, b1, own2);
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      storeOurChain(db);
      BuiltBlock good = signedBlock(2, 301, b1.hash(), 9, spendTx(SETTLED_ID, 0, keyTxOut(1_000)));
      BuiltBlock goodNext = emptyBlock(3, 400, good.hash(), 11);
      MultiPeerBranchLedgerGate gate = defaultGate(validator(new HashMap<>()), sink);

      var report =
          executor(db, sink, gate, good, goodNext)
              .executeReport(
                  b0.hash(), List.of(b0.header(), b1.header(), good.header(), goodNext.header()));

      assertEquals(ChainSelection.Outcome.SWITCHED, report.outcome());
      assertArrayEquals(goodNext.hash(), db.tip().orElseThrow().hash());
      assertEquals(1, gate.validatedBranches());
      assertEquals(0, gate.refusedBranches());
      gate.close();
    }
  }

  // ── Not judgeable YET is held, not rejected, and adopted once judgeable ──────────────────────

  @Test
  void aForkWhoseAncestorStateIsNotThereYetIsHeldAndAdoptedOnceItIs(@TempDir Path dir) {
    // The UTxO sink lags the chain store: it has folded b0 only, so the state at the fork's
    // ancestor b1 is not retained yet (MultiForkUtxoSink#handleAt: "absence means the sink is
    // lagging"). The default must neither adopt the fork unjudged (C5) nor treat it as invalid.
    foldOurChain(b0);
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      storeOurChain(db);
      BuiltBlock good = signedBlock(2, 301, b1.hash(), 9, spendTx(SETTLED_ID, 0, keyTxOut(1_000)));
      BuiltBlock goodNext = emptyBlock(3, 400, good.hash(), 11);
      MultiPeerBranchLedgerGate gate = defaultGate(validator(new HashMap<>()), sink);
      ChainDbReorgExecutor executor = executor(db, sink, gate, good, goodNext);
      List<BlockHeader> candidate =
          List.of(b0.header(), b1.header(), good.header(), goodNext.header());

      var held = executor.executeReport(b0.hash(), candidate);

      assertEquals(
          ChainSelection.Outcome.HELD_UNJUDGED,
          held.outcome(),
          "cannot judge yet is a hold, not REJECTED_INVALID");
      assertArrayEquals(own2.hash(), db.tip().orElseThrow().hash(), "nothing adopted unjudged");
      assertEquals(1, gate.unavailableBranches());
      assertEquals(0, gate.divergentBranches(), "and it was not counted as a divergence");

      // The sink catches up; the SAME candidate is offered again and is now judged and adopted.
      foldOurChain(b1, own2);
      var adopted = executor.executeReport(b0.hash(), candidate);

      assertEquals(
          ChainSelection.Outcome.SWITCHED,
          adopted.outcome(),
          "the hold left nothing behind that refuses the branch later");
      assertArrayEquals(goodNext.hash(), db.tip().orElseThrow().hash());
      assertEquals(1, gate.validatedBranches());
      gate.close();
    }
  }

  // ── The first block of a snapshot-less chain ─────────────────────────────────────────────────

  private static Map<Transaction.Input, UtxoEntry> genesisLive() {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(
        new Transaction.Input(SETTLED_ID, 0),
        new UtxoEntry(1_000, Credential.keyHash(KEY_HASH), MultiAsset.EMPTY));
    return live;
  }

  /** A snapshot-less chain store, as {@code FullNodeMain#openChainDb} opens it: origin parent. */
  private static ChainDb originChainDb(Path dir) {
    return new ChainDb(
        new ImmutableDb(dir.resolve("immutable")),
        8,
        new ChainExtension.Parent(-1L, -1L, new byte[0]),
        false);
  }

  private static MultiForkUtxoSink atOrigin() {
    MemorySettled genesis = new MemorySettled();
    genesis.put(SETTLED_ID, 0, keyTxOut(1_000), 0);
    return new MultiForkUtxoSink(
        new MultiForkUtxo(genesis, "main"), "main", null, FullNodeMain.GENESIS_POINT, 8, 8);
  }

  @Test
  void theFirstBlockOfASnapshotLessChainIsJudgedAndAdopted(@TempDir Path dir) {
    // (−) before: an empty chain store whose ledger sits at GENESIS_POINT (32 zero bytes) and a
    // first block whose parent is the origin (an empty prev_hash) matched no known ancestor, so an
    // enforcing gate held block 0 for ever: a fresh snapshot-less boot (the magic-164 path) could
    // never adopt anything.
    MultiForkUtxoSink origin = atOrigin();
    try (ChainDb db = originChainDb(dir)) {
      BuiltBlock first =
          signedBlock(0, 100, new byte[0], 1, spendTx(SETTLED_ID, 0, keyTxOut(1_000)));
      BuiltBlock second = emptyBlock(1, 200, first.hash(), 2);
      MultiPeerBranchLedgerGate gate = defaultGate(validator(genesisLive()), origin);

      var report =
          executor(db, origin, gate, first, second)
              .executeReport(new byte[0], List.of(first.header(), second.header()));

      assertEquals(ChainSelection.Outcome.SWITCHED, report.outcome());
      assertArrayEquals(second.hash(), db.tip().orElseThrow().hash());
      assertEquals(1, gate.validatedBranches());
      assertEquals(0, gate.unavailableBranches());
      gate.close();
    }
  }

  @Test
  void aFirstChunkThatCrossesAnEpochBoundaryIsCutNotHeld(@TempDir Path dir) {
    // (−) before, the executor never cut a bootstrap chunk at an epoch boundary: judged as a
    // forward extension of the origin, a first chunk reaching into epoch 1 left blocks unjudged,
    // which ENFORCE does not adopt, so the very first chunk was held on every attempt.
    MultiForkUtxoSink origin = atOrigin();
    try (ChainDb db = originChainDb(dir)) {
      long epoch1 = EpochSchedule.forNetwork("preview").firstSlotOf(1);
      BuiltBlock first = emptyBlock(0, 100, new byte[0], 1);
      BuiltBlock second = emptyBlock(1, epoch1 + 10, first.hash(), 2);
      MultiPeerBranchLedgerGate gate = defaultGate(validator(genesisLive()), origin);
      ChainDbReorgExecutor executor = executor(db, origin, gate, first, second);

      var leg = executor.executeReport(new byte[0], List.of(first.header(), second.header()));

      assertEquals(ChainSelection.Outcome.SWITCHED, leg.outcome());
      assertEquals(1, leg.chunkBlocks(), "cut at the boundary: only epoch 0's leg is adopted");
      assertArrayEquals(first.hash(), db.tip().orElseThrow().hash());

      var next = executor.executeReport(new byte[0], List.of(first.header(), second.header()));

      assertEquals(ChainSelection.Outcome.SWITCHED, next.outcome(), "the next leg, judged next");
      assertArrayEquals(second.hash(), db.tip().orElseThrow().hash());
      assertEquals(0, gate.unavailableBranches());
      gate.close();
    }
  }

  @Test
  void anInvalidFirstBlockOfASnapshotLessChainIsStillRefused(@TempDir Path dir) {
    // (−) the same origin case must not wave the first block through: unwitnessed spend.
    MultiForkUtxoSink origin = atOrigin();
    try (ChainDb db = originChainDb(dir)) {
      BuiltBlock first =
          unwitnessedBlock(0, 100, new byte[0], 1, spendTx(SETTLED_ID, 0, keyTxOut(1_000)));
      MultiPeerBranchLedgerGate gate = defaultGate(validator(genesisLive()), origin);

      var report =
          executor(db, origin, gate, first).executeReport(new byte[0], List.of(first.header()));

      assertEquals(ChainSelection.Outcome.REJECTED_INVALID, report.outcome());
      assertTrue(db.tip().isEmpty(), "nothing stored");
      assertEquals(1, gate.divergentBranches());
      gate.close();
    }
  }

  // ── Boot: the default degrades without a validator; an explicit enforce refuses to boot ──────

  @Test
  void theDefaultDegradesWithoutAValidatorButAnExplicitEnforceRefusesToBoot() {
    // (+) a node with no BlockValidator (a pure relay with no UTxO view) boots under the default,
    // with the loud NOT INSTALLED line, exactly as under the old MONITOR default.
    assertNull(MultiPeerBranchLedgerGate.configure(null, SHIPPED_DEFAULT, false));
    assertNull(MultiPeerBranchLedgerGate.requestedMode(null));
    assertNull(MultiPeerBranchLedgerGate.requestedMode("  "));
    assertDoesNotThrow(
        () ->
            MultiPeerBranchLedgerGate.requireValidatorUnderEnforce(
                MultiPeerBranchLedgerGate.requestedMode(null), false));
    assertTrue(
        MultiPeerBranchLedgerGate.installReport(SHIPPED_DEFAULT, false).contains("NOT INSTALLED"));
    // (−) an operator who names enforce still never has it silently dropped.
    IllegalStateException fatal =
        assertThrows(
            IllegalStateException.class,
            () ->
                MultiPeerBranchLedgerGate.requireValidatorUnderEnforce(
                    MultiPeerBranchLedgerGate.requestedMode("enforce"), false));
    assertTrue(fatal.getMessage().contains("refusing to boot"), fatal.getMessage());
  }

  // ── Fixture helpers (mirror Regression_la1_gate_reconstructs_ancestor_state) ─────────────────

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
    byte[] witnesses =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(VKEY)
            .writeBytes(Ed25519.sign(SEED, ConwayTx.txId(txBody)))
            .toByteArray();
    return blockWith(blockNo, slot, prevHash, vrfByte, txBody, witnesses);
  }

  /** A block carrying {@code txBody} with an empty witness set — MissingVKeyWitness. */
  private static BuiltBlock unwitnessedBlock(
      long blockNo, long slot, byte[] prevHash, int vrfByte, byte[] txBody) {
    return blockWith(
        blockNo, slot, prevHash, vrfByte, txBody, new CborWriter().writeMapHeader(0).toByteArray());
  }

  private static BuiltBlock blockWith(
      long blockNo, long slot, byte[] prevHash, int vrfByte, byte[] txBody, byte[] witnesses) {
    byte[] header = SyntheticConwayChain.header(blockNo, slot, prevHash, vrfByte, ISSUER, 0);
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
      return values.getOrDefault(new com.zw3rk.bean.storage.UtxoKey(txId, ix), UtxoLookup.ABSENT);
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
