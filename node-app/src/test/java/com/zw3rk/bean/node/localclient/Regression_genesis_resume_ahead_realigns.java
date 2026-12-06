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
 * Regression (#84) — a <b>snapshot-less / from-genesis</b> node (e.g. the magic-164 Leios testnet)
 * reset its durable UTxO overlay to genesis on every NON-CLEAN restart and did a full ~17-minute
 * from-genesis rebuild, because the overlay checkpoint was AHEAD of the chain store's durable tip.
 *
 * <p><b>The bug (live on magic-164, 2026-06-26).</b> #83 added a 60s periodic {@code
 * snapshotUtxo.persist()} that checkpoints the overlay at its LIVE tip. On a non-clean restart
 * (kill/crash) the chain store loses its volatile (&lt;k) blocks, so its durable tip lags the
 * persisted checkpoint — yet both sit on the SAME chain. The startup reconciliation treated
 * "checkpoint ahead of / not-found-in the chain store" as a genuine divergence and reset the
 * overlay to genesis: {@code ↻ from-genesis: reopened durable UTxO overlay (checkpoint slot
 * 2391390) diverges from the chain store (tip slot 2343292) … resetting the overlay to genesis}.
 * The full rebuild never completed before the bootstrap relay's next drop, so {@code query utxo}
 * served almost nothing.
 *
 * <p><b>The fix.</b> When the checkpoint is AHEAD of a non-empty chain-store tip on the same chain,
 * {@link GenesisOverlayResume#decide} returns {@link GenesisOverlayResume.Action#REALIGN_TO_TIP}:
 * {@code FullNodeMain} calls {@code snapshotUtxo.realignTo(chainStoreTip)} (the #74 rewind
 * primitive) — discarding only the ahead part {@code (tip, checkpoint]} (re-fetched forward) and
 * PRESERVING the runs {@code ≤ tip} — instead of {@code reset(GENESIS)}. A genuine fork (a
 * conflicting block at a common slot) STILL resets.
 */
final class Regression_genesis_resume_ahead_realigns {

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
    return new LedgerPoint(slot, java.nio.ByteBuffer.allocate(32).putLong(24, slot).array());
  }

  /**
   * The field scenario, minimised: a from-genesis overlay flushes a real, on-chain output into its
   * durable runs and checkpoints at the LIVE tip X (#83's periodic persist), then the node is
   * killed. On restart the chain store's durable tip is BEHIND at Y &lt; X (its volatile blocks
   * above Y were lost) but both sit on the SAME chain. The reconciliation must {@code
   * REALIGN_TO_TIP} — preserve the runs {@code ≤ Y}, rewind the overlay's current point down to Y,
   * and re-follow the {@code (Y, X]} window forward — NOT reset to genesis (which on {@code
   * leios-m8} HEAD wiped the runs and forced a ~17-minute from-genesis rebuild on every restart).
   */
  @Test
  void aheadCheckpointOnTheSameChainRealignsToTipNotGenesis(@TempDir Path dir) throws Exception {
    byte[] addrReal = enterpriseAddr(0x11); // an output the chain genuinely created, in the runs
    Path overlayDir = dir.resolve("overlay");
    Path pointFile = dir.resolve("overlay-point");

    // The live magic-164 evidence: overlay checkpoint slot 2391390 vs chain-store tip slot 2343292.
    LedgerPoint checkpointX = at(2_391_390L); // the overlay's persisted LIVE tip (ahead)
    LedgerPoint chainStoreTipY =
        at(2_343_292L); // the durable chain-store tip after a kill (behind)

    try (RawUtxoStore base =
        RawUtxoStore.build(
            dir.resolve("base"),
            List.of(new RawUtxoStore.Entry(txId(0x01), 0, conwayTxOut(enterpriseAddr(0x01), 100)))
                .iterator())) {

      // --- Earlier run: flush a genuine, on-chain output ≤ Y into the durable runs, then the
      // #83 periodic persist checkpoints at the LIVE tip X (ahead of what the store durably keeps).
      byte[] realTxId;
      try (LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK)) {
        SnapshotUtxoLsm utxo =
            new SnapshotUtxoLsm(null, 0, base, overlay, GENESIS, 2160, 500, pointFile);
        ConwayBlockBody realBlock = spendAndCreate(txId(0x01), conwayTxOut(addrReal, 200));
        realTxId = bodyTxId(realBlock);
        utxo.apply(checkpointX, realBlock);
        utxo.persist(); // flush + checkpoint at the live tip X
        assertEquals(
            1, mapSize(utxo.byTxIn(txInQuery(realTxId, 0))), "real output live before restart");
      }

      // --- Non-clean restart: re-open the durable runs. They resume at the checkpoint X (ahead).
      try (LsmUtxoStore reopened = LsmUtxoStore.open(overlayDir, BPK)) {
        SnapshotUtxoLsm resumed =
            new SnapshotUtxoLsm(null, 0, base, reopened, GENESIS, 2160, 500, pointFile);
        assertEquals(
            checkpointX.slot(),
            resumed.currentPoint().slot(),
            "the reopened overlay checkpoint is AHEAD of the chain-store tip");
        assertEquals(
            1,
            mapSize(resumed.byTxIn(txInQuery(realTxId, 0))),
            "the reopened durable runs hold the genuine, on-chain output");

        // The chain store's durable tip Y is BEHIND the checkpoint X but on the SAME chain — the
        // store holds Y; it simply does not have the <k blocks above Y yet. onChain(X) is false
        // (the store does not hold a block that far ahead), onChain(Y) is true.
        Predicate<LedgerPoint> onChain = p -> p.equals(chainStoreTipY);

        // *** The decision. *** An ahead checkpoint over a non-empty store on the same chain must
        // REALIGN_TO_TIP, NOT reset. On leios-m8 HEAD decide() did not exist and the
        // mustResetToGenesis boolean returned true → reset → from-genesis rebuild on every restart.
        assertEquals(
            GenesisOverlayResume.Action.REALIGN_TO_TIP,
            // AD15: the realign needs PROOF of descent from the tip (here: the test built it).
            GenesisOverlayResume.decide(
                Optional.of(resumed.currentPoint()), Optional.of(chainStoreTipY), onChain, false, true),
            "an ahead checkpoint on the same chain realigns to the tip (magic-164, 2026-06-26)");

        // The fix: realign DOWN to the chain-store tip (NOT reset to genesis). The runs ≤ Y are
        // preserved and currentPoint moves to Y; the (Y, X] window is re-followed forward.
        assertTrue(
            resumed.realignTo(chainStoreTipY),
            "the ahead overlay reports it had to rewind to the tip");
        assertEquals(
            chainStoreTipY.slot(),
            resumed.currentPoint().slot(),
            "after realign the overlay's current point is the chain-store tip — a fast catch-up"
                + " resume, NOT a from-genesis rebuild");
        assertEquals(
            1,
            mapSize(resumed.byTxIn(txInQuery(realTxId, 0))),
            "the runs are PRESERVED — the genuine output ≤ tip is still served (overlay NOT"
                + " emptied to genesis)");
      }
    }
  }

  /**
   * The other polarity: a genuine fork — a block at a common slot {@code ≤ min(checkpoint, tip)}
   * has a CONFLICTING hash (same slot, different hash) — the runs are on a chain the local store
   * does not hold. This STILL resets to genesis; the realign fix must not stop resetting a truly
   * off-chain (forked) overlay.
   */
  @Test
  void genuineForkStillResetsToGenesis() {
    LedgerPoint overlayOnFork = new LedgerPoint(2_343_292L, new byte[] {(byte) 0xAA});
    LedgerPoint chainStoreTip = new LedgerPoint(2_343_292L, new byte[] {(byte) 0xBB});
    // Same slot, conflicting hash: the store holds a DIFFERENT block there — not "ahead", a fork.
    Predicate<LedgerPoint> onChain = p -> p.equals(chainStoreTip);
    assertEquals(
        GenesisOverlayResume.Action.RESET_TO_GENESIS,
        GenesisOverlayResume.decide(
            Optional.of(overlayOnFork), Optional.of(chainStoreTip), onChain),
        "a conflicting hash at a common slot → a genuine fork → reset to genesis");
    assertTrue(
        GenesisOverlayResume.mustResetToGenesis(
            Optional.of(overlayOnFork), Optional.of(chainStoreTip), onChain),
        "and the boolean projection agrees a fork resets");
  }

  /**
   * An ahead checkpoint over an EMPTY/wiped chain store has no tip to realign onto — it is the
   * residual genuine-divergence case (the store was wiped while the overlay raced ahead) and STILL
   * resets to genesis.
   */
  @Test
  void aheadCheckpointOverEmptyStoreStillResets() {
    assertEquals(
        GenesisOverlayResume.Action.RESET_TO_GENESIS,
        GenesisOverlayResume.decide(Optional.of(at(2_391_390L)), Optional.empty(), p -> false),
        "a non-genesis checkpoint over an empty chain store → reset (no tip to realign onto)");
  }
}
