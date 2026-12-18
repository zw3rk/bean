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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.node.leios.EbTxClosureCheck;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import com.zw3rk.bean.node.leios.LeiosRestartReemit;
import com.zw3rk.bean.node.leios.LeiosTestStake;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.EbTxStore;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * BF-6 follow-up / LEIOS-W51 N7 replay 2: the chain store lost its volatile suffix on a hard kill
 * ({@code chain-store tip (slot —)}, startup scan {@code scanned=0}) while the closure store
 * survived; the seeded RB then came back through the follow and bean still cast no vote, because
 * the vote gate asks only the in-memory closure sources.
 *
 * <p>Here the restarted session opens an EMPTY chain store over the surviving {@code EbTxStore},
 * and the RB is re-delivered through the real adoption observer ({@link
 * LeiosAnnouncementBlockSink}). With the lazy lookup installed (the boot wiring), the stored
 * closure is deposited and all live gates decide; without it ({@link
 * #withoutTheLazyLookupTheReDeliveredRbIsNotVoted}, the state before this fix) the round is lost.
 */
final class Regression_bf6_lazy_reemit_after_chain_store_loss {

  // lHdr=2 ⇒ the vote window opens at announce+6; lVote=20 ⇒ it closes at announce+26.
  private static final LeiosParams PARAMS =
      new LeiosParams(2, 20, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static final long ANNOUNCE = 100;
  private static final long WINDOW_OPEN = ANNOUNCE + 6;
  private static final long DEADLINE = ANNOUNCE + 26;

  private static final List<byte[]> BODIES =
      List.of(new byte[] {(byte) 0x82, 0x01, 0x02}, new byte[] {0x43, 0x0a, 0x0b, 0x0c});
  private static final byte[] EB = EbTxClosureCheck.ebHashOf(BODIES);
  private static final DemoPoint POINT = new DemoPoint(ANNOUNCE, EB);

  @TempDir Path dir;

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  private static LeiosProducerService voter() {
    byte[] pool = filled(28, 0x71);
    return LeiosProducerService.build(
            0,
            LeiosTestStake.DEVNET_EPOCHS,
            LeiosTestStake.keyed(List.of(new PoolStake(pool, 100))),
            LeiosTestStake.operators(List.of(pool)),
            List.of(pool),
            PARAMS,
            new Mempool(new HashMap<>(), null, -1, 1 << 20),
            new LeiosProducerStore())
        .orElseThrow();
  }

  /** One block as the network re-delivers it. */
  private record Delivered(long blockNo, long slot, byte[] hash, byte[] prev, byte[] block) {}

  /** The network's chain: a plain block at slot 10, then the RB at ANNOUNCE announcing EB. */
  private static List<Delivered> networkChain() {
    List<Delivered> out = new ArrayList<>();
    byte[] prev = filled(32, 0);
    long[] slots = {10, ANNOUNCE};
    for (int i = 0; i < slots.length; i++) {
      byte[] announce = i == 1 ? SyntheticLeiosBlocks.announcement(EB, 7) : null;
      SyntheticLeiosBlocks.Built b =
          SyntheticLeiosBlocks.v2Block(i, slots[i], prev, announce, false, null, List.of());
      out.add(new Delivered(i, slots[i], b.headerHash(), prev, b.block()));
      prev = b.headerHash();
    }
    return out;
  }

  private static byte[] rbHash() {
    return networkChain().get(1).hash();
  }

  private ChainDb emptyChain(String name) {
    return new ChainDb(new ImmutableDb(dir.resolve(name)), 1);
  }

  private EbTxStore openStore() {
    EbTxStore store = new EbTxStore(dir.resolve("eb-txs"));
    EbTxClosureCheck.attach(store); // as StorageStage does (default MONITOR)
    return store;
  }

  private static int votesCast(LeiosProducerService svc) {
    String status = svc.status();
    int from = status.indexOf("votes cast=") + "votes cast=".length();
    int to = from;
    while (to < status.length() && Character.isDigit(status.charAt(to))) {
      to++;
    }
    return Integer.parseInt(status.substring(from, to));
  }

  /** The pre-kill session: a live acquisition persisted by the real observer wiring. */
  private void preKillSession() {
    try (EbTxStore store = openStore()) {
      LeiosProducerService svc = voter();
      LeiosRelayStore demo = svc.enableDemoWire();
      LeiosBootWiring.wireEbTxObservers(store, null, demo, svc);
      svc.onRbAnnouncement(rbHash(), ANNOUNCE, EB);
      demo.putTxs(POINT, BODIES);
      assertTrue(store.contains(ANNOUNCE, EB), "the live acquisition was persisted");
    }
  }

  /** The restarted session over an EMPTY chain store and the surviving closure store. */
  private static LeiosProducerService restarted(ChainDb chain, EbTxStore store, boolean lazy) {
    LeiosProducerService svc = voter();
    svc.enableDemoWire();
    svc.setSelectedTipSupplier(() -> chain.tip().map(ImmutableDb.StoredBlock::hash));
    svc.setStoredAcquisitionSource(new LeiosStoredAcquisitions(chain, store));
    if (lazy) {
      svc.setStoredClosureLookup(LeiosStoredAcquisitions.lookup(store));
    }
    return svc;
  }

  /** The follow re-adopts the network's chain: the real observer, then the chain store append. */
  private static void redeliver(LeiosProducerService svc, ChainDb chain) {
    BlockSink sink =
        new LeiosAnnouncementBlockSink(
            new BlockSink() {
              @Override
              public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

              @Override
              public void rollbackTo(LedgerPoint point) {}
            },
            () -> svc);
    for (Delivered d : networkChain()) {
      sink.applyBlock(new LedgerPoint(d.slot(), d.hash()), d.block());
      chain.addBlock(
          new ChainDb.Block(
              d.blockNo(), d.slot(), d.hash(), d.prev(), new byte[] {(byte) 0x80}, d.block()));
    }
  }

  @Test
  void withoutTheLazyLookupTheReDeliveredRbIsNotVoted() {
    preKillSession();
    try (ChainDb chain = emptyChain("lost-a");
        EbTxStore store = openStore()) {
      LeiosProducerService svc = restarted(chain, store, false);
      svc.onVoteTick(ANNOUNCE + 4); // the startup scan: the chain store is empty
      assertEquals(0, svc.restartReemit().reemitted(), svc.restartReemit().status());
      redeliver(svc, chain);
      svc.onVoteTick(ANNOUNCE + 10);
      svc.onVoteTick(ANNOUNCE + 11);
      assertEquals(1, svc.rbAnnouncementsObserved(), "the RB came back through the follow");
      assertEquals(0, votesCast(svc), "before the fix: the stored closure is never consulted");
    }
  }

  @Test
  void aReDeliveredRbIsVotedFromTheSurvivingClosureStore() {
    preKillSession();
    try (ChainDb chain = emptyChain("lost-b");
        EbTxStore store = openStore()) {
      LeiosProducerService svc = restarted(chain, store, true);
      svc.onVoteTick(ANNOUNCE + 4); // startup scan over the empty chain: scanned=0
      assertEquals(0, svc.restartReemit().reemitted());
      redeliver(svc, chain);
      assertEquals(1, svc.restartReemit().lazyReemitted(), svc.restartReemit().status());
      svc.onVoteTick(WINDOW_OPEN);
      svc.onVoteTick(WINDOW_OPEN + 1);
      svc.onVoteTick(WINDOW_OPEN + 2);
      assertEquals(1, votesCast(svc), "exactly one vote: " + svc.status());
    }
  }

  @Test
  void aRbReDeliveredBeforeTheFirstPulseIsVotedByTheGateFallback() {
    preKillSession();
    try (ChainDb chain = emptyChain("lost-c");
        EbTxStore store = openStore()) {
      LeiosProducerService svc = restarted(chain, store, true);
      // The startup scan saw the store before the follow refilled it: it finds nothing.
      svc.setStoredAcquisitionSource(stillOpen -> List.of());
      redeliver(svc, chain); // no pulse yet: no freshness clock, the registration reads nothing
      assertEquals(0, svc.restartReemit().lazyReemitted());
      svc.onVoteTick(WINDOW_OPEN); // the in-window gate asks the store itself
      svc.onVoteTick(WINDOW_OPEN + 1);
      assertEquals(1, svc.restartReemit().lazyReemitted(), svc.restartReemit().status());
      assertEquals(1, votesCast(svc), "exactly one vote: " + svc.status());
    }
  }

  @Test
  void aTamperedSurvivingClosureIsNeverVoted() {
    try (EbTxStore store = openStore()) {
      store.put(ANNOUNCE, EB, List.of(new byte[] {(byte) 0x83, 0x01, 0x02}, BODIES.get(1)));
    }
    try (ChainDb chain = emptyChain("lost-d");
        EbTxStore store = openStore()) {
      LeiosProducerService svc = restarted(chain, store, true);
      svc.onVoteTick(ANNOUNCE + 4);
      redeliver(svc, chain);
      svc.onVoteTick(WINDOW_OPEN);
      svc.onVoteTick(WINDOW_OPEN + 1);
      LeiosRestartReemit reemit = svc.restartReemit();
      assertTrue(reemit.lazyRehashRefused() >= 1, reemit.status());
      assertEquals(0, reemit.lazyReemitted(), reemit.status());
      assertEquals(0, votesCast(svc), "no vote on a closure that fails the re-hash");
    }
  }

  @Test
  void aRbReDeliveredAfterTheWindowClosedIsNeverVoted() {
    preKillSession();
    try (ChainDb chain = emptyChain("lost-e");
        EbTxStore store = openStore()) {
      LeiosProducerService svc = restarted(chain, store, true);
      svc.onVoteTick(DEADLINE + 1);
      redeliver(svc, chain);
      svc.onVoteTick(DEADLINE + 2);
      svc.onVoteTick(DEADLINE + 3);
      assertEquals(0, svc.restartReemit().lazyReemitted(), svc.restartReemit().status());
      assertEquals(0, votesCast(svc));
    }
  }

  @Test
  void theLazyPathIsIdempotentWithTheStartupPass() {
    preKillSession();
    try (ChainDb chain = emptyChain("kept");
        ChainDb peer = emptyChain("again");
        EbTxStore store = openStore()) {
      redeliver(voter(), chain); // the chain store KEPT the RB this time
      LeiosProducerService svc = restarted(chain, store, true);
      svc.onVoteTick(ANNOUNCE + 4); // the startup pass deposits and registers
      assertEquals(1, svc.restartReemit().reemitted(), svc.restartReemit().status());
      redeliver(svc, peer); // a peer re-delivers the same RB
      svc.onVoteTick(WINDOW_OPEN);
      svc.onVoteTick(WINDOW_OPEN + 1);
      assertEquals(0, svc.restartReemit().lazyReemitted(), svc.restartReemit().status());
      assertEquals(1, svc.rbAnnouncementsObserved());
      assertEquals(1, votesCast(svc), "one vote per (RB, seat): " + svc.status());
    }
  }
}
