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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Restart wedge (live 2026-12-01, leios producer): after an OOM restart the node rebuilt CertState
 * from the local chain, then — before the fast-restart UTxO window replay ran — forged its own
 * block on the settled tip and folded it into the live ledger. The sink jumped ahead to the forge
 * point, so the replay's window blocks (all at/below the sink's point) were skipped by the
 * slot-based idempotency guard and recorded no ancestor checkpoints. Every peer branch then forked
 * at the settled tip, whose exact UTxO handle was not retained: the ledger gate held every branch
 * ({@code HELD_UNJUDGED}, "REFUSING adoption") while the forge gate refused to extend a
 * behind-chain — a permanent wedge (tip frozen, network moving on).
 *
 * <p>Fixture mirrors the restart shape: {@code b0 <- b1 <- b2 <- b3 <- b4} settled on disk
 * (b3 spends a settled output, so the window carries state), the durable overlay checkpoint at
 * {@code b2} (behind the chain-store tip), our own forge {@code b5} folded before the replay,
 * then {@link SettledSinkReplay} over {@code (b2, tip]}. A fork at the settled tip {@code b4}
 * (rollback depth 1, within {@code k}) that spends b3's output must be judged — never held for
 * ever — while a fork below the checkpoint stays held and a forward extension stays valid.
 */
