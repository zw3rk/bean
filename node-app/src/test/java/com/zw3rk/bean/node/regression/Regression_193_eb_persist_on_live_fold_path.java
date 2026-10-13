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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.leios.EbTxSlotObserver;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.FromGenesisCertStateReplay;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.EbTxStore;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression #193 (RCA #189, LIVE-PATH follow-up) — the durable EB tx-body persist must fire on the
 * <b>real live fold seam</b>, not only when the resolver is called in isolation.
 *
 * <p><b>The bug the first #193 fix missed.</b> The first fix persisted at resolve-at-fold-time by
 * wrapping the {@code ebTxsForSlot} resolver the {@link EbFoldingBlockSink} calls. But on the demo
 * (magic-164) wire the EB layer is fetched on a <em>dedicated connection</em> ({@code
 * LeiosEbFollower} → {@link LeiosRelayStore#putTxs}), asynchronously from the ledger follow that
 * adopts ranking blocks. An EB routinely lands in memory <em>after</em> its RB was already adopted
 * RB-only — so the fold never re-resolves it and the resolve-time persist silently missed it. Live
 * evidence: after a genesis→tip refold {@code db/leios/eb-txs/eb-txs.dat} was 0 bytes despite ~8.5k
 * EBs folded. The earlier unit tests missed it because they called the resolver directly, never the
 * live populate/fold seam.
 *
 * <p><b>The fix.</b> Persist at the POPULATE point — {@link LeiosRelayStore#putTxs} (demo) and
 * {@code LeiosProducerService.sink().ebFetched} (CIP) — via an {@link EbTxSlotObserver}, so every
 * observed EB is durably stored regardless of fold timing.
 *
 * <p>This test drives the real seams: it stores an EB-carried delegation through the actual {@link
 * LeiosRelayStore#putTxs} with the durable observer attached (exactly as {@code FullNodeMain} wires
 * it), asserts the sidecar received the put, drives the real {@link EbFoldingBlockSink} fold path
 * over that slot, and then asserts a boot re-fold from the reopened sidecar credits the pool.
 */
final class Regression_193_eb_persist_on_live_fold_path {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * transaction_body { 0: inputs, 1: [], 2: 0, 4: certificates [ (2, [0, staker], poolId) ] } —
   * delegation.
   */
  private static byte[] delegationBody(byte[] staker, byte[] poolId) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(staker)
        .writeBytes(poolId)
        .toByteArray();
  }

  /**
   * transaction_body { 0: inputs, 1: [], 2: 0, 4: certs [ (3, op, vrf, …) ] } — pool registration.
   */
  private static byte[] poolRegBody(byte[] poolId, byte[] vrf) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(10)
        .writeUInt(3)
        .writeBytes(poolId)
        .writeBytes(vrf)
        .writeUInt(0)
        .writeUInt(170_000_000L)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1)
        .writeBytes(filled(29, 0xE0))
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeNull()
        .toByteArray();
  }

  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  private static byte[] bodyWithOutput(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(170_000L)
        .toByteArray();
  }

  private static byte[] dijkstraBlock(long slot, byte[] issuerVkey, byte[]... txBodies) {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(1)
            .writeUInt(slot)
            .writeNull()
            .writeBytes(issuerVkey)
            .writeBytes(filled(32, 0x22))
            .writeArrayHeader(2)
            .writeBytes(filled(64, 0x33))
            .writeBytes(filled(80, 0x44))
            .writeUInt(0)
            .writeBytes(filled(32, 0x00))
            .writeArrayHeader(4)
            .writeBytes(filled(32, 0x55))
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(filled(64, 0x66))
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0)
            .writeBytes(filled(448, 0x77))
            .toByteArray();
    CborWriter txSeg = new CborWriter().writeArrayHeader(txBodies.length);
    for (byte[] b : txBodies) {
      txSeg.writeEncoded(b);
    }
    // transaction_witness_sets: one empty witness set per body (b == w, D-BVEC).
    CborWriter witSeg = new CborWriter().writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      witSeg.writeMapHeader(0);
    }
    byte[] emptyArray = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8)
        .writeArrayHeader(7)
        .writeEncoded(header)
        .writeEncoded(txSeg.toByteArray())
        .writeEncoded(witSeg.toByteArray())
        .writeEncoded(emptyMap)
        .writeEncoded(emptyArray)
        .writeNull()
        .writeNull()
        .toByteArray();
  }

  private static ChainDb open(Path dir) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
  }

  private static void addStored(ChainDb db, long blockNo, long slot, byte[] body) {
    byte[] hash = Blake2b.hash256(body);
    byte[] prev = blockNo == 0 ? new byte[0] : db.tip().orElseThrow().hash();
    db.addBlock(new ChainDb.Block(blockNo, slot, hash, prev, new byte[] {(byte) blockNo}, body));
  }

  /** A demo EB whose only referenced tx is the delegation body (matches the live wire shape). */
  private static DemoLeiosFetch.Block demoEb(byte[] delegationBody) {
    List<DemoLeiosFetch.TxRef> refs =
        List.of(new DemoLeiosFetch.TxRef(Blake2b.hash256(delegationBody), delegationBody.length));
    return new DemoLeiosFetch.Block(refs);
  }

  /**
   * Records the EB tx bodies each 3-arg applyBlock folds — the real EbFoldingBlockSink delegate.
   */
  private static final class RecordingSink implements BlockSink {
    final List<List<byte[]>> foldedEbTxs = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      foldedEbTxs.add(List.of()); // RB-only
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
      foldedEbTxs.add(List.copyOf(endorserBlockTxBodies));
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  @Test
  void demoWirePutTxsPersistsToSidecarAndBootRefoldCredits(@TempDir Path dir) {
    byte[] poolId = filled(28, 0xAA);
    String poolHex = HEX.formatHex(poolId);
    byte[] cred = filled(28, 0x55);
    byte[] delegation = delegationBody(cred, poolId);
    long ebSlot = 100L; // the EB's announce slot == block 0's RB slot (the fold association)

    Path sidecarDir = dir.resolve("eb-txs");
    try (EbTxStore live = new EbTxStore(sidecarDir)) {
      // Wire the durable observer EXACTLY as FullNodeMain does: persist every observed EB (first-
      // writer-wins) at its populate point.
      EbTxSlotObserver persist =
          (slot, ebHash, txs) -> {
            if (!txs.isEmpty() && !live.contains(slot, ebHash)) {
              live.put(slot, ebHash, txs);
            }
          };
      LeiosRelayStore demoStore = new LeiosRelayStore();
      demoStore.setEbTxObserver(persist);

      // THE LIVE POPULATE SEAM: the dedicated EB fetch stores the EB body (BlockOffer) then its tx
      // bodies (BlockTxsOffer) via putEb/putTxs — exactly what LeiosEbFollower.followInto does on
      // the
      // demo wire. Before the fix putTxs did NOT persist, so the sidecar stayed empty here (the
      // failing-first assertion).
      DemoLeiosFetch.Block eb = demoEb(delegation);
      DemoPoint point = new DemoPoint(ebSlot, eb.computeEbHash());
      demoStore.putEb(point, eb); // registers the point (ebOrder) so txsForSlot can resolve it
      demoStore.putTxs(point, List.of(delegation));

      assertTrue(
          live.contains(ebSlot, eb.computeEbHash()),
          "the demo-wire putTxs must persist the EB tx bodies to the sidecar at observe-time"
              + " (#193)");

      // THE LIVE FOLD SEAM (WP7 cert-gated): drive the real EbFoldingBlockSink through an
      // ANNOUNCING RB at the EB's slot and its certifying child — the sink resolves the closure
      // from the demo store (as in production) and folds it at the CERT block via the 3-arg apply.
      EbFoldingBlockSink.ClosureResolver resolver = demoStore::txsFor;
      RecordingSink recorder = new RecordingSink();
      EbFoldingBlockSink fold = new EbFoldingBlockSink(recorder, resolver);
      var announcer =
          com.zw3rk.bean.node.SyntheticLeiosBlocks.v2Block(
              1,
              ebSlot,
              new byte[32],
              com.zw3rk.bean.node.SyntheticLeiosBlocks.announcement(eb.computeEbHash(), 36),
              false,
              null,
              List.of());
      fold.applyBlock(new LedgerPoint(ebSlot, announcer.headerHash()), announcer.block());
      assertEquals(
          List.of(),
          recorder.foldedEbTxs.get(0),
          "the announcing RB applies BODY-ONLY — its EB folds nothing yet (WP7)");
      var certRb =
          com.zw3rk.bean.node.SyntheticLeiosBlocks.v2Block(
              2,
              ebSlot + 11,
              announcer.headerHash(),
              null,
              true,
              com.zw3rk.bean.node.SyntheticLeiosBlocks.wellFormedCertificate(),
              List.of());
      fold.applyBlock(new LedgerPoint(ebSlot + 11, certRb.headerHash()), certRb.block());
      assertEquals(2, recorder.foldedEbTxs.size(), "announcer + cert block applied");
      assertEquals(
          1,
          recorder.foldedEbTxs.get(1).size(),
          "the CERT block resolved + folded the EB's tx body (the cert-gated fold path)");
    }

    // THE RESTART: build the adopted chain (RB registers the pool + funds the delegator; the
    // delegation is EB-only), reopen the sidecar, and boot re-fold EB-aware from the persisted
    // store.
    try (ChainDb db = open(dir.resolve("chain"));
        EbTxStore reopened = new EbTxStore(sidecarDir)) {
      addStored(
          db,
          0,
          90L,
          dijkstraBlock(
              90L,
              filled(32, 0xC0),
              poolRegBody(poolId, filled(32, 0x01)),
              bodyWithOutput(baseAddress(0x55), 100L)));
      // WP7: the sidecar is keyed by the EB's (announce slot, hash) — append the announcing RB at
      // ebSlot announcing exactly that EB, plus its certifying child; the boot re-fold folds the
      // closure at the CERT block (P1: an announcement of some OTHER EB hash resolves nothing).
      byte[] bootEbHash = demoEb(delegation).computeEbHash();
      var bootAnnouncer =
          com.zw3rk.bean.node.SyntheticLeiosBlocks.v2Block(
              1,
              ebSlot,
              db.tip().orElseThrow().hash(),
              com.zw3rk.bean.node.SyntheticLeiosBlocks.announcement(bootEbHash, 36),
              false,
              null,
              List.of());
      db.addBlock(
          new ChainDb.Block(
              1,
              ebSlot,
              bootAnnouncer.headerHash(),
              db.tip().orElseThrow().hash(),
              new byte[] {1},
              bootAnnouncer.block()));
      var bootCert =
          com.zw3rk.bean.node.SyntheticLeiosBlocks.v2Block(
              2,
              200L,
              bootAnnouncer.headerHash(),
              null,
              true,
              com.zw3rk.bean.node.SyntheticLeiosBlocks.wellFormedCertificate(),
              List.of());
      db.addBlock(
          new ChainDb.Block(
              2,
              200L,
              bootCert.headerHash(),
              bootAnnouncer.headerHash(),
              new byte[] {2},
              bootCert.block()));

      assertEquals(1L, reopened.size(), "the EB tx bodies survived the restart");
      LedgerStateTracker tracker = new LedgerStateTracker();
      FromGenesisCertStateReplay.rebuild(db, tracker, reopened::get);

      assertEquals(
          Optional.of(poolHex),
          tracker.ledgerState().delegatedPool(Credential.keyHash(cred)),
          "the boot re-fold rebuilds the EB-carried delegation from the persisted sidecar");
      assertEquals(
          100L,
          tracker.liveDelegatedStake(poolHex),
          "the pool's σ numerator is restored across the restart — capacity is durable");
    }
  }
}
