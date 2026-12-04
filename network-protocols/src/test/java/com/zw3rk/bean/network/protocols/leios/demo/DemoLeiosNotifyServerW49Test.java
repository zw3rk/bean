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
package com.zw3rk.bean.network.protocols.leios.demo;

import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.W41_DONE;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.W41_QUIT;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.W41_REQUEST_NEXT;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.readHex;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.sendHex;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The LeiosNotify <b>producer</b> on the rc-2026w49 wire answers a cardano-node's requests.
 *
 * <p>The messages are leiosNotify.cddl at ouroboros-consensus {@code a65b396b} ({@code
 * ouroboros-consensus-cardano/cddl/node-to-node/leiosnotify/leiosNotify.cddl}): {@code msgDone =
 * [0]}, {@code msgQuit = [1]}, {@code msgLeiosNotificationRequestNext = [3]}, {@code msgLeiosVotes
 * = [7, [1*16 vote]]}, {@code vote = [bytes .size 32, uint .size 2, bytes .size 48]}. The server is
 * {@code leiosNotifyServer} ({@code
 * ouroboros-consensus-diffusion/.../Network/NodeToNode/LeiosNotify.hs:191-223}), mux 18 ({@code
 * Network/LeiosNotify.hs:37}).
 *
 * <p>Regression (w49devnet run 20261204-210633): {@link DemoLeiosNotifyServer#serve} switched over
 * W36 and W41/W42 only, so on a W49 link it returned at once. The cardano-node peer sent 1000
 * pipelined {@code RequestNext} and got no reply on the whole connection: no announcement, offer or
 * vote of bean's ever reached it, so none of bean's EBs could be fetched and none of its votes
 * counted.
 */
final class DemoLeiosNotifyServerW49Test {

  private static final long JOIN_MILLIS = 10_000;

  /** A source that hands out what it is given, in order, and parks when empty. */
  private static final class QueueSource implements DemoLeiosNotifyServer.Source {
    final BlockingQueue<DemoLeiosNotify> ready = new LinkedBlockingQueue<>();

    @Override
    public DemoLeiosNotify next() throws InterruptedException {
      return ready.take();
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) W49: RequestNext [3] is answered with the CDDL bytes of a one-vote message")
  void w49RequestNextIsAnswered() throws Exception {
    DemoLeiosNotify.Vote vote = new DemoLeiosNotify.Vote(filled(32, 0xAB), 2, filled(48, 0xCD));
    // [7, [[h'ab…ab', 2, h'cd…cd']]] written by hand from leiosNotify.cddl, not by the encoder.
    String golden =
        "8207" + "81" + "83" + "5820" + "ab".repeat(32) + "02" + "5830" + "cd".repeat(48);
    List<ProtocolViolation> violations = new CopyOnWriteArrayList<>();
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      QueueSource source = new QueueSource();
      source.ready.add(new DemoLeiosNotify.Votes(List.of(vote)));
      DemoLeiosNotifyServer server =
          new DemoLeiosNotifyServer(
              wire.producer(),
              source,
              "cardano-node",
              ProtocolViolationLog.counting(violations::add),
              WireGeneration.W49);
      Thread thread =
          Thread.ofVirtual().name("w49-server-under-test").start(() -> server.serve(() -> true));

      sendHex(wire.consumer(), W41_REQUEST_NEXT);
      assertEquals(golden, readHex(wire.consumer()), "MsgLeiosVotes [7, [vote]] (W49 CDDL)");
      assertFalse(
          thread.join(java.time.Duration.ofMillis(200)), "the server keeps serving the link");

      sendHex(wire.consumer(), W41_QUIT);
      assertEquals(W41_DONE, readHex(wire.consumer()), "MsgDone [0] answers MsgQuit [1]");
      assertTrue(thread.join(java.time.Duration.ofMillis(JOIN_MILLIS)), "serve ends after Done");
      assertEquals(List.of(), violations);
    }
  }

  @Test
  @DisplayName("(-) W49: a vote batch outside 1..16 has no encoding (the server never sends one)")
  void w49VoteBatchBoundsAreEnforcedOnEncode() {
    DemoLeiosNotify.Vote vote = new DemoLeiosNotify.Vote(filled(32, 1), 1, filled(48, 2));
    assertTrue(
        DemoLeiosNotify.MAX_VOTES_W49 == 16, "maxLeiosVotesPerMessage at b7e5a9447 is sixteen");
    List<DemoLeiosNotify.Vote> seventeen = java.util.Collections.nCopies(17, vote);
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class,
        () -> new DemoLeiosNotify.Votes(seventeen).encode(WireGeneration.W49));
    // The W42 wire (magic 164) is unchanged: it still encodes the large batch.
    new DemoLeiosNotify.Votes(seventeen).encode(WireGeneration.W42);
  }
}
