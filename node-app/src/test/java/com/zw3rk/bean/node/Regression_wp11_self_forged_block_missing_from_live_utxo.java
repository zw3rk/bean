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
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (WP11, live defect 2026-07-15) — <b>a self-forged block's body transactions never
 * reach the live UTxO view</b> on the multi-peer follow path.
 *
 * <p>The {@code ForgeLoop} appends a forged block straight to the {@link ChainDb} (its append is
 * part of the atomic forge step) but nothing feeds it through the follow {@link BlockSink} chain.
 * When the network then builds on bean's block, the {@link MultiPeerFollower} adopts the peer
 * <em>suffix</em> via {@link ReorgCoordinator} with the common ancestor AT (or above) bean's own
 * block — so the self-forged block's UTxO diff is gap-skipped forever (the per-sink slot guard
 * happily applies the later suffix). The chain store permanently LEADS the derived sinks — the very
 * invariant the σ-drift #35 rollback in {@link ReorgCoordinator} exists to protect.
 *
 * <p>Live evidence (leios, bundle b3bc02782): bean forged canonical magic-164 block 51922 (slot
 * 1225866, hash {@code 98554b11a437bfd0…}) carrying the operator's 10-tx flood
 * ({@code 4271ceb8… … 99cf2cfa…}, root {@code 7dc7c053…#0}); the network adopted and built on it;
 * yet 30+ minutes later bean's own {@code query utxo} still showed the root UNSPENT and N2C
 * admission rejected a spend of tx10's output with {@code BadInputsUTxO}. The single-peer path is
 * immune ({@code NodeFollower.persistFollowedBlock} applies an upstream-served copy of an
 * in-our-chain block); every deployed producer (leios, preview, preprod) runs multi-peer.
 *
 * <p>The fix: at every adoption, {@link ReorgCoordinator} first <b>heals the gap</b> between the
 * sink chain's {@code appliedPoint} and the common ancestor by applying the missing local-chain
 * blocks (bean's own forged blocks) from the {@link ChainDb} — restoring "the chain store must
 * never lead the derived sinks" mechanically at the single place all multi-peer adoptions commit.
 */
final class Regression_wp11_self_forged_block_missing_from_live_utxo {

  // ------------------------------------------------------------ level 1: coordinator semantics

  /** A sink recording applied slots — the ReorgCoordinatorTest pattern. */
  private static final class RecordingSink implements BlockSink {
    final List<Long> applied = new ArrayList<>();
    LedgerPoint at; // the lockstep applied point (what MultiForkUtxoSink reports)

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      // Mirror the production sinks' idempotency guard: never re-apply at or below the point.
      if (at != null && point.slot() <= at.slot()) {
        return;
      }
      applied.add(point.slot());
      at = point;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      applied.removeIf(slot -> slot > point.slot());
      at = point;
    }

    @Override
    public java.util.Optional<LedgerPoint> appliedPoint() {
      return java.util.Optional.ofNullable(at);
    }
  }

  private static byte[] hashOf(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    return h;
  }

  private static ChainDb.Block chainBlock(int n, byte[] prev, byte[] body) {
    return new ChainDb.Block(n, 100L * n, hashOf(n), prev, new byte[] {(byte) n}, body);
  }

  @Test
  void adoptionOnTopOfASelfForgedBlockAppliesItsBodyToTheSinks(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      RecordingSink sink = new RecordingSink();
      // The followed chain 1..3, chain + sinks in lockstep (what the follower does).
      byte[] prev = new byte[0];
      for (int n = 1; n <= 3; n++) {
        ChainDb.Block b = chainBlock(n, prev, new byte[] {(byte) (n + 50)});
        assertTrue(db.addBlock(b));
        sink.applyBlock(new LedgerPoint(b.slotNo(), b.hash()), b.body());
        prev = b.hash();
      }
      // THE FORGE (production behaviour): bean's block 4 is appended to the ChainDb ONLY —
      // ForgeLoop.forgeSlot appends as part of the atomic forge step; no sink ever sees it.
      ChainDb.Block forged = chainBlock(4, hashOf(3), new byte[] {(byte) 54});
      assertTrue(db.addBlock(forged));

      // The network builds on bean's block: the follower adopts the peer suffix (block 5) with
      // the common ancestor AT bean's forged block — exactly what MultiPeerFollower commits.
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);
      ChainDb.Block peer = chainBlock(5, hashOf(4), new byte[] {(byte) 55});
      assertTrue(
          coordinator.reorg(
              forged.hash(),
              new LedgerPoint(forged.slotNo(), forged.hash()),
              List.of(
                  new ReorgCoordinator.ForkBlock(
                      peer, new LedgerPoint(peer.slotNo(), peer.hash()), peer.body()))));

      assertTrue(
          sink.applied.contains(400L),
          "the self-forged block's body MUST be applied to the sinks at the next adoption — the"
              + " chain store must never lead the derived sinks (σ-drift #35 invariant); got "
              + sink.applied);
      assertEquals(
          List.of(100L, 200L, 300L, 400L, 500L),
          sink.applied,
          "the heal applies the gap block IN ORDER, before the adopted suffix");
    }
  }

  // ------------------------------------------------------ level 2: the real live-UTxO view

  private static final int NET = 0;

  @Test
  void selfForgedBodyTxsReachTheLiveUtxoViewAtTheNextAdoption(@TempDir Path dir) throws Exception {
    byte[] fundingOut = conwayTxOut(enterpriseAddr(1), 9_489_000_000L);
    LedgerPoint basePoint = new LedgerPoint(100, hashFor(0));
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(new RawUtxoStore.Entry(txid(0xAA), 0, fundingOut)).iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
        ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      // The exact FullNodeMain live-view composition: SnapshotUtxoLsm as the N2C query view,
      // driven by a MultiForkUtxoSink over the shared settled backing (ADR-0023 A1).
      SnapshotUtxoLsm liveView =
          new SnapshotUtxoLsm(null, NET, base, overlay, basePoint, 16, 8, null);
      MultiForkUtxo forks = new MultiForkUtxo(liveView.settledBacking(), "main");
      MultiForkUtxoSink sink = new MultiForkUtxoSink(forks, "main", liveView, basePoint, 16, 8);
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);

      // Block A (peer, slot 101): spends the base funding input, creates A0. Chain + sink in
      // lockstep, as the follower applies every peer block.
      Transaction.Input funding = new Transaction.Input(txid(0xAA), 0);
      byte[] outA0 = conwayTxOut(enterpriseAddr(9), 1_000_000);
      byte[] bodyA = txBody(List.of(funding), List.of(outA0));
      byte[] txIdA = com.zw3rk.bean.ledger.conway.ConwayTx.txId(bodyA);
      ChainDb.Block blockA = storedBlock(1, 101, hashFor(1), hashFor(0), bodyA);
      assertTrue(db.addBlock(blockA));
      sink.applyBlock(new LedgerPoint(101, blockA.hash()), blockA.body());
      Transaction.Input a0 = new Transaction.Input(txIdA, 0);
      assertTrue(liveView.liveView().containsKey(a0), "the peer block's output is live");

      // Block F (SELF-FORGED, slot 103): bean's forge packs a tx spending A0, creating F0 + F1 —
      // the live 51922 shape. Production appends to the ChainDb only (ForgeLoop.forgeSlot); no
      // sink apply happens on the forge path.
      byte[] outF0 = conwayTxOut(enterpriseAddr(10), 400_000);
      byte[] outF1 = conwayTxOut(enterpriseAddr(11), 500_000);
      byte[] bodyF = txBody(List.of(a0), List.of(outF0, outF1));
      byte[] txIdF = com.zw3rk.bean.ledger.conway.ConwayTx.txId(bodyF);
      ChainDb.Block blockF = storedBlock(2, 103, hashFor(2), hashFor(1), bodyF);
      assertTrue(db.addBlock(blockF), "the forge appends bean's block to the chain store");

      // Block P (peer, slot 105, prev = bean's block): the network built on bean's block and
      // spends F0. The follower adopts the suffix with the common ancestor AT bean's block.
      Transaction.Input f0 = new Transaction.Input(txIdF, 0);
      byte[] outP0 = conwayTxOut(enterpriseAddr(12), 300_000);
      byte[] bodyP = txBody(List.of(f0), List.of(outP0));
      byte[] txIdP = com.zw3rk.bean.ledger.conway.ConwayTx.txId(bodyP);
      ChainDb.Block blockP = storedBlock(3, 105, hashFor(3), hashFor(2), bodyP);
      assertTrue(
          coordinator.reorg(
              blockF.hash(),
              new LedgerPoint(103, blockF.hash()),
              List.of(
                  new ReorgCoordinator.ForkBlock(
                      blockP, new LedgerPoint(105, blockP.hash()), blockP.body()))));

      // THE WP11 ACCEPTANCE: the live view (the same map N2C `query utxo` and mempool admission
      // read) reflects the SELF-FORGED block's spends and outputs after the adoption.
      Map<Transaction.Input, com.zw3rk.bean.ledger.conway.UtxoEntry> view =
          liveView.liveView();
      assertFalse(
          view.containsKey(a0),
          "the input bean's own forged block spent must be SPENT in the live view (live: root"
              + " 7dc7c053…#0 stayed unspent after bean forged 51922)");
      assertTrue(
          view.containsKey(new Transaction.Input(txIdF, 1)),
          "the self-forged block's surviving output must be LIVE in the view (live: the flood"
              + " outputs were invisible — BadInputsUTxO on spending them)");
      assertTrue(
          view.containsKey(new Transaction.Input(txIdP, 0)),
          "the adopted peer suffix's output is live (the suffix applied either way)");
      assertFalse(view.containsKey(f0), "the peer suffix's spend of the forged output applied");
    }
  }

  // ------------------------------------------------------------------ fixture (MultiForkUtxoSinkTest pattern)

  private static ChainDb.Block storedBlock(
      long no, long slot, byte[] hash, byte[] prev, byte[] txBody) {
    return new ChainDb.Block(no, slot, hash, prev, bareHeader(), conwayBlockWithTx(txBody));
  }

  /** A raw Conway block [7, [header, [tx_body], [{}], {}, []]] carrying one valid transaction. */
  private static byte[] conwayBlockWithTx(byte[] txBody) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(bareHeader())
        .writeArrayHeader(1)
        .writeEncoded(txBody)
        .writeArrayHeader(1)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  private static byte[] bareHeader() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }

  private static byte[] txBody(List<Transaction.Input> spends, List<byte[]> outs) {
    CborWriter w = new CborWriter().writeMapHeader(3).writeUInt(0).writeArrayHeader(spends.size());
    for (Transaction.Input s : spends) {
      w.writeArrayHeader(2).writeBytes(s.txId()).writeUInt(s.index());
    }
    w.writeUInt(1).writeArrayHeader(outs.size());
    for (byte[] o : outs) {
      w.writeEncoded(o);
    }
    w.writeUInt(2).writeUInt(0); // fee (D-BODYREQ: a required key)
    return w.toByteArray();
  }

  private static byte[] enterpriseAddr(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static byte[] conwayTxOut(byte[] addr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] txid(int fill) {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) fill);
    return id;
  }

  private static byte[] hashFor(long n) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (n >>> (8 * i));
    }
    return h;
  }
}
