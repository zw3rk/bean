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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.relay.NodeAppLoopbackBind;
import com.zw3rk.bean.node.n2n.PeerEndpoint;
import com.zw3rk.bean.node.sync.FastSyncTestSupport.Chain;
import com.zw3rk.bean.node.sync.FastSyncTestSupport.Peer;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Workstream W4, supervisor finding: the settled catch-up stage keeps to the configured peers. The
 * fetch engine's pool curator used to ask PeerSharing for newcomers every 45 s and fetch from what
 * came back, so a block producer dialled peers its operator never named. The stage's engine now
 * runs with a closed pool; the default engine (from-genesis tools) still refills.
 */
final class Regression_fs_w4_settled_catch_up_closed_pool {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);
  private static final byte[] SNAPSHOT_HASH = SyntheticConwayChain.filled(32, 0xB0);
  private static final int HEIGHT = 20;

  /** A store that keeps the pass alive long enough for the curator to tick, and stores nothing. */
  private static final class SlowStore implements SyncStore {
    final Point resume;
    volatile Consumer<List<String>> relaySink = relays -> {};

    SlowStore(Point resume) {
      this.resume = resume;
    }

    @Override
    public Optional<Point> resumePoint() {
      return Optional.of(resume);
    }

    @Override
    public void applyAndStore(List<byte[]> blocks) {
      try {
        Thread.sleep(1_500);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }

    @Override
    public long storedBlocks() {
      return 0;
    }

    @Override
    public long chainLinkViolations() {
      return 0;
    }

    @Override
    public long witnessViolations() {
      return 0;
    }

    @Override
    public void onPoolRelays(Consumer<List<String>> sink) {
      this.relaySink = sink;
    }
  }

  private static final List<PeerEndpoint> STRANGER = List.of(new PeerEndpoint("127.0.0.1", 1));

  /** Run one pass over one in-process peer; returns {refill calls, pool size after the pass}. */
  private static int[] pass(Path dir, boolean viaStageEngine) throws Exception {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("peer")), 2160)) {
      Chain chain = FastSyncTestSupport.buildChain(db, SNAPSHOT_HASH, ISSUER, HEIGHT, -1);
      try (Peer peer = new Peer(db, chain, false)) {
        SlowStore store = new SlowStore(chain.points().get(0));
        List<FromGenesisSync.Peer> peers =
            List.of(new FromGenesisSync.Peer(NodeAppLoopbackBind.host(), peer.port()));
        FromGenesisSync sync =
            viaStageEngine
                ? new TurboResidueCatchUp(
                        new TurboResidueCatchUp.Config(
                            peers, FastSyncTestSupport.MAGIC, 21600, 5, 1, 4, 1))
                    .newSync(store, peers)
                : new FromGenesisSync(peers, FastSyncTestSupport.MAGIC, 21600, store, 5, 1);
        AtomicInteger refills = new AtomicInteger();
        sync.withPoolRefill(
            50,
            seeds -> {
              refills.incrementAndGet();
              return STRANGER;
            });
        try {
          sync.run(HEIGHT);
        } catch (RuntimeException ended) {
          // the store stores nothing, so the pass may end short; only the pool matters here
        }
        // A harvested ledger relay must not join the fetch set of a closed pool either.
        store.relaySink.accept(List.of("relay.example.com:3001"));
        return new int[] {refills.get(), sync.poolSize()};
      }
    }
  }

  @Test
  @Timeout(120)
  void theStageEngineNeverRefillsAndNeverGrowsItsPool(@TempDir Path dir) throws Exception {
    int[] r = pass(dir, true);
    assertEquals(0, r[0], "no PeerSharing refill in the stage");
    assertEquals(1, r[1], "the fetch set is exactly the pass peers");
  }

  @Test
  @Timeout(120)
  void theDefaultEngineStillRefills(@TempDir Path dir) throws Exception {
    int[] r = pass(dir, false);
    assertTrue(r[0] > 0, "the default engine keeps its PeerSharing refill: " + r[0]);
    assertTrue(r[1] > 1, "and its pool grows: " + r[1]);
  }
}
