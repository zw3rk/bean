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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.node.GenesisOverlayResume;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression — a <b>snapshot-less / from-genesis</b> node (e.g. the magic-164 Leios testnet) reset
 * its durable UTxO overlay to genesis on EVERY restart, perpetually re-following from slot 0 and
 * serving almost nothing.
 *
 * <p><b>The bug (live on magic-164, 2026-06-26).</b> After #79 landed, {@link GenesisOverlayResume}
 * treated a <i>benign checkpoint-lag</i> — the overlay checkpoint trailing the chain-store tip
 * (NORMAL after any non-clean shutdown; live: checkpoint slot 2330685 vs chain-store tip 2331687) —
 * as "inconsistent" and reset the overlay to genesis. That triggered a full from-genesis re-follow
 * on every restart (BlockFetching the whole chain, ~hours), which never completed before the
 * bootstrap relay's next reconnect/restart, so the overlay was always incomplete and {@code query
 * utxo} served a tiny fraction of the chain's UTxOs (while bean's own durable runs were correct —
 * the fault was purely the resume/reset decision). The reset was meant to guard a genuinely
 * stale/diverged overlay, but #74's realign already reconciles the overlay-ahead case, so the reset
 * should be the rare genuine-divergence path only.
 *
 * <p><b>The fix.</b> {@link GenesisOverlayResume#mustResetToGenesis(Optional, Optional, Predicate)}
 * resets ONLY when the checkpoint is NOT on the chain the local store holds (no block at the
 * checkpoint's (slot, hash) — an abandoned fork / wiped store). When the checkpoint merely LAGS the
 * chain-store tip but IS on-chain, it does NOT reset: the follow resumes at the checkpoint over the
 * existing runs and re-applies the small lag-gap forward from the local chain store (a fast
 * catch-up, not a from-genesis rebuild). This is the overlay-BEHIND case, coherent with #74
 * (overlay-AHEAD realign) and #80 (in-process reconnect no-rewind).
 */
final class Regression_genesis_resume_benign_lag_resumes {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  /** The origin point of a snapshot-less (from-genesis) net — slot 0, zero hash. */
  private static final LedgerPoint GENESIS = new LedgerPoint(0, new byte[32]);

  private static byte[] txId(int seed) {
    byte[] id = new byte[32];
    id[0] = (byte) (seed >>> 8);
    id[31] = (byte) seed;
    return id;
  }

  /** A Conway ada-only TxOut {@code {0: address, 1: coin}}. */
  private static byte[] conwayTxOut(byte[] addr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] enterpriseAddr(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60; // enterprise, testnet
    java.util.Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static byte[] txInQuery(byte[] txid, long ix) {
    return new CborWriter()
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(txid)
        .writeUInt(ix)
        .toByteArray();
  }

  private static int mapSize(byte[] utxoMapCbor) {
    return (int) new CborReader(MemorySegment.ofArray(utxoMapCbor)).readMapHeader();
  }

  /** A block: one tx spending {@code (spendTxid, 0)} and creating {@code newTxOut}. */
  private static ConwayBlockBody spendAndCreate(byte[] spendTxid, byte[] newTxOut) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(spendTxid)
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeEncoded(newTxOut)
            .toByteArray();
    Transaction tx =
        new Transaction(new byte[0], List.of(new Transaction.Input(spendTxid, 0)), List.of(), 0);
    return new ConwayBlockBody(
        List.of(new ConwayBlockBody.BlockTransaction(tx, body, null, null, null, true)));
  }

  private static byte[] bodyTxId(ConwayBlockBody block) {
    return ConwayTx.txId(block.transactions().get(0).bodyBytes());
  }

  /**
   * A point whose hash is a deterministic function of its slot (so on-chain membership is exact).
   */
  private static LedgerPoint at(long slot) {
    return new LedgerPoint(
        slot, new byte[] {(byte) slot, (byte) (slot >>> 8), (byte) (slot >>> 16)});
  }

  /**
   * The field scenario, minimised: a from-genesis overlay flushes a real, on-chain output into its
   * durable runs and checkpoints at slot X, then the node restarts. The chain store's durable tip
   * is AHEAD at slot Y (the volatile blocks above X were re-fetched) but the chain store DOES hold
   * the checkpoint's block at X — a benign lag, not a divergence. The fix must NOT reset to
   * genesis: the overlay's existing runs are preserved, its current point stays at X, and the small
   * (X, Y] gap is re-applied forward — a fast catch-up. On {@code leios-m8} HEAD the two-point
   * decision treated the lag as inconsistent and reset, wiping the runs and forcing a from-genesis
   * rebuild on every restart.
   */
  @Test
  void benignLagResumesOverTheRunsAndDoesNotResetToGenesis(@TempDir Path dir) throws Exception {
    byte[] addrReal = enterpriseAddr(0x11); // an output the chain genuinely created, in the runs
    Path overlayDir = dir.resolve("overlay");
    Path pointFile = dir.resolve("overlay-point");

    try (RawUtxoStore base =
        RawUtxoStore.build(
            dir.resolve("base"),
            List.of(new RawUtxoStore.Entry(txId(0x01), 0, conwayTxOut(enterpriseAddr(0x01), 100)))
                .iterator())) {

      // --- Earlier run: flush a genuine, on-chain output into the durable runs + checkpoint @X.
      // ---
      byte[] realTxId;
      LedgerPoint checkpointX = at(2_330_685L); // the live magic-164 checkpoint slot
      try (LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK)) {
        SnapshotUtxoLsm utxo =
            new SnapshotUtxoLsm(null, 0, base, overlay, GENESIS, 2160, 500, pointFile);
        ConwayBlockBody realBlock = spendAndCreate(txId(0x01), conwayTxOut(addrReal, 200));
        realTxId = bodyTxId(realBlock);
        utxo.apply(checkpointX, realBlock);
        utxo.persist(); // flush the real create into the durable runs + checkpoint @X
        assertEquals(
            1, mapSize(utxo.byTxIn(txInQuery(realTxId, 0))), "real output live before restart");
      }

      // --- Restart: re-open the durable runs. They resume at the checkpoint X. ---
      try (LsmUtxoStore reopened = LsmUtxoStore.open(overlayDir, BPK)) {
        SnapshotUtxoLsm resumed =
            new SnapshotUtxoLsm(null, 0, base, reopened, GENESIS, 2160, 500, pointFile);
        assertEquals(
            checkpointX.slot(),
            resumed.currentPoint().slot(),
            "overlay resumes at the checkpoint X");
        assertEquals(
            1,
            mapSize(resumed.byTxIn(txInQuery(realTxId, 0))),
            "the reopened durable runs still hold the genuine, on-chain output");

        // The chain store's durable tip is AHEAD at Y; but the store DOES hold a block at the
        // checkpoint's (slot, hash) — a benign lag (the normal non-clean-shutdown case). The
        // onChain membership oracle FullNodeMain wires to chainDb.get: the checkpoint is on-chain.
        LedgerPoint chainStoreTipY = at(2_331_687L); // the live magic-164 chain-store tip
        Predicate<LedgerPoint> onChain =
            p -> p.equals(checkpointX) || p.equals(chainStoreTipY); // the chain store holds both

        // *** The decision. *** A benign lag (checkpoint below the tip, but on-chain) must NOT
        // reset.
        // On leios-m8 HEAD this returned true (treated the lag as inconsistent) — the bug.
        assertFalse(
            GenesisOverlayResume.mustResetToGenesis(
                Optional.of(resumed.currentPoint()), Optional.of(chainStoreTipY), onChain),
            "a benign checkpoint-lag that is on-chain must resume over the runs, NOT reset to"
                + " genesis (magic-164, 2026-06-26)");

        // Since we do NOT reset, the runs are preserved and the current point stays at X — the
        // follow resumes here and re-applies the small (X, Y] lag-gap forward. (No reset call.)
        assertEquals(
            1,
            mapSize(resumed.byTxIn(txInQuery(realTxId, 0))),
            "the runs are preserved — the genuine output is still served (no from-genesis"
                + " rebuild)");
        assertEquals(
            checkpointX.slot(),
            resumed.currentPoint().slot(),
            "currentPoint stays at the checkpoint — a fast catch-up resume, not slot 0");
      }
    }
  }

  /**
   * The other polarity: a genuine divergence — the checkpoint's slot matches the chain-store tip's
   * slot but the hash differs (an abandoned fork the local store does not hold at that point) —
   * must STILL reset to genesis. The fix narrows the reset to genuine divergence; it must not stop
   * resetting a checkpoint that is truly off-chain.
   */
  @Test
  void genuineHashDivergenceStillResetsToGenesis() {
    LedgerPoint overlayOnAbandonedFork = new LedgerPoint(2_331_687L, new byte[] {(byte) 0xAA});
    LedgerPoint chainStoreTip = new LedgerPoint(2_331_687L, new byte[] {(byte) 0xBB});
    // The chain store holds the tip (hash BB) but NOT the overlay's fork point (hash AA) —
    // off-chain.
    Predicate<LedgerPoint> onChain = p -> p.equals(chainStoreTip);
    assertTrue(
        GenesisOverlayResume.mustResetToGenesis(
            Optional.of(overlayOnAbandonedFork), Optional.of(chainStoreTip), onChain),
        "same slot, different hash, not on-chain → a genuine divergence → reset to genesis");
  }

  /**
   * A checkpoint AHEAD of a NON-EMPTY chain-store tip on the same chain (#84): the benign
   * volatile-lost restart — #83's periodic persist checkpointed the overlay at its live tip, then a
   * non-clean restart dropped the chain store's &lt;k blocks so its durable tip now lags the
   * checkpoint. This must REALIGN the overlay down to the tip and re-follow the gap forward, NOT
   * reset to genesis (which on {@code leios-m8} HEAD forced a full from-genesis rebuild on every
   * restart). The residual ahead-over-an-EMPTY-store case still resets (see {@link
   * Regression_genesis_resume_ahead_realigns#aheadCheckpointOverEmptyStoreStillResets}).
   */
  @Test
  void aheadCheckpointOnTheSameChainRealignsToTip() {
    LedgerPoint overlayAhead = new LedgerPoint(5_000L, new byte[] {0x13, (byte) 0x88});
    LedgerPoint chainStoreTip = new LedgerPoint(1_000L, new byte[] {0x03, (byte) 0xE8});
    Predicate<LedgerPoint> onChain = p -> p.equals(chainStoreTip); // store holds the tip, not ahead
    assertEquals(
        GenesisOverlayResume.Action.REALIGN_TO_TIP,
        GenesisOverlayResume.decide(Optional.of(overlayAhead), Optional.of(chainStoreTip), onChain),
        "a checkpoint ahead of a non-empty tip on the same chain → realign to the tip, not reset");
    assertFalse(
        GenesisOverlayResume.mustResetToGenesis(
            Optional.of(overlayAhead), Optional.of(chainStoreTip), onChain),
        "an ahead-on-the-same-chain checkpoint realigns, so it does not reset to genesis");
  }
}
