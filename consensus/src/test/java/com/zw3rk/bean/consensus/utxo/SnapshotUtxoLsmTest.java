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
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.lang.foreign.MemorySegment;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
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
      // The point must genuinely have been folded for this to be the re-delivery case it claims:
      // passing a never-applied point here tested the opposite — that a NOVEL earlier block is
      // dropped, which is the UTxO loss Regression_novel_earlier_slot_block_is_not_silently_dropped
      // now pins as a fail-loud.
      LedgerPoint at75 = new LedgerPoint(75, new byte[] {9});
      utxo.rollbackTo(basePoint);
      utxo.apply(at75, block);
      utxo.apply(at100a, block);
      utxo.apply(at75, block);

      // (+) the legitimate fork switch — rollback first, then the competing block applies cleanly.
      utxo.rollbackTo(basePoint);
      utxo.apply(at100b, block);
      assertEquals(
          0, mapSize(utxo.byTxIn(txInQuery(txidA, 0))), "A spent by the switched-in block");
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

  /** A distinct 32-byte header hash per slot (mirrors the reorg regression's construction). */
  private static byte[] hashFor(int seed) {
    byte[] h = new byte[32];
    h[0] = (byte) (seed >>> 8);
    h[1] = (byte) seed;
    return h;
  }

  /** The DEF-2 fixture's derived ids: X (funded at 101) and the orphan-created 102 output. */
  private record OrphanedFold(byte[] txidX, byte[] txid102) {}

  /**
   * The DEF-2 scenario (mirrors {@code Regression_single_peer_reorg_utxo_rollback}): fund X at slot
   * 101 (on both forks) by spending the base UTxO {@code txidA}; spend X at 102 (orphan-only);
   * fillers 103–105 push 101 and 102 {@code > maxHistory=3} deep so they FOLD (flushEvery=1) — the
   * orphaned spend of X is settled, the frontier (and any checkpoint) lands at 102.
   */
  private static OrphanedFold applyOrphanedSpendScenario(SnapshotUtxoLsm impl, byte[] txidA) {
    ConwayBlockBody b101 = spendAndCreate(txidA, conwayTxOut(enterpriseAddr(0x11), 9_500_000));
    byte[] txidX = bodyTxId(b101);
    impl.apply(new LedgerPoint(101, hashFor(101)), b101);
    ConwayBlockBody b102 = spendAndCreate(txidX, conwayTxOut(enterpriseAddr(0x22), 9_400_000));
    byte[] txid102 = bodyTxId(b102);
    impl.apply(new LedgerPoint(102, hashFor(102)), b102);
    ConwayBlockBody b103 = spendAndCreate(txid102, conwayTxOut(enterpriseAddr(0x33), 9_300_000));
    byte[] txid103 = bodyTxId(b103);
    impl.apply(new LedgerPoint(103, hashFor(103)), b103);
    ConwayBlockBody b104 = spendAndCreate(txid103, conwayTxOut(enterpriseAddr(0x44), 9_200_000));
    byte[] txid104 = bodyTxId(b104);
    impl.apply(new LedgerPoint(104, hashFor(104)), b104);
    impl.apply(
        new LedgerPoint(105, hashFor(105)),
        spendAndCreate(txid104, conwayTxOut(enterpriseAddr(0x55), 9_100_000)));
    return new OrphanedFold(txidX, txid102);
  }

  /**
   * (DEF-2 window (b)) A below-frontier restore is memtable-only — no flush, no manifest, no point
   * write. A process crash before the frontier re-converges leaves disk = the pre-rollback runs +
   * the checkpoint at the ORPHANED frontier, and that stale pair PASSES the loadCheckpoint guard
   * (checkpoint slot == highestFlushedSlot holds for it too), so a reopen silently resumes the
   * orphaned state: X reads absent (its orphan-only spend is baked into the runs) and the
   * orphan-created 102 output reads live. The restore-intent marker published before the restore's
   * first memtable write must make the reopen heal (the invalid-checkpoint discard) instead: back
   * at the BASE with a pristine overlay. RED before the fix (resumes at 102); GREEN after.
   */
  @Test
  void crashAfterBelowFrontierRollbackMustNotSilentlyResumeTheOrphanedState(@TempDir Path dir)
      throws Exception {
    byte[] txidA = txId(0xAA);
    Path overlayDir = dir.resolve("overlay");
    Path pointFile = dir.resolve("overlay-point");
    Path restoreMarker = dir.resolve("overlay-point.restore"); // the pointFile sibling contract
    LedgerPoint basePoint = new LedgerPoint(100, hashFor(100));
    try (RawUtxoStore base =
        RawUtxoStore.build(
            dir.resolve("base"),
            List.of(new RawUtxoStore.Entry(txidA, 0, conwayTxOut(enterpriseAddr(0xAA), 5_000_000)))
                .iterator())) {
      LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK);
      SnapshotUtxoLsm impl =
          new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 3, 1, pointFile);
      OrphanedFold f = applyOrphanedSpendScenario(impl, txidA);
      assertEquals(
          102, impl.resumePoint().slot(), "101 and 102 folded — frontier and checkpoint at 102");

      // Deep re-anchor below the folded frontier: the orphan spend of X is undone — memtable-only.
      impl.rollbackTo(new LedgerPoint(101, hashFor(101)));
      assertEquals(
          1,
          mapSize(impl.byTxIn(txInQuery(f.txidX(), 0))),
          "X is live after the below-frontier restore");

      // Process death before re-convergence: close WITHOUT persist() — the memtable restore
      // evaporates; disk keeps the pre-rollback runs + the checkpoint at the orphaned 102.
      overlay.close();

      LsmUtxoStore reopened = LsmUtxoStore.open(overlayDir, BPK);
      SnapshotUtxoLsm resumed =
          new SnapshotUtxoLsm(null, 0, base, reopened, basePoint, 3, 1, pointFile);

      assertEquals(
          basePoint,
          resumed.resumePoint(),
          "the reopen must NOT silently resume the orphaned frontier — the restore-intent marker"
              + " forces the discard-heal back to the base point");
      assertEquals(basePoint, resumed.currentPoint(), "the applied point healed to the base too");
      assertEquals(
          1,
          mapSize(resumed.byTxIn(txInQuery(txidA, 0))),
          "pristine overlay: the base UTxO reads live again (its spend is gone with the runs)");
      assertEquals(
          0,
          mapSize(resumed.byTxIn(txInQuery(f.txid102(), 0))),
          "the orphan-created 102 output is gone (the tainted runs were discarded)");
      assertFalse(Files.exists(pointFile), "the tainted checkpoint was removed by the heal");
      assertFalse(Files.exists(restoreMarker), "the restore-intent marker never survives a boot");
      reopened.close();
    }
  }

  /**
   * (DEF-2 window (a)) restoreSettledBelowFrontier used to POP each fold's undo entry off the log
   * BEFORE replaying its keys — a mid-replay throw lost the popped fold's remaining keys forever,
   * so a retried rollbackTo "succeeded" while serving a silently wrong UTxO (an orphan-only spend
   * stayed tombstoned, or an orphan-created output stayed live, depending on map order). With
   * stage-then-commit the throw precedes the pop, so the retry replays everything. Both keys are
   * asserted, making the test HashMap-iteration-order-proof. RED before the fix; GREEN after.
   */
  @Test
  void aMidRestoreThrowMustNotLoseTheFoldsRemainingKeysForARetry(@TempDir Path dir)
      throws Exception {
    byte[] txidA = txId(0xAA);
    LedgerPoint basePoint = new LedgerPoint(100, hashFor(100));
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(
                        new RawUtxoStore.Entry(
                            txidA, 0, conwayTxOut(enterpriseAddr(0xAA), 5_000_000)))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm impl = new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 3, 1, null);
      OrphanedFold f = applyOrphanedSpendScenario(impl, txidA);
      assertEquals(102, impl.resumePoint().slot(), "101 and 102 folded — frontier at 102");

      // Arm the per-key seam: fold 102's undo holds exactly two keys (X's Present pre-image and
      // the 102-created output's Absent pre-image). Throw on the SECOND, whichever comes first.
      int[] keysSeen = {0};
      impl.restoreReplayKeyHookForTest =
          () -> {
            if (++keysSeen[0] == 2) {
              throw new IllegalStateException("injected mid-restore failure");
            }
          };
      IllegalStateException thrown =
          assertThrows(
              IllegalStateException.class,
              () -> impl.rollbackTo(new LedgerPoint(101, hashFor(101))),
              "the injected mid-restore failure must surface, not be swallowed");
      assertTrue(thrown.getMessage().contains("injected"), thrown.getMessage());
      assertEquals(2, keysSeen[0], "the restore replayed per key and failed on the second");

      // RETRY: the full canonical slot-101 state must come back — BOTH keys, order-proof.
      impl.restoreReplayKeyHookForTest = null;
      impl.rollbackTo(new LedgerPoint(101, hashFor(101)));

      assertEquals(
          1,
          mapSize(impl.byTxIn(txInQuery(f.txidX(), 0))),
          "X (spent only on the orphaned suffix) must be LIVE after the retried rollback");
      assertEquals(
          0,
          mapSize(impl.byTxIn(txInQuery(f.txid102(), 0))),
          "the orphan-created 102 output must be ABSENT after the retried rollback");
      assertEquals(101, impl.currentPoint().slot(), "the applied point re-anchored at 101");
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

  @Test
  void overlappingOverlayAndVolatileEntriesAreNotDoubleCounted(@TempDir Path dir) throws Exception {
    // A volatile fold landing between the volatileNet snapshot and the overlay scan leaves the
    // same key in BOTH layers. The byte accounting must charge the overlap once, or a tight
    // maxBytes spuriously throws QueryReplyTooLargeException on a single live entry.
    byte[] addrA = enterpriseAddr(0xAA);
    byte[] txid = txId(0xDB);
    byte[] value = conwayTxOut(addrA, 5_000_000);
    try (RawUtxoStore base =
            RawUtxoStore.build(dir.resolve("base"), List.<RawUtxoStore.Entry>of().iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, 0, base, overlay, new LedgerPoint(50, new byte[32]), 2160, null);
      // The settled overlay holds K ...
      overlay.put(txid, 0, value, 60);
      // ... while a not-yet-folded volatile layer holds the SAME key: the mid-fold state.
      Field headField = SnapshotUtxoLsm.class.getDeclaredField("head");
      headField.setAccessible(true);
      LedgerHandle head = (LedgerHandle) headField.get(utxo);
      LedgerHandle overlapped =
          head.apply(Map.of(new UtxoKey(txid, 0), new UtxoLookup.Present(value)), 100);
      headField.set(utxo, overlapped);

      // Exactly one entry's bytes fit; two would not. Pre-fix the overlap is charged twice and
      // this throws; post-fix the second charge is a zero delta and the entry is served once.
      int singleBytes = 36 + value.length;
      byte[] answer = utxo.byAddress(addrQuery(addrA), 2 * singleBytes - 1);
      assertEquals(1, mapSize(answer), "the overlapping key is served once");
    }
  }

  @Test
  void persistWhileRunsAheadAfterRealignToDoesNotInvalidateCheckpoint(@TempDir Path dir)
      throws Exception {
    byte[] txidA = txId(0xAA);
    Path overlayDir = dir.resolve("overlay");
    Path pointFile = dir.resolve("overlay-point");
    LedgerPoint basePoint = new LedgerPoint(100, hashFor(100));
    try (RawUtxoStore base =
        RawUtxoStore.build(
            dir.resolve("base"),
            List.of(new RawUtxoStore.Entry(txidA, 0, conwayTxOut(enterpriseAddr(0xAA), 5_000_000)))
                .iterator())) {
      LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK);
      SnapshotUtxoLsm impl =
          new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 3, 1, pointFile);
      applyOrphanedSpendScenario(impl, txidA);
      impl.persist();
      assertEquals(105, impl.resumePoint().slot(), "persisted at 105");
      assertEquals(105, overlay.highestFlushedSlot(), "runs flushed up to 105");

      // Realign back to basePoint (100 < highestFlushedSlot=105) and call persist() before
      // catch-up reaches 105: checkpoint must not overwrite pointFile with slot 100.
      impl.realignTo(basePoint);
      impl.persist();
      overlay.close();

      LsmUtxoStore reopened = LsmUtxoStore.open(overlayDir, BPK);
      SnapshotUtxoLsm resumed =
          new SnapshotUtxoLsm(null, 0, base, reopened, basePoint, 3, 1, pointFile);
      assertEquals(
          new LedgerPoint(105, hashFor(105)),
          resumed.resumePoint(),
          "consistent frontier checkpoint at 105 is preserved across realignTo + persist");
      reopened.close();
    }
  }
}
