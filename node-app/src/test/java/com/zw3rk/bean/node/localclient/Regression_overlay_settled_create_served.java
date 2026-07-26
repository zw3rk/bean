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

import static org.junit.jupiter.api.Assertions.*;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for the 5th from-genesis overlay layer: a create that has fallen ≥k deep and been
 * <b>folded</b> into the overlay's durable runs (and compacted) goes missing from {@code query
 * utxo} — both by-txin and by-address return {@code {}} for a UTxO that genuinely exists on-chain
 * (root-caused live on magic-164: txin {@code 010ffd21…#0}, 8995778267 lovelace, ~31k slots deep,
 * served by an oracle on the identical chain). The volatile apply path is correct (an isolated
 * apply + immediate byTxIn serves the create); the defect is downstream, in settling the volatile
 * layer into the durable runs (fold) or reading back from them.
 *
 * <p>This drives a small genesis (snapshot-less, {@code tables == null}) {@link SnapshotUtxoLsm}
 * over a real {@link LsmUtxoStore} overlay: it creates an output at a known slot, then applies
 * enough further blocks to force a {@code foldThrough} past that slot (settling it into the runs)
 * plus a {@code compactOnce}, then queries the create. The create must be served by both {@code
 * byTxIn} and {@code byAddress} after it is settled — it fails on leios-m8 HEAD and passes after
 * the fix.
 */
class Regression_overlay_settled_create_served {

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

  private static int mapSize(byte[] utxoMapCbor) {
    return (int) new CborReader(MemorySegment.ofArray(utxoMapCbor)).readMapHeader();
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
  void settledCreateIsServedByTxInAndByAddress(@TempDir Path dir) throws Exception {
    // Genesis (snapshot-less) net, like magic-164: no `tables` map, an empty off-heap base. A tiny
    // rollback window + flush cadence forces the fold/flush quickly so we can settle a create deep.
    byte[] uniqueAddr = enterpriseAddr(0x42); // the address of the long-lived create we will query
    try (RawUtxoStore base =
            RawUtxoStore.build(dir.resolve("base"), List.<RawUtxoStore.Entry>of().iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK, 4)) {
      // window (maxHistory) = 8 blocks, flush every 10 applied blocks → settled blocks fold + flush.
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, 0, base, overlay, new LedgerPoint(0, new byte[32]), 8, 10, null);

      // Block 1 creates the output we care about (at a unique address), spending a non-existent
      // input (a genesis-less first block). This is the create that must survive being settled.
      ConwayBlockBody created = spendAndCreate(txId(0), conwayTxOut(uniqueAddr, 8_995_778_267L));
      byte[] createdTxId = bodyTxId(created);
      utxo.apply(new LedgerPoint(1, new byte[] {1}), created);

      // While still volatile (< k deep) the create is served — the known-good apply path.
      assertEquals(
          1, mapSize(utxo.byTxIn(txInQuery(createdTxId, 0))), "create served while volatile (txin)");
      assertEquals(
          1, mapSize(utxo.byAddress(addrQuery(uniqueAddr))), "create served while volatile (addr)");

      // Apply many further unrelated blocks (each at a distinct address, none spending the create)
      // so block 1 falls ≥k deep and the fold settles it into the durable runs (with a compaction).
      // Keep the create unspent — chain the fillers off their own outputs.
      byte[] fillerPrev = txId(0xF0);
      for (int i = 2; i <= 200; i++) {
        ConwayBlockBody filler =
            spendAndCreate(fillerPrev, conwayTxOut(enterpriseAddr(0x80 | (i & 0x3F)), i));
        utxo.apply(new LedgerPoint(i, new byte[] {(byte) i}), filler);
        fillerPrev = bodyTxId(filler);
      }

      // The create is now settled (folded into the runs, well past the rollback window). It must
      // STILL be served by both query paths.
      assertEquals(
          1,
          mapSize(utxo.byTxIn(txInQuery(createdTxId, 0))),
          "settled create must be served by txin");
      assertEquals(
          1,
          mapSize(utxo.byAddress(addrQuery(uniqueAddr))),
          "settled create must be served by address");
    }
  }

  @Test
  void settledCreateIsServedWithNoBase(@TempDir Path dir) throws Exception {
    // The pure from-genesis variant where the engine IS the whole UTxO (a null base — there is no
    // genesis initialFunds table to scan): a settled create lives ONLY in the overlay runs, so the
    // by-address read must surface it from {@code overlay.scanLive} alone (the {@code base != null}
    // and {@code tables != null} scan branches are both skipped). This exercises the genesis-net
    // read path #61 calls out, with neither a tables map nor a base to fall back to.
    byte[] uniqueAddr = enterpriseAddr(0x57);
    try (LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK, 4)) {
      // base == null: the off-heap engine is the entire UTxO (a snapshot-less, fundless genesis).
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(null, 0, null, overlay, new LedgerPoint(0, new byte[32]), 8, 10, null);

      ConwayBlockBody created = spendAndCreate(txId(0), conwayTxOut(uniqueAddr, 8_995_778_267L));
      byte[] createdTxId = bodyTxId(created);
      utxo.apply(new LedgerPoint(1, new byte[] {1}), created);

      for (int i = 2; i <= 200; i++) {
        ConwayBlockBody filler =
            spendAndCreate(txId(2_000 + i), conwayTxOut(enterpriseAddr(0x80 | (i & 0x3F)), i));
        utxo.apply(new LedgerPoint(i, new byte[] {(byte) i}), filler);
      }

      assertEquals(
          1,
          mapSize(utxo.byTxIn(txInQuery(createdTxId, 0))),
          "settled create served by txin (no base)");
      assertEquals(
          1,
          mapSize(utxo.byAddress(addrQuery(uniqueAddr))),
          "settled create served by address (no base)");
    }
  }
}