final class Regression_restart_wedge_ancestor_handle {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);

  private static final byte[] SEED = SyntheticConwayChain.filled(32, 0x33);
  private static final byte[] VKEY = Ed25519.derivePublicKey(SEED);
  private static final byte[] KEY_HASH = Blake2b.hash224(VKEY);

  /** A key-locked output present in the settled base, i.e. at every ancestor up to our forge. */
  private static final byte[] SETTLED_ID = SyntheticConwayChain.filled(32, 0x6A);

  /** A second settled output, spent by the window block b3 (H1: the window carries state). */
  private static final byte[] SETTLED2_ID = SyntheticConwayChain.filled(32, 0x6B);

  // ── Fixture: b0..b4 settled; checkpoint at b2; our forge b5 folded before the replay ─────────

  private final MemorySettled settled = new MemorySettled();

  private final BuiltBlock b0 = emptyBlock(0, 100, new byte[0], 1);
  private final BuiltBlock b1 = emptyBlock(1, 200, b0.hash(), 2);
  private final BuiltBlock b2 = emptyBlock(2, 300, b1.hash(), 3);

  /** The window block b3 spends a settled output (H1: skipping it must be observable). */
  private final byte[] b3Tx = spendTx(SETTLED2_ID, 0, keyTxOut(2_000));

  private final BuiltBlock b3 = signedBlock(3, 400, b2.hash(), 4, b3Tx);
  private final BuiltBlock b4 = emptyBlock(4, 500, b3.hash(), 5);

  /** The id of b3's transaction: the output the replay must restore. */
  private final byte[] b3TxId = ConwayTx.txId(b3Tx);

  /**
   * Our own forge on the settled tip, spending the settled output. Folded into the live sink
   * <em>before</em> the boot replay runs — the race this test pins.
   */
  private final BuiltBlock own5 =
      signedBlock(5, 600, b4.hash(), 6, spendTx(SETTLED_ID, 0, keyTxOut(1_000)));

  private BlockValidator validator() {
    BlockValidator v = new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), 0);
    v.setEpochOfSlot(EpochSchedule.forNetwork("preview")::epochOf);
    return v;
  }

  private MultiPeerBranchLedgerGate gate(MultiForkUtxoSink sink) {
    BlockValidator v = validator();
    return MultiPeerBranchLedgerGate.configure(
        v,
        MultiPeerBranchLedgerGate.Mode.ENFORCE,
        false,
        new AnchoredBranchLedger(sink, v, null, null));
  }

  /**
   * The restart shape: a fresh sink rooted at the overlay checkpoint, the forge folded first, then
   * the production boot replay over the window. Returns the sink the gate reads.
   */
  private MultiForkUtxoSink restartedSink(ChainDb chainDb) {
    return restartedSink(chainDb, own5);
  }

  private MultiForkUtxoSink restartedSink(ChainDb chainDb, BuiltBlock forge) {
    for (BuiltBlock b : List.of(b0, b1, b2, b3, b4, forge)) {
      chainDb.addBlock(b.stored());
    }
    settled.put(SETTLED_ID, 0, keyTxOut(1_000), 0);
    settled.put(SETTLED2_ID, 0, keyTxOut(2_000), 0);
    MultiForkUtxoSink sink =
        new MultiForkUtxoSink(
            new MultiForkUtxo(settled, "main"), "main", null, b2.point(), () -> Long.MIN_VALUE);
    // The pre-replay forge: folds our tip first, jumping the sink ahead of the replay window.
    sink.applyBlock(forge.point(), forge.raw());
    // The fast-restart replay over (checkpoint, tip]: the repair rolls the jumped sink back and
    // re-folds the window with its diffs (b3's spend) and checkpoints, instead of skipping it.
    long folded = SettledSinkReplay.rebuild(chainDb, sink, b2.point());
    assertEquals(3L, folded, "the replay walks the three window blocks above the checkpoint");
    assertEquals(
        Optional.of(forge.point()),
        sink.appliedPoint(),
        "the sink is at our forged tip either way");
    return sink;
  }

  // ── (+) a ≤k fork at/after the settled checkpoint is judged, not held ────────────────────────

  @Test
  void aForkAtTheSettledTipIsValidAfterAFastRestartWithAPriorForge(@TempDir Path dir) {
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      MultiForkUtxoSink sink = restartedSink(chainDb);
      // The fork spends b3's output: VALID only if the replay re-folded the window's diffs
      // (H1 — the skip path serves a UTxO without it and must fail this test).
      BuiltBlock c5 = signedBlock(5, 601, b4.hash(), 9, spendTx(b3TxId, 0, keyTxOut(2_000)));
      BuiltBlock c6 = emptyBlock(6, 602, c5.hash(), 11);

      var verdict = gate(sink).validate(b4.point(), false, List.of(c5.forkBlock(), c6.forkBlock()));

      assertEquals(
          ChainDbReorgExecutor.BranchLedgerValidator.Decision.VALID,
          verdict.decision(),
          "a valid fork at the settled tip must be judged against it, not held: " + verdict);
      assertFalse(verdict.refuse(), "an enforcing node can adopt the peers' fork and unwedge");
    }
  }

  // ── (+) a same-slot sibling forge still repairs: slot-only is not enough ───────────────────

  @Test
  void aSameSlotSiblingForgeStillRepairsAndJudgesTheTipFork(@TempDir Path dir) {
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      // Same slot as our forge but a different block: the repair must fire on the hash mismatch,
      // not just on a higher slot.
      BuiltBlock sibling5 =
          signedBlock(5, 600, b4.hash(), 9, spendTx(SETTLED_ID, 0, keyTxOut(1_000)));
      MultiForkUtxoSink sink = restartedSink(chainDb, sibling5);
      BuiltBlock c5 = signedBlock(5, 601, b4.hash(), 9, spendTx(b3TxId, 0, keyTxOut(2_000)));
      BuiltBlock c6 = emptyBlock(6, 602, c5.hash(), 11);

      var verdict = gate(sink).validate(b4.point(), false, List.of(c5.forkBlock(), c6.forkBlock()));

      assertEquals(
          ChainDbReorgExecutor.BranchLedgerValidator.Decision.VALID,
          verdict.decision(),
          "a same-slot sibling must still repair and judge the tip fork: " + verdict);
      assertFalse(verdict.refuse(), "an enforcing node can adopt the peers' fork and unwedge");
    }
  }

  // ── (−) below the settled checkpoint stays held: fail-closed is preserved ─────────────────────

  @Test
  void aForkBelowTheCheckpointStaysUnavailableAndRefused(@TempDir Path dir) {
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      MultiForkUtxoSink sink = restartedSink(chainDb);
      // A fork at b1: below the overlay checkpoint, its state was never re-materialized.
      BuiltBlock c2 = signedBlock(2, 201, b1.hash(), 9, spendTx(SETTLED_ID, 0, keyTxOut(1_000)));

      var verdict = gate(sink).validate(b1.point(), false, List.of(c2.forkBlock()));

      assertEquals(
          ChainDbReorgExecutor.BranchLedgerValidator.Decision.STATE_UNAVAILABLE,
          verdict.decision(),
          "below-checkpoint history is genuinely unrestorable and must stay held: " + verdict);
      assertTrue(verdict.refuse(), "never adopt what cannot be checked");
    }
  }

  // ── (regression) the forward path is untouched ───────────────────────────────────────────────

  @Test
  void aForwardExtensionFromOurTipStaysValid(@TempDir Path dir) {
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      MultiForkUtxoSink sink = restartedSink(chainDb);
      BuiltBlock b6 = emptyBlock(6, 700, own5.hash(), 7);

      var verdict = gate(sink).validate(own5.point(), true, List.of(b6.forkBlock()));

      assertEquals(
          ChainDbReorgExecutor.BranchLedgerValidator.Decision.VALID,
          verdict.decision(),
          "forward extensions judge against the live tip: " + verdict);
      assertFalse(verdict.refuse());
    }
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
