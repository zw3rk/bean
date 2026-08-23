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
package com.zw3rk.bean.consensus.utxo;

import static org.junit.jupiter.api.Assertions.*;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The engine-backed live UTxO ({@link SnapshotUtxoLsm}) preserves the same observable apply / spend
 * / create / rollback / idempotence contract as the proven heap overlay, while keeping the
 * overlay's heap bounded by flushing to the LSM (ADR-0022 Stage 4). The base is an off-heap {@link
 * RawUtxoStore}; post-snapshot activity lives in an {@link LsmUtxoStore} overlay.
 */
class SnapshotUtxoLsmTest {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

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

  private static byte[] addrQuery(byte[] addr) {
    return new CborWriter().writeTag(258).writeArrayHeader(1).writeBytes(addr).toByteArray();
  }

  /**
   * The number of entries in a served UTxO map — counted, not read off the header, because the
   * served form is definite only up to 23 entries and indefinite above it (the stock node's switch,
   * {@link SnapshotUtxoLsm}'s {@code encodeUtxoMap}); the header alone reads {@code -1} for the
   * indefinite form.
   */
  private static int mapSize(byte[] utxoMapCbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(utxoMapCbor));
    long n = r.readMapHeader();
    if (n >= 0) {
      return (int) n;
    }
    int entries = 0;
    while (!r.tryReadBreak()) {
      r.skipValue(); // the TxIn key
      r.skipValue(); // the TxOut value
      entries++;
    }
    return entries;
  }

  /** A block: one valid tx spending {@code (spendTxid, 0)} and creating {@code newTxOut}. */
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

  @Test
  void appliesADijkstraRankingBlockRatherThanSkippingIt(@TempDir Path dir) throws Exception {
    // Regression (leios-m8→master rebase port): applyBlock was Conway-only — `if
    // (!block.isConway())
    // return` — so on a Dijkstra net (e.g. magic-164) the LSM overlay never advanced and `query
    // utxo` served nothing. A Dijkstra arm-8 ranking block must be applied: its first four
    // segregated-witness segments are the Conway-shaped body. Even an empty-body RB must advance
    // the
    // applied point (proving it was recognised, not skipped).
    byte[] rb;
    try (java.io.InputStream in =
        SnapshotUtxoLsmTest.class.getResourceAsStream("/leios/rb-81117-dijkstra.cbor")) {
      rb = in.readAllBytes();
    }
    LedgerPoint basePoint = new LedgerPoint(0, new byte[32]);
    try (RawUtxoStore base =
            RawUtxoStore.build(dir.resolve("base"), java.util.Collections.emptyIterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo = new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 2160, null);
      assertEquals(0, utxo.currentPoint().slot(), "starts at the genesis base point");

      utxo.applyBlock(new LedgerPoint(1_689_116, new byte[32]), rb); // rb-81117's slot

      assertEquals(
          1_689_116,
          utxo.currentPoint().slot(),
          "the Dijkstra ranking block was applied (not skipped as non-Conway)");
    }
  }

  @Test
  void applySpendsCreatesAndRollsBack(@TempDir Path dir) throws Exception {
    byte[] addrA = enterpriseAddr(0xAA);
    byte[] addrCC = enterpriseAddr(0xCC);
    byte[] txidA = txId(0xAA);
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(new RawUtxoStore.Entry(txidA, 0, conwayTxOut(addrA, 5_000_000)))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      LedgerPoint basePoint = new LedgerPoint(50, new byte[32]);
      SnapshotUtxoLsm utxo = new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 2160, null);

      byte[] newTxOut = conwayTxOut(addrCC, 1_000_000);
      ConwayBlockBody block = spendAndCreate(txidA, newTxOut);
      byte[] newTxId = bodyTxId(block);

      assertEquals(1, mapSize(utxo.byTxIn(txInQuery(txidA, 0))), "A present before");
      assertEquals(0, mapSize(utxo.byAddress(addrQuery(addrCC))), "addrCC empty before");

      utxo.apply(new LedgerPoint(100, new byte[] {1}), block);

      assertEquals(0, mapSize(utxo.byTxIn(txInQuery(txidA, 0))), "A spent after apply");
      assertEquals(1, mapSize(utxo.byTxIn(txInQuery(newTxId, 0))), "new output present by txin");
      assertEquals(1, mapSize(utxo.byAddress(addrQuery(addrCC))), "new output present by address");

      // Unknown rollback target → no-op.
      utxo.rollbackTo(new LedgerPoint(75, new byte[] {9}));
      assertEquals(0, mapSize(utxo.byTxIn(txInQuery(txidA, 0))), "no-op rollback — A still spent");

      // Rollback to the base undoes the block.
      utxo.rollbackTo(basePoint);
      assertEquals(1, mapSize(utxo.byTxIn(txInQuery(txidA, 0))), "A restored after rollback");
      assertEquals(
          0, mapSize(utxo.byTxIn(txInQuery(newTxId, 0))), "new output gone after rollback");
      assertEquals(0, mapSize(utxo.byAddress(addrQuery(addrCC))), "addrCC empty after rollback");
    }
  }

  /**
   * (DEF-3) The applyDiff idempotency guard compares slots, but a {@link LedgerPoint} carries a
   * hash. Re-delivering an already-applied block (catch-up→live overlap) must stay a silent no-op,
   * but a DIFFERENT block at the current slot with no intervening rollbackTo — a multi-leader slot
   * folded without the fork switch that must precede it — must fail loud, not be silently discarded
   * (which would let a wrong tip persist unseen).
   */
  @Test
  void applyingADifferentBlockAtTheCurrentSlotWithoutRollbackFailsLoud(@TempDir Path dir)
      throws Exception {
    byte[] txidA = txId(0xAA);
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(new RawUtxoStore.Entry(txidA, 0, conwayTxOut(enterpriseAddr(0xAA), 5)))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      LedgerPoint basePoint = new LedgerPoint(50, new byte[32]);
      SnapshotUtxoLsm utxo = new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 2160, null);

      ConwayBlockBody block = spendAndCreate(txidA, conwayTxOut(enterpriseAddr(0xCD), 3));
      LedgerPoint at100a = new LedgerPoint(100, new byte[] {1});
      LedgerPoint at100b = new LedgerPoint(100, new byte[] {2}); // same slot, DIFFERENT block hash

      utxo.apply(at100a, block);

      // (-) a different block at the current slot with no rollbackTo first: fail loud.
      IllegalStateException thrown =
          assertThrows(
              IllegalStateException.class,
              () -> utxo.apply(at100b, block),
              "a same-slot different block folded without a fork switch must fail loud");
      assertTrue(
          thrown.getMessage().contains("different block at the current slot"),
          "the message names the DEF-3 hazard: " + thrown.getMessage());

      // (+) re-delivering the exact same point is still an idempotent no-op.
      utxo.apply(at100a, block);

      // (+) an EARLIER already-applied block (catch-up re-delivery) is still silently skipped.
      utxo.apply(new LedgerPoint(75, new byte[] {9}), block);

      // (+) the legitimate fork switch — rollback first, then the competing block applies cleanly.
      utxo.rollbackTo(basePoint);
      utxo.apply(at100b, block);
      assertEquals(0, mapSize(utxo.byTxIn(txInQuery(txidA, 0))), "A spent by the switched-in block");
    }
  }

  @Test
  void applyingTheSameBlockTwiceIsIdempotent(@TempDir Path dir) throws Exception {
    byte[] txidA = txId(0xAB);
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(new RawUtxoStore.Entry(txidA, 0, conwayTxOut(enterpriseAddr(0xAB), 9)))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      LedgerPoint basePoint = new LedgerPoint(50, new byte[32]);
      SnapshotUtxoLsm utxo = new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 2160, null);

      ConwayBlockBody block = spendAndCreate(txidA, conwayTxOut(enterpriseAddr(0xCD), 7));
      byte[] newTxId = bodyTxId(block);
      LedgerPoint at100 = new LedgerPoint(100, new byte[] {1});

      utxo.apply(at100, block);
      utxo.apply(at100, block); // re-fetch/retry — must be a no-op, never a double spend/create

      assertEquals(0, mapSize(utxo.byTxIn(txInQuery(txidA, 0))), "A spent exactly once");
      assertEquals(
          1, mapSize(utxo.byTxIn(txInQuery(newTxId, 0))), "new output present exactly once");

      utxo.rollbackTo(basePoint);
      assertEquals(1, mapSize(utxo.byTxIn(txInQuery(txidA, 0))), "A restored after rollback");
      assertEquals(
          0, mapSize(utxo.byTxIn(txInQuery(newTxId, 0))), "new output gone after rollback");
    }
  }

  @Test
  void persistAndReopenRecoversTheLiveState(@TempDir Path dir) throws Exception {
    // Recovery-by-replay's durable half: persist() flushes the overlay to disk and checkpoints the
    // resume point; a fresh instance over the reopened overlay sees the spends/creates and resumes
    // from the flushed point (the chain is then re-followed from there).
    byte[] addrCC = enterpriseAddr(0xCC);
    byte[] txidA = txId(0xAA);
    Path overlayDir = dir.resolve("overlay");
    Path pointFile = dir.resolve("overlay-point");
    LedgerPoint basePoint = new LedgerPoint(50, new byte[32]);
    byte[] newTxId;
    try (RawUtxoStore base =
        RawUtxoStore.build(
            dir.resolve("base"),
            List.of(new RawUtxoStore.Entry(txidA, 0, conwayTxOut(enterpriseAddr(0xAA), 9)))
                .iterator())) {
      ConwayBlockBody block = spendAndCreate(txidA, conwayTxOut(addrCC, 1_000_000));
      newTxId = bodyTxId(block);

      LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK);
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 2160, 500, pointFile);
      // Persisted LedgerPoint hashes use the exact 32-byte production schema; retain tag 7 at byte
      // 31.
      byte[] checkpointHash = new byte[32];
      checkpointHash[31] = 7;
      utxo.apply(new LedgerPoint(100, checkpointHash), block);
      utxo.persist(); // flush the overlay + checkpoint the resume point
      assertEquals(100, utxo.resumePoint().slot());
      overlay.close();

      // Restart: reopen the overlay and rebuild the live UTxO over it.
      LsmUtxoStore reopened = LsmUtxoStore.open(overlayDir, BPK);
      SnapshotUtxoLsm resumed =
          new SnapshotUtxoLsm(null, 0, base, reopened, basePoint, 2160, 500, pointFile);
      assertEquals(100, resumed.resumePoint().slot(), "resumes from the checkpoint, not the base");
      assertEquals(0, mapSize(resumed.byTxIn(txInQuery(txidA, 0))), "A still spent after reopen");
      assertEquals(
          1, mapSize(resumed.byTxIn(txInQuery(newTxId, 0))), "created output durable after reopen");
      reopened.close();
    }
  }

  @Test
  void checkpointWriterRejectsANon32BytePointBeforePublishingIt(@TempDir Path dir)
      throws Exception {
    Path pointFile = dir.resolve("overlay-point");
    LedgerPoint basePoint = new LedgerPoint(50, new byte[32]);
    try (RawUtxoStore base =
            RawUtxoStore.build(dir.resolve("base"), java.util.Collections.emptyIterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 2160, 500, pointFile);

      assertThrows(
          IllegalArgumentException.class,
          () -> utxo.checkpointResume(new LedgerPoint(100, new byte[] {7}), false));
      assertFalse(Files.exists(pointFile), "an unreadable checkpoint must never be published");
    }
  }

  @Test
  void checkpointWriterTreatsTheExactOriginSentinelAsNoCheckpoint(@TempDir Path dir)
      throws Exception {
    Path pointFile = dir.resolve("overlay-point");
    LedgerPoint basePoint = new LedgerPoint(50, new byte[32]);
    try (RawUtxoStore base =
            RawUtxoStore.build(dir.resolve("base"), java.util.Collections.emptyIterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 2160, 500, pointFile);

      assertDoesNotThrow(() -> utxo.checkpointResume(Mempool.ORIGIN, false));
      assertFalse(Files.exists(pointFile), "origin has no concrete checkpoint to publish");
    }
  }

  @Test
  void checkpointWriterRejectsNearMissHashLengthsBeforePublishing(@TempDir Path dir)
      throws Exception {
    Path pointFile = dir.resolve("overlay-point");
    LedgerPoint basePoint = new LedgerPoint(50, new byte[32]);
    try (RawUtxoStore base =
            RawUtxoStore.build(dir.resolve("base"), java.util.Collections.emptyIterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 2160, 500, pointFile);

      assertAll(
          () ->
              assertThrows(
                  IllegalArgumentException.class,
                  () -> utxo.checkpointResume(new LedgerPoint(100, new byte[0]), false)),
          () ->
              assertThrows(
                  IllegalArgumentException.class,
                  () -> utxo.checkpointResume(new LedgerPoint(-1, new byte[] {1}), false)),
          () ->
              assertThrows(
                  IllegalArgumentException.class,
                  () -> utxo.checkpointResume(new LedgerPoint(100, null), false)),
          () ->
              assertThrows(
                  IllegalArgumentException.class,
                  () -> utxo.checkpointResume(new LedgerPoint(100, new byte[31]), false)),
          () ->
              assertThrows(
                  IllegalArgumentException.class,
                  () -> utxo.checkpointResume(new LedgerPoint(100, new byte[33]), false)));
      assertFalse(Files.exists(pointFile), "malformed identities must never be published");
    }
  }

  @Test
  void malformedCheckpointFallsBackToTheBasePoint(@TempDir Path dir) throws Exception {
    Path pointFile = dir.resolve("overlay-point");
    Files.write(pointFile, new byte[] {(byte) 0x82}); // truncated [version, point]
    LedgerPoint basePoint = new LedgerPoint(50, new byte[32]);
    try (RawUtxoStore base =
            RawUtxoStore.build(dir.resolve("base"), java.util.Collections.emptyIterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm resumed =
          new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 2160, 500, pointFile);

      assertEquals(basePoint, resumed.resumePoint());
    }
  }

  @Test
  void exactValidCheckpointStillResumes(@TempDir Path dir) throws Exception {
    Path pointFile = dir.resolve("overlay-point");
    byte[] checkpoint =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(new byte[32])
            .toByteArray();
    Files.write(pointFile, checkpoint);
    LedgerPoint basePoint = new LedgerPoint(50, new byte[32]);
    try (RawUtxoStore base =
            RawUtxoStore.build(dir.resolve("base"), java.util.Collections.emptyIterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm resumed =
          new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 2160, 500, pointFile);

      assertEquals(0, resumed.resumePoint().slot());
      assertArrayEquals(new byte[32], resumed.resumePoint().hash());
    }
  }

  @Test
  void linkedCheckpointIsNotFollowed(@TempDir Path dir) throws Exception {
    Path target =
        Files.write(
            dir.resolve("outside-point"),
            new CborWriter()
                .writeArrayHeader(2)
                .writeUInt(1)
                .writeArrayHeader(2)
                .writeUInt(0)
                .writeBytes(new byte[32])
                .toByteArray());
    Path pointFile = dir.resolve("overlay-point");
    Files.createSymbolicLink(pointFile, target);
    LedgerPoint basePoint = new LedgerPoint(50, new byte[32]);
    try (RawUtxoStore base =
            RawUtxoStore.build(dir.resolve("base"), java.util.Collections.emptyIterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm resumed =
          new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 2160, 500, pointFile);

      assertEquals(basePoint, resumed.resumePoint());
    }
  }

  @Test
  void genesisBaseOutputsAreServedByAddressAndEnumerated(@TempDir Path dir) throws Exception {
    // On a snapshot-less "genesis" net (e.g. magic-164) there is no `tables` map — the genesis
    // funds
    // are seeded straight into the off-heap `base` (RawUtxoStore). by-address / whole-utxo queries
    // must scan that base; previously only by-txin did, so a pool's initial (unspent) funds were
    // invisible by address. (+) regression that base outputs are reachable without a snapshot
    // table.
    byte[] addrA = enterpriseAddr(0xAA);
    byte[] addrB = enterpriseAddr(0xBB);
    byte[] txidA = txId(0xAA);
    byte[] txidB = txId(0xBB);
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(
                        new RawUtxoStore.Entry(txidA, 0, conwayTxOut(addrA, 5_000_000)),
                        new RawUtxoStore.Entry(txidB, 1, conwayTxOut(addrB, 7_000_000)))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      // tables == null: the genesis (snapshot-less) case.
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(null, 0, base, overlay, new LedgerPoint(0, new byte[32]), 2160, null);

      // by-address finds the base output (it did not before this fix).
      var byAddr = utxo.byAddress(addrQuery(addrA));
      assertEquals(1, mapSize(byAddr), "genesis base output reachable by address");
      // and the (-) case: an address with neither base nor overlay output yields nothing.
      assertEquals(
          0,
          mapSize(utxo.byAddress(addrQuery(enterpriseAddr(0xEE)))),
          "an address with no output is empty");

      // forEachLiveOutput enumerates both base outputs.
      var seen = new java.util.HashMap<Transaction.Input, Long>();
      utxo.forEachLiveOutput((in, addr, coin) -> seen.put(in, coin));
      assertEquals(2, seen.size(), "both genesis base outputs enumerated");
      assertEquals(5_000_000L, seen.get(new Transaction.Input(txidA, 0)));
      assertEquals(7_000_000L, seen.get(new Transaction.Input(txidB, 1)));
    }
  }

  @Test
  void spendingAGenesisBaseOutputExcludesItFromAddressAndEnumeration(@TempDir Path dir)
      throws Exception {
    // (+/-) once the overlay tombstones a base output (a post-genesis block spends it), by-address
    // and forEachLiveOutput must drop it — exactly as the `tables` path excludes overlay-tombstoned
    // base entries. And a brand-new overlay-created output is still returned (the overlay scan path
    // must keep working alongside the new base scan).
    byte[] addrA = enterpriseAddr(0xAA);
    byte[] addrCC = enterpriseAddr(0xCC);
    byte[] txidA = txId(0xAA);
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(new RawUtxoStore.Entry(txidA, 0, conwayTxOut(addrA, 5_000_000)))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      LedgerPoint basePoint = new LedgerPoint(0, new byte[32]);
      SnapshotUtxoLsm utxo = new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 2160, null);

      assertEquals(
          1, mapSize(utxo.byAddress(addrQuery(addrA))), "base output present before spend");

      // A post-genesis block spends the base output and creates a new one at addrCC.
      byte[] newTxOut = conwayTxOut(addrCC, 1_000_000);
      ConwayBlockBody block = spendAndCreate(txidA, newTxOut);
      byte[] newTxId = bodyTxId(block);
      utxo.apply(new LedgerPoint(100, new byte[] {1}), block);

      // The spent base output is gone from by-address and enumeration (tombstone-excluded).
      assertEquals(0, mapSize(utxo.byAddress(addrQuery(addrA))), "spent base output excluded");
      // The overlay-created output is returned (the overlay scan still works).
      assertEquals(1, mapSize(utxo.byAddress(addrQuery(addrCC))), "post-genesis create by address");

      var seen = new java.util.HashMap<Transaction.Input, Long>();
      utxo.forEachLiveOutput((in, addr, coin) -> seen.put(in, coin));
      assertEquals(1, seen.size(), "only the new output is live");
      assertFalse(
          seen.containsKey(new Transaction.Input(txidA, 0)), "spent base output not enumerated");
      assertEquals(1_000_000L, seen.get(new Transaction.Input(newTxId, 0)));
    }
  }

  @Test
  void overlayStaysBoundedWhileBaseSpendsAccumulate(@TempDir Path dir) throws Exception {
    // Apply many blocks, each spending its predecessor's output and creating a new one, with a tiny
    // rollback window so the memtable must flush — the overlay's heap stays bounded to the window.
    try (RawUtxoStore base =
            RawUtxoStore.build(dir.resolve("base"), List.<RawUtxoStore.Entry>of().iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK, 4)) {
      // window = 8 blocks, flush every 10 applied blocks → the memtable must shed settled blocks.
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, 0, base, overlay, new LedgerPoint(0, new byte[32]), 8, 10, null);

      byte[] prevTxId =
          txId(0); // a non-existent input for the first block (treated as a spend miss)
      for (int i = 1; i <= 200; i++) {
        ConwayBlockBody block = spendAndCreate(prevTxId, conwayTxOut(enterpriseAddr(i & 0xFF), i));
        utxo.apply(new LedgerPoint(i, new byte[] {(byte) i}), block);
        prevTxId = bodyTxId(block);
      }
      // The latest output is live; the memtable is bounded (it flushed settled blocks to runs).
      assertEquals(1, mapSize(utxo.byTxIn(txInQuery(prevTxId, 0))), "latest output live");
      assertTrue(
          overlay.memtableSize() <= 2L * 8 + 50,
          "overlay memtable bounded to ~window, not all 200 blocks: " + overlay.memtableSize());
      assertTrue(overlay.runCount() >= 1, "settled blocks were flushed to runs");
    }
  }
}
