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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyConsumer;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Round 3 of the rc-2026w47 vote work (owner, 2026-11-22). The diagnostic {@link LeiosFollowMain}
 * relays votes under the same window as the node (it forwarded every vote it received, a storm
 * participant like any node). And bean's own vote, as {@link LeiosVoteCaster} and the producer
 * sign it, always carries the compression flag, so the decoder's new refusal never touches it.
 */
final class Regression_w47_follow_main_window_and_own_vote_flag {

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[0] = 0x6B;
    h[31] = (byte) n;
    return h;
  }

  private static DemoLeiosNotify.Vote vote(int block, int seat) {
    byte[] pool = new byte[28];
    pool[0] = (byte) seat;
    pool[27] = 0x17;
    return new DemoLeiosNotify.Vote(
        hash(block),
        seat,
        BlsVote.signDemoVote(
            BlsVote.demoVoteSecretKeyFromPoolId(pool), LeiosVoteTally.preimage(hash(block))));
  }

  @Test
  @Timeout(30)
  void theFollowerRelaysOnlyVotesForTheNewestEightBlocks(@TempDir Path dir) throws Exception {
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      for (int i = 0; i <= 9; i++) {
        chainDb.addBlock(
            new ChainDb.Block(
                i,
                20L * i,
                hash(i),
                i == 0 ? new byte[0] : hash(i - 1),
                new byte[] {(byte) i},
                new byte[] {(byte) i}));
      }
      LeiosRelayStore store = LeiosFollowMain.relayStoreFor(chainDb);
      DemoLeiosNotifyServer.Source sub = store.notificationSource();
      DemoLeiosNotify.Vote old = vote(1, 0); // newest eight: heights 2..9
      DemoLeiosNotify.Vote live = vote(9, 0);
      store.putVotes(List.of(old, live));
      store.putVotes(List.of(live));
      DemoLeiosNotify.Vote end = vote(9, 1);
      store.putVotes(List.of(end));

      List<DemoLeiosNotify.Vote> served = new ArrayList<>();
      while (!served.contains(end)) {
        if (sub.next() instanceof DemoLeiosNotify.Votes vs) {
          served.addAll(vs.votes());
        }
      }
      assertEquals(List.of(live, end), served);
      assertEquals(1, store.votesNotVotable());
      assertEquals(1, store.votesRelayDuplicates());
    }
  }

  @Test
  void ownVotesCarryTheCompressionFlagAndSurviveTheDecoder() {
    Random random = new Random(0x2536);
    long refusedBefore = DemoLeiosNotify.uncompressedSignaturesRefused();
    for (int i = 0; i < 256; i++) {
      byte[] pool = new byte[28];
      random.nextBytes(pool);
      byte[] rb = new byte[32];
      random.nextBytes(rb);
      LeiosVoteCaster caster =
          new LeiosVoteCaster(BlsVote.demoVoteSecretKeyFromPoolId(pool), i & 0xFFFF);
      DemoLeiosNotify.Vote own = caster.castFor(rb).orElseThrow();
      assertTrue((own.signature()[0] & 0x80) != 0, "vote " + i + " has the compression flag");
      assertTrue(BlsVote.isSignaturePoint(own.signature()), "and is a subgroup point");
      for (WireGeneration wire : new WireGeneration[] {WireGeneration.W36, WireGeneration.W42}) {
        byte[] wireBytes = new DemoLeiosNotify.Votes(List.of(own)).encode(wire);
        DemoLeiosNotify decoded = LeiosNotifyConsumer.reply(wireBytes, wire);
        assertEquals(List.of(own), ((DemoLeiosNotify.Votes) decoded).votes());
      }
    }
    assertEquals(refusedBefore, DemoLeiosNotify.uncompressedSignaturesRefused());
  }
}
