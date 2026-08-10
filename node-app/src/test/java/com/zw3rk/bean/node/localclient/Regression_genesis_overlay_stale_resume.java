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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression: a <b>snapshot-less / from-genesis</b> node (e.g. the magic-164 Leios testnet) restart
 * re-opened its durable LSM UTxO-overlay runs and re-followed the chain <i>on top of them</i>,
 * serving a stale UTxO set the chain never created.
 *
 * <p>Root-caused on a live magic-164 node (2026-06-25): bean's {@code query utxo} overlapped only
 * 3,176 of a stock oracle's 55,218 current UTxOs. The decode/diff/apply/query path is all correct —
 * a real on-chain block runs cleanly through {@code BlockView.decode → ConwayBlockBody.decode →
 * UtxoBlockDiff.of} and its creates are served. The fault was purely in the <b>resume
 * reconciliation</b>: the snapshot-only reset branch in {@code FullNodeMain} was guarded on {@code
 * basePoint != null}, so the from-genesis case ({@code basePoint == null}, {@code tablesFile ==
 * null}) NEVER reset a stale overlay. On a {@code ▶ follow: resuming from slot 0 (overlay live@0,
 * chain store slot N)} restart the node re-followed from genesis over durable runs frozen at their
 * highest-flushed slot, holding ~1.96M {@code Present} entries the re-followed chain never
 * recreated (the #74 realign rewinds only the in-memory {@code currentPoint}; the flushed runs stay
 * ahead).
 *
 * <p>The fix makes the snapshot-less resume reset the overlay to genesis whenever the reopened
 * durable runs cannot be reconciled with the chain store, so the overlay rebuilds cleanly from slot
 * 0 instead of serving stale, off-chain data. A defensive {@code loadCheckpoint} guard additionally
 * refuses to resume from a checkpoint whose slot disagrees with the runs' {@code
 * highestFlushedSlot}, so a future inconsistency self-heals.
 */
final class Regression_genesis_overlay_stale_resume {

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

  private static LedgerPoint at(long slot) {
    return new LedgerPoint(slot, java.nio.ByteBuffer.allocate(32).putLong(24, slot).array());
  }

