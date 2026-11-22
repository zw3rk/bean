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

import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.HEX;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.W36_DONE;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.W36_REQUEST_NEXT;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.W41_CANCELED;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.W41_DONE;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.W41_QUIT;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.W41_REQUEST_NEXT;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.readHex;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.sendHex;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.handshake.Handshake;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * LF4 (w41 step 3): the four LeiosNotify consumer loops follow the rc-2026w41 discipline when their
 * caller passes {@link WireGeneration#W41}, and stay as they are under {@link WireGeneration#W36}.
 *
 * <p>The rule (ouroboros-consensus {@code 5cc95f4c}, {@code
 * ouroboros-consensus/src/ouroboros-consensus/LeiosDemoOnlyTestNotify.hs}): a consumer ends with
 * {@code MsgQuit} and awaits {@code MsgDone} ({@code leiosNotifyClientPeer}, {@code :466-470});
 * {@code MsgDone} without its {@code MsgQuit} has no {@code StBusy} decoding ({@code :362-396}),
 * and {@code MsgCanceled} before it is {@code LeiosNotifyUnexpectedMsgCancel} ({@code
 * ouroboros-consensus-diffusion/.../Ouroboros/Consensus/Network/NodeToNode.hs:764}). The w36 line
 * ({@code cbd10033}) has neither message; there a producer-sent {@code Done [5]} keeps ending
 * bean's loops, as it always has.
 */
final class LeiosNotifyW41SitesTest {

  private static final LeiosClosureSource PEER = new LeiosClosureSource("peer.example", 3001, 164);

  private static DemoLeiosNotify.Vote vote(int seed) {
    byte[] rb = new byte[32];
    byte[] sig = new byte[48];
    java.util.Arrays.fill(rb, (byte) seed);
    java.util.Arrays.fill(sig, (byte) (seed + 1));
    sig[0] |= (byte) 0x80; // the vote decoder requires the compressed-G1 flag
    return new DemoLeiosNotify.Vote(rb, seed, sig);
  }

  private static String w41Votes(int seed) {
    return HEX.formatHex(new DemoLeiosNotify.Votes(List.of(vote(seed))).encode(WireGeneration.W41));
  }

  // ---------------------------------------------------------------------------------------------
  // LeiosVoteCarry.drain
  // ---------------------------------------------------------------------------------------------

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) LeiosVoteCarry under W41 ends with MsgQuit and returns on MsgDone")
  void voteCarryQuitsWhenStopped() throws Exception {
    // The one-request sequence (RequestNext, Votes, Quit, Done): pin depth 1, since the default
    // window sends 64 requests first. The next test pins the carry's pipelined quit.
    String before = System.getProperty(LeiosNotifyWindow.DEPTH_PROPERTY);
    System.setProperty(LeiosNotifyWindow.DEPTH_PROPERTY, "1");
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      AtomicBoolean running = new AtomicBoolean(true);
      List<DemoLeiosNotify.Vote> carried = new CopyOnWriteArrayList<>();
      Thread consumer =
          Thread.ofVirtual()
              .start(
                  () ->
                      LeiosVoteCarry.drain(
                          wire.consumer(),
                          votes -> {
                            carried.addAll(votes);
                            running.set(false); // stop after the first batch
                            return votes.size();
                          },
                          running::get,
                          WireGeneration.W41));

      assertEquals(W41_REQUEST_NEXT, readHex(wire.producer()));
      sendHex(wire.producer(), w41Votes(4));
      assertEquals(W41_QUIT, readHex(wire.producer()), "stopping sends MsgQuit");
      sendHex(wire.producer(), W41_DONE);

      assertTrue(consumer.join(Duration.ofSeconds(10)), "MsgDone ends the drain");
      assertEquals(List.of(vote(4)), carried);
    } finally {
      if (before == null) {
        System.clearProperty(LeiosNotifyWindow.DEPTH_PROPERTY);
      } else {
        System.setProperty(LeiosNotifyWindow.DEPTH_PROPERTY, before);
      }
    }
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) LeiosVoteCarry under W41 pipelined: quits with the window, reads owed replies")
  void voteCarryPipelinedQuitReadsEveryOwedReply() throws Exception {
    int depth = 8;
    String before = System.getProperty(LeiosNotifyWindow.DEPTH_PROPERTY);
    System.setProperty(LeiosNotifyWindow.DEPTH_PROPERTY, Integer.toString(depth));
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      AtomicBoolean running = new AtomicBoolean(true);
      List<DemoLeiosNotify.Vote> carried = new CopyOnWriteArrayList<>();
      Thread consumer =
          Thread.ofVirtual()
              .start(
                  () ->
                      LeiosVoteCarry.drain(
                          wire.consumer(),
                          votes -> {
                            carried.addAll(votes);
                            running.set(false); // stop after the first batch
                            return votes.size();
                          },
                          running::get,
                          WireGeneration.W41));

      for (int i = 0; i < depth; i++) {
        assertEquals(W41_REQUEST_NEXT, readHex(wire.producer()), "request " + (i + 1));
      }
      sendHex(wire.producer(), w41Votes(4));
      assertEquals(W41_QUIT, readHex(wire.producer()), "stopping quits without a refill");
      for (int i = 1; i < depth; i++) {
        sendHex(wire.producer(), W41_CANCELED); // one per request still owed
      }
      sendHex(wire.producer(), W41_DONE);

      assertTrue(consumer.join(Duration.ofSeconds(10)), "MsgDone after the owed replies ends it");
      assertEquals(List.of(vote(4)), carried);
    } finally {
      if (before == null) {
        System.clearProperty(LeiosNotifyWindow.DEPTH_PROPERTY);
      } else {
        System.setProperty(LeiosNotifyWindow.DEPTH_PROPERTY, before);
      }
    }
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) LeiosVoteCarry under W41 refuses a MsgCanceled before its MsgQuit")
  void voteCarryRefusesEarlyCanceled() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      Thread.ofVirtual()
          .start(
              () -> {
                readHex(wire.producer());
                sendHex(wire.producer(), W41_CANCELED);
              });
      assertThrows(
          ProtocolException.class,
          () -> LeiosVoteCarry.drain(wire.consumer(), List::size, () -> true, WireGeneration.W41));
    }
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) bean to bean under W41: the carry quits and the producer ends cleanly")
  void voteCarryAgainstTheW41Server() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      List<ProtocolViolation> violations = new CopyOnWriteArrayList<>();
      AtomicInteger served = new AtomicInteger();
      DemoLeiosNotifyServer.Source source =
          () -> {
            if (served.getAndIncrement() == 0) {
              return new DemoLeiosNotify.Votes(List.of(vote(6)));
            }
            Thread.sleep(Long.MAX_VALUE); // nothing more to announce
            throw new AssertionError("unreachable");
          };
      DemoLeiosNotifyServer server =
          new DemoLeiosNotifyServer(
              wire.producer(),
              source,
              "carry-peer",
              ProtocolViolationLog.counting(violations::add),
              WireGeneration.W41);
      Thread producer = Thread.ofVirtual().start(() -> server.serve(() -> true));

      AtomicBoolean running = new AtomicBoolean(true);
      List<DemoLeiosNotify.Vote> carried = new ArrayList<>();
      LeiosVoteCarry.drain(
          wire.consumer(),
          votes -> {
            carried.addAll(votes);
            running.set(false);
            return votes.size();
          },
          running::get,
          WireGeneration.W41);

      assertEquals(List.of(vote(6)), carried);
      assertTrue(producer.join(Duration.ofSeconds(10)), "the producer ended on MsgQuit");
      assertEquals(List.of(), violations, "a clean W41 termination, no violation either side");
    }
  }

  // ---------------------------------------------------------------------------------------------
  // LeiosOfferIntake.drain / run
  // ---------------------------------------------------------------------------------------------

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) LeiosOfferIntake.drain under W41 refuses a MsgDone without its MsgQuit")
  void offerIntakeRefusesDoneWithoutQuit() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      Thread.ofVirtual()
          .start(
              () -> {
                readHex(wire.producer());
                sendHex(wire.producer(), W41_DONE);
              });
      assertThrows(
          ProtocolException.class,
          () ->
              LeiosOfferIntake.drain(
                  wire.consumer(),
                  PEER,
                  new LeiosRelayStore(),
                  new LeiosOfferBook(),
                  LeiosVoteDedupGate.DISABLED,
                  4,
                  null,
                  LeiosVoteTrace.Hop.OFF,
                  WireGeneration.W41));
    }
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(=) LeiosOfferIntake.drain under W36 still returns on the producer's Done [5]")
  void offerIntakeW36DoneStillEndsTheBatch() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      Thread.ofVirtual()
          .start(
              () -> {
                readHex(wire.producer());
                sendHex(wire.producer(), W36_DONE);
              });
      LeiosOfferIntake.Stats stats =
          LeiosOfferIntake.drain(
              wire.consumer(),
              PEER,
              new LeiosRelayStore(),
              new LeiosOfferBook(),
              LeiosVoteDedupGate.DISABLED,
              4,
              null);
      assertEquals(new LeiosOfferIntake.Stats(0, 0, 0, 0), stats);
    }
  }

  /**
   * The producer peer accepts the intake's dial, completes the handshake, answers KeepAlive, and
   * scripts mux 18 raw: it asks the intake to stop at the first message, answers each W41 {@code
   * RequestNext} of the intake's last batch with a vote batch, and records whether a {@code
   * MsgQuit} arrived (answering it with {@code MsgDone}).
   */
  @Test
  @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) LeiosOfferIntake.run under W41 ends the protocol with MsgQuit → MsgDone")
  void offerIntakeRunQuitsWhenStopped() throws Exception {
    AtomicBoolean running = new AtomicBoolean(true);
    AtomicInteger requests = new AtomicInteger();
    AtomicBoolean quitAnswered = new AtomicBoolean();
    List<String> unexpected = new CopyOnWriteArrayList<>();
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      Thread producer =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try (Socket socket = listener.accept();
                        Mux mux =
                            new Mux(
                                new StreamBearer(
                                    socket.getInputStream(), socket.getOutputStream()))) {
                      mux.start();
                      MuxChannel hs = mux.responderChannel(MiniProtocolId.HANDSHAKE);
                      HandshakeServer.decide(
                          hs,
                          HandshakeServer.receiveProposal(
                              hs, HandshakeServer.DEFAULT_PROPOSAL_TIMEOUT_NANOS),
                          PEER.magic(),
                          Handshake.MIN_VERSION,
                          HandshakeClient.MAX_VERSION,
                          0);
                      Thread.ofVirtual()
                          .start(
                              () ->
                                  new KeepAliveServer(
                                          mux.responderChannel(MiniProtocolId.KEEP_ALIVE))
                                      .run());
                      MuxChannel notify = mux.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID);
                      while (true) {
                        String item = readHex(notify);
                        running.set(false); // the intake finishes its batch, then stops
                        if (item.equals(W41_REQUEST_NEXT)) {
                          requests.incrementAndGet();
                          sendHex(notify, w41Votes(8));
                        } else if (item.equals(W41_QUIT)) {
                          sendHex(notify, W41_DONE);
                          quitAnswered.set(true);
                          // Hold the bearer until the intake closes it.
                          notify.receiveItem(LeiosNotifyLoopback.READ_TIMEOUT_NANOS);
                          return;
                        } else {
                          unexpected.add(item);
                          return;
                        }
                      }
                    } catch (Exception connectionEnded) {
                      // the intake closed the bearer after MsgDone, or the test failed
                    }
                  });

      LeiosOfferIntake.run(
          new LeiosClosureSource("127.0.0.1", listener.getLocalPort(), PEER.magic()),
          new LeiosRelayStore(),
          new LeiosOfferBook(),
          new LeiosVoteDedupGate(LeiosVoteDedupGate.DEFAULT_CAPACITY),
          running::get,
          new LeiosOfferIntake.Tuning(60_000, 50),
          LeiosVoteTrace.Hop.OFF,
          WireGeneration.W41);

      assertTrue(producer.join(Duration.ofSeconds(20)));
      assertEquals(List.of(), unexpected);
      assertTrue(quitAnswered.get(), "the stopped intake sent MsgQuit before closing");
      assertTrue(requests.get() >= 1);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // LeiosEbFollower.followInto
  // ---------------------------------------------------------------------------------------------

  private static LeiosEbFollower.Stats followW41(LeiosNotifyLoopback wire, LeiosRelayStore store) {
    return LeiosEbFollower.followInto(
        wire.consumer(),
        wire.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
        store,
        2,
        LeiosNotifyLoopback.READ_TIMEOUT_NANOS,
        null,
        null,
        LeiosVoteDedupGate.DISABLED,
        LeiosVoteTrace.Hop.OFF,
        WireGeneration.W41);
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) LeiosEbFollower.followInto under W41 refuses MsgDone and early MsgCanceled")
  void followerRefusesDoneAndEarlyCanceled() throws Exception {
    for (String reply : List.of(W41_DONE, W41_CANCELED)) {
      try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
        Thread.ofVirtual()
            .start(
                () -> {
                  readHex(wire.producer());
                  sendHex(wire.producer(), reply);
                });
        assertThrows(ProtocolException.class, () -> followW41(wire, new LeiosRelayStore()), reply);
      }
    }
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) LeiosEbFollower.followInto under W41 reads votes on the W41 table")
  void followerReadsW41Votes() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      Thread.ofVirtual()
          .start(
              () -> {
                for (int i = 0; i < 2; i++) {
                  assertEquals(W41_REQUEST_NEXT, readHex(wire.producer()));
                  sendHex(wire.producer(), w41Votes(10 + i));
                }
              });
      LeiosEbFollower.Stats stats = followW41(wire, new LeiosRelayStore());
      assertEquals(2, stats.votesStored());
    }
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(=) LeiosEbFollower.followInto under W36 still returns on the producer's Done [5]")
  void followerW36DoneStillEndsTheBatch() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      Thread.ofVirtual()
          .start(
              () -> {
                assertEquals(W36_REQUEST_NEXT, readHex(wire.producer()));
                sendHex(wire.producer(), W36_DONE);
              });
      LeiosEbFollower.Stats stats =
          LeiosEbFollower.followInto(
              wire.consumer(),
              wire.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
              new LeiosRelayStore(),
              2);
      assertEquals(0, stats.votesStored());
    }
  }
}
