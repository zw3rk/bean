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
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoView;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for the from-genesis {@code query utxo} wiring defect (root cause of bean's magic-164
 * query-utxo divergence): on the snapshot-less follow path the off-heap UTxO overlay ({@link
 * SnapshotUtxoLsm}) is correctly populated, but {@code query utxo} was answered by a bare {@link
 * ChainNodeQueryState} that never read the overlay — so it returned {@code {}} regardless of
 * overlay correctness, while the snapshot path's {@link SnapshotNodeQueryState} served it fine.
 *
 * <p>The fix gives {@link ChainNodeQueryState} an optional overlay (a {@code (ChainReader,
 * SnapshotUtxoView)} ctor) and serves {@code GetUTxOByTxIn} / {@code GetUTxOByAddress} from it,
 * mirroring {@link SnapshotNodeQueryState}. {@code FullNodeMain} then passes the <em>same</em> live
 * {@code snapshotUtxo} instance on the from-genesis path.
 *
 * <p>This drives a real {@link SnapshotUtxoLsm} overlay (genesis, snapshot-less, {@code base ==
 * null}) with one applied create, wraps it in a {@link ChainNodeQueryState}, and asserts the create
 * is served via both {@code utxoByTxInCbor} and {@code utxoByAddressCbor}. It fails on leios-m8
 * HEAD (no overlay ctor / the overlay is ignored — empty {@code null} result) and passes after the
 * fix. A no-overlay {@link ChainNodeQueryState} must still serve the empty default (unchanged).
 */
class Regression_genesis_query_serves_overlay_utxo {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  /** A stub chain reader at origin — this regression only exercises the UTxO query path. */
  private static ChainReader originReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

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
  void genesisChainQueryStateServesOverlayUtxo(@TempDir Path dir) throws Exception {
    // Genesis (snapshot-less) net, like magic-164: base == null so the off-heap engine IS the whole
    // UTxO; the SAME overlay instance the follow loop writes to is what we query through.
    byte[] uniqueAddr = enterpriseAddr(0x42);
    try (LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK, 4)) {
      SnapshotUtxoLsm snapshotUtxo =
          new SnapshotUtxoLsm(
              null, 0, null, overlay, new LedgerPoint(0, new byte[32]), 8, 10, null);

      ConwayBlockBody created = spendAndCreate(txId(0), conwayTxOut(uniqueAddr, 8_995_778_267L));
      byte[] createdTxId = bodyTxId(created);
      snapshotUtxo.apply(new LedgerPoint(1, new byte[] {1}), created);

      // The from-genesis query state, wired with the SAME live overlay instance FullNodeMain
      // passes.
      ChainNodeQueryState queryState = new ChainNodeQueryState(originReader(), snapshotUtxo);

      // The fix: query utxo (by txin AND by address) must serve the overlay create — NOT the empty
      // default. On leios-m8 HEAD there is no (ChainReader, SnapshotUtxoView) ctor / the overlay is
      // ignored, so these fail.
      byte[] byTxIn = queryState.utxoByTxInCbor(txInQuery(createdTxId, 0));
      assertNotNull(byTxIn, "from-genesis query utxo by-txin must serve the overlay, not null");
      assertEquals(1, mapSize(byTxIn), "overlay create served by txin");

      byte[] byAddr = queryState.utxoByAddressCbor(addrQuery(uniqueAddr));
      assertNotNull(byAddr, "from-genesis query utxo by-address must serve the overlay, not null");
      assertEquals(1, mapSize(byAddr), "overlay create served by address");
    }
  }

  @Test
  void noOverlayChainQueryStateServesEmptyDefault() {
    // The unchanged behaviour: a bare (no-overlay) ChainNodeQueryState — a fresh, unsynced node —
    // must still answer the empty default (null) for both UTxO queries.
    ChainNodeQueryState bare = new ChainNodeQueryState(originReader());
    assertNull(
        bare.utxoByTxInCbor(txInQuery(txId(0), 0)),
        "no-overlay node serves the empty default (txin)");
    assertNull(
        bare.utxoByAddressCbor(addrQuery(enterpriseAddr(0x42))),
        "no-overlay node serves the empty default (address)");
  }
}