  /**
   * The field scenario, minimised: a from-genesis overlay flushes a "stale" output into its durable
   * runs and checkpoints, then a restart re-opens those runs. The reopened overlay serves the stale
   * output (the bug). The fix's reset-to-genesis (what {@code FullNodeMain} now does when the
   * reopened runs cannot be reconciled with the chain store) must DISCARD the stale runs so the
   * overlay rebuilds cleanly from slot 0 — after the reset the stale output is gone, and a
   * genuinely-current output re-applied by the re-follow IS served.
   */
  @Test
  void fromGenesisResetDiscardsStaleDurableRunsThenServesTheRealChain(@TempDir Path dir)
      throws Exception {
    byte[] addrStale = enterpriseAddr(0xDE); // an output the durable runs hold but the chain lacks
    byte[] addrReal = enterpriseAddr(0x11); // an output the re-followed chain genuinely creates
    Path overlayDir = dir.resolve("overlay");
    Path pointFile = dir.resolve("overlay-point");

    try (RawUtxoStore base =
        RawUtxoStore.build(
            dir.resolve("base"),
            // genesis funds: the input the stale block spends + the input the real block spends
            List.of(
                    new RawUtxoStore.Entry(txId(0x01), 0, conwayTxOut(enterpriseAddr(0x01), 100)),
                    new RawUtxoStore.Entry(txId(0x02), 0, conwayTxOut(enterpriseAddr(0x02), 200)))
                .iterator())) {

      // --- Earlier run: flush a STALE output into the durable runs, then checkpoint + close. ---
      byte[] staleTxId;
      try (LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK)) {
        SnapshotUtxoLsm utxo =
            new SnapshotUtxoLsm(null, 0, base, overlay, GENESIS, 2160, 500, pointFile);
        ConwayBlockBody staleBlock = spendAndCreate(txId(0x01), conwayTxOut(addrStale, 999));
        staleTxId = bodyTxId(staleBlock);
        utxo.apply(at(5_000L), staleBlock);
        utxo.persist(); // flush the stale create into the durable runs + checkpoint @5000
        assertEquals(
            1, mapSize(utxo.byTxIn(txInQuery(staleTxId, 0))), "stale output live before restart");
      }

      // --- Restart: re-open the durable runs. They still hold the stale output (the seed). ---
      try (LsmUtxoStore reopened = LsmUtxoStore.open(overlayDir, BPK)) {
        SnapshotUtxoLsm resumed =
            new SnapshotUtxoLsm(null, 0, base, reopened, GENESIS, 2160, 500, pointFile);
        // The reopened overlay STILL serves the stale output — re-following from genesis on top of
        // these runs (the old behaviour) would serve a UTxO the chain never created. THIS is the
        // bug; the checkpoint @5000 matches highestFlushedSlot here, so the consistency guard alone
        // does not catch it — FullNodeMain's reconciliation must reset when it cannot align the
        // reopened runs to the chain store.
        assertEquals(
            1,
            mapSize(resumed.byTxIn(txInQuery(staleTxId, 0))),
            "seed: the reopened durable runs still serve the stale output");

        // The decision the fix runs on the snapshot-less path: the reopened overlay (@5000) is not
        // reconcilable with the chain store (here empty — the from-genesis "resume @0" case), so it
        // MUST reset to genesis. On leios-m8 HEAD this branch did not exist and the node
        // re-followed
        // on top of the stale runs.
        assertTrue(
            GenesisOverlayResume.mustResetToGenesis(
                Optional.of(resumed.currentPoint()), Optional.empty()),
            "the reopened durable runs are not reconcilable with the chain store → must reset");

        // The fix: reset the overlay to genesis, then re-follow the real chain.
        resumed.reset(GENESIS);
        assertEquals(
            0,
            mapSize(resumed.byTxIn(txInQuery(staleTxId, 0))),
            "after reset-to-genesis the stale output is GONE — the overlay rebuilds from slot 0");
        assertEquals(0L, resumed.currentPoint().slot(), "overlay reset back to genesis slot 0");

        // Re-follow the REAL chain (which never creates the stale output): a current output
        // appears.
        ConwayBlockBody realBlock = spendAndCreate(txId(0x02), conwayTxOut(addrReal, 200));
        byte[] realTxId = bodyTxId(realBlock);
        resumed.apply(at(10L), realBlock);
        assertEquals(
            1,
            mapSize(resumed.byTxIn(txInQuery(realTxId, 0))),
            "the genuinely-current output the re-followed chain creates IS served");
        assertEquals(
            0,
            mapSize(resumed.byTxIn(txInQuery(staleTxId, 0))),
            "and the stale output stays absent — query utxo now matches the real chain");
      }
    }
  }

  /**
   * The defensive {@code loadCheckpoint} consistency guard, exercised directly through the real LSM
   * store. The live magic-164 condition: the durable runs were left ahead of the checkpoint by an
   * earlier realign-churned follow, so the checkpoint slot disagrees with the runs' {@code
   * highestFlushedSlot}. Resuming from such a checkpoint would serve stale data; instead the guard
   * ignores it and seeds the live point from the base (genesis), so the inconsistency self-heals.
   */
  @Test
  void inconsistentCheckpointIsRejectedInFavourOfTheBase(@TempDir Path dir) throws Exception {
    Path overlayDir = dir.resolve("overlay");
    Path pointFile = dir.resolve("overlay-point");
    byte[] addrStale = enterpriseAddr(0xAB);

    try (RawUtxoStore base =
        RawUtxoStore.build(
            dir.resolve("base"),
            List.of(new RawUtxoStore.Entry(txId(0x01), 0, conwayTxOut(enterpriseAddr(0x01), 100)))
                .iterator())) {

      // Flush a stale create at slot 5000 (durable runs → highestFlushedSlot = 5000) and
      // checkpoint.
      byte[] staleTxId;
      try (LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK)) {
        SnapshotUtxoLsm utxo =
            new SnapshotUtxoLsm(null, 0, base, overlay, GENESIS, 2160, 500, pointFile);
        ConwayBlockBody staleBlock = spendAndCreate(txId(0x01), conwayTxOut(addrStale, 999));
        staleTxId = bodyTxId(staleBlock);
        utxo.apply(at(5_000L), staleBlock);
        utxo.persist();
      }

      // Forge an invalid checkpoint that also claims a DIFFERENT slot than the runs hold
      // (highestFlushedSlot = 5000 but the checkpoint now claims slot 9999). Keep the deliberately
      // short hash: this pins malformed checkpoint recovery, while the valid-checkpoint positive
      // above pins the accepted identity path.
      byte[] forged =
          new CborWriter()
              .writeArrayHeader(2)
              .writeUInt(1) // [version, point]
              .writeArrayHeader(2)
              .writeUInt(9_999L)
              .writeBytes(new byte[] {0x39, 0x05})
              .toByteArray();
      java.nio.file.Files.write(pointFile, forged);

      try (LsmUtxoStore reopened = LsmUtxoStore.open(overlayDir, BPK)) {
        assertEquals(5_000L, reopened.highestFlushedSlot(), "runs are flushed to 5000, not 9999");
        SnapshotUtxoLsm resumed =
            new SnapshotUtxoLsm(null, 0, base, reopened, GENESIS, 2160, 500, pointFile);
        // The guard rejected the inconsistent checkpoint: the live point stays at the base
        // (genesis)
        // rather than the forged slot 9999.
        assertEquals(
            0L,
            resumed.currentPoint().slot(),
            "an inconsistent checkpoint is rejected — the live point falls back to the base");
        assertTrue(resumed.currentPoint().slot() < 9_999L, "did not resume from the forged slot");
        assertFalse(
            resumed.appliedPoint().isPresent() && resumed.appliedPoint().get().slot() == 9_999L,
            "the applied point is not the forged checkpoint");
        assertEquals(
            -1L,
            reopened.highestFlushedSlot(),
            "invalid checkpoint recovery truncates all suspect durable runs");
        assertEquals(
            0,
            mapSize(resumed.byTxIn(txInQuery(staleTxId, 0))),
            "fallback to the base must not keep serving stale values from rejected runs");
        assertFalse(
            java.nio.file.Files.exists(pointFile),
            "the rejected checkpoint is removed so the next boot does not report a resumed"
                + " overlay");
      }
    }
  }
}
