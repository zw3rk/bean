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

import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * rc-2026w47 (ouroboros-consensus #2534) as ProductionStage wires it: the demo store relays a
 * peer's vote only while its announcing RB is among the newest 8 blocks of the ChainDb's current
 * chain, once, and the tally observer still receives every vote. Before the fix the store relayed
 * every deposit, whatever the point.
 */
final class Regression_w47_production_relays_votes_only_in_window {

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[0] = 0x5A;
    h[31] = (byte) n;
    return h;
  }

  private static ChainDb.Block block(int n) {
    return new ChainDb.Block(
        n,
        20L * n,
        hash(n),
        n == 0 ? new byte[0] : hash(n - 1),
        new byte[] {(byte) n},
        new byte[] {(byte) n});
  }

  private static DemoLeiosNotify.Vote vote(int block, int seat) {
    byte[] sig = new byte[48];
    sig[0] = (byte) 0x80;
    sig[47] = (byte) seat;
    sig[46] = (byte) block;
    return new DemoLeiosNotify.Vote(hash(block), seat, sig);
  }

  @Test
  @Timeout(30)
  void onlyVotesForTheNewestEightBlocksAreRelayed(@TempDir Path dir) throws Exception {
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      for (int i = 0; i <= 11; i++) {
        chainDb.addBlock(block(i)); // newest eight: heights 4..11
      }
      LeiosRelayStore store = new LeiosRelayStore();
      ProductionStage.relayVotesInWindow(store, chainDb);
      List<DemoLeiosNotify.Vote> observed = new CopyOnWriteArrayList<>();
      store.setVoteObserver(observed::addAll);
      DemoLeiosNotifyServer.Source sub = store.notificationSource();

      DemoLeiosNotify.Vote old = vote(3, 0);
      DemoLeiosNotify.Vote oldest = vote(4, 0);
      DemoLeiosNotify.Vote tip = vote(11, 0);
      store.putVotes(List.of(old, oldest, tip));
      store.putVotes(List.of(tip)); // a repeat while votable
      chainDb.addBlock(block(12)); // height 4 leaves the window
      store.putVotes(List.of(vote(4, 1)));
      DemoLeiosNotify.Vote end = vote(12, 0);
      store.putVotes(List.of(end));

      List<DemoLeiosNotify.Vote> served = new ArrayList<>();
      while (!served.contains(end)) {
        if (sub.next() instanceof DemoLeiosNotify.Votes vs) {
          served.addAll(vs.votes());
        }
      }
      assertEquals(List.of(oldest, tip, end), served);
      assertEquals(6, observed.size(), "the tally observer sees every deposited vote");
      assertEquals(2, store.votesNotVotable(), "height 3, then height 4 after it aged out");
      assertEquals(1, store.votesRelayDuplicates());
    }
  }
}
