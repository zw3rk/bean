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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyWindow;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * LF4 (w41 step 3): the diagnostic follower's LeiosNotify consumer ({@link
 * LeiosFollowMain#consumeNotify}) follows the rc-2026w41 discipline when it is given {@link
 * WireGeneration#W41}: {@code MsgDone} without our {@code MsgQuit} is refused, and stopping sends
 * {@code MsgQuit} and awaits {@code MsgDone}. Rule: ouroboros-consensus {@code 5cc95f4c}, {@code
 * ouroboros-consensus/src/ouroboros-consensus/LeiosDemoOnlyTestNotify.hs:206-211} (the three
 * messages), {@code :362-396} (no {@code StBusy} decoding of {@code MsgDone}), {@code :466-470}
 * ({@code MsgQuit}, then await {@code MsgDone}). Under W36 ({@code cbd10033}) the producer's {@code
 * Done [5]} still ends the loop. The cardano-ledger trees the remediation pins carry no Leios
 * mini-protocol.
 */
final class LeiosFollowMainNotifyW41Test {

  private static final HexFormat HEX = HexFormat.of();
  private static final long READ_NANOS = TimeUnit.SECONDS.toNanos(10);

  /** Run {@code test} with a connected (consumer, producer) mux-18 pair over loopback TCP. */
  private static void withPair(PairTest test) throws Exception {
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        Socket clientSocket = new Socket(listener.getInetAddress(), listener.getLocalPort());
        Socket serverSocket = listener.accept();
        Mux client =
            new Mux(
                new StreamBearer(clientSocket.getInputStream(), clientSocket.getOutputStream()));
        Mux server =
            new Mux(
                new StreamBearer(serverSocket.getInputStream(), serverSocket.getOutputStream()))) {
      client.start();
      server.start();
      test.run(
          client.channel(DemoLeiosNotify.MINI_PROTOCOL_ID),
          server.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID));
    }
  }

  @FunctionalInterface
  private interface PairTest {
    void run(MuxChannel consumer, MuxChannel producer) throws Exception;
  }

  /** Script the producer side on its own thread. */
  private static void producer(MuxChannel producer, Consumer<MuxChannel> script) {
    Thread.ofVirtual().start(() -> script.accept(producer));
  }

  private static String read(MuxChannel channel) {
    return HEX.formatHex(channel.receiveItem(READ_NANOS));
  }

  private static void consume(MuxChannel notify, WireGeneration wire, AtomicBoolean running) {
    LeiosFollowMain.consumeNotify(
        notify,
        wire,
        running,
        new LinkedBlockingQueue<>(),
        new ConcurrentHashMap<>(),
        LeiosVoteVerifier.of(List.of()),
        new LeiosRelayStore());
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) W41: a MsgDone [0] without our MsgQuit is refused")
  void w41DoneWithoutQuitIsRefused() throws Exception {
    withPair(
        (consumer, producer) -> {
          producer(
              producer,
              p -> {
                read(p);
                p.send(HEX.parseHex("8100"));
              });
          assertThrows(
              ProtocolException.class,
              () -> consume(consumer, WireGeneration.W41, new AtomicBoolean(true)));
        });
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) W41: stopping sends MsgQuit [1] and returns on MsgDone [0]")
  void w41StopQuits() throws Exception {
    byte[] rb = new byte[32];
    byte[] sig = new byte[48];
    sig[0] = (byte) 0x80; // the vote decoder requires the compressed-G1 flag
    DemoLeiosNotify.Votes votes =
        new DemoLeiosNotify.Votes(List.of(new DemoLeiosNotify.Vote(rb, 1, sig)));
    AtomicBoolean running = new AtomicBoolean(true);
    List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
    // The one-request sequence: pin depth 1 (the default window sends 64 requests first); the
    // pipelined quit is the next test.
    String before = System.getProperty(LeiosNotifyWindow.DEPTH_PROPERTY);
    System.setProperty(LeiosNotifyWindow.DEPTH_PROPERTY, "1");
    try {
      withPair(
          (consumer, producer) -> {
            producer(
                producer,
                p -> {
                  seen.add(read(p)); // RequestNext [3]
                  running.set(false); // the consumer stops after this reply
                  p.send(votes.encode(WireGeneration.W41));
                  seen.add(read(p)); // MsgQuit [1]
                  p.send(HEX.parseHex("8100"));
                });
            consume(consumer, WireGeneration.W41, running);
          });
    } finally {
      if (before == null) {
        System.clearProperty(LeiosNotifyWindow.DEPTH_PROPERTY);
      } else {
        System.setProperty(LeiosNotifyWindow.DEPTH_PROPERTY, before);
      }
    }
    assertEquals(List.of("8103", "8101"), seen);
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) W41 pipelined: stopping quits with the window and reads every owed reply")
  void w41PipelinedStopQuitsWithTheWindow() throws Exception {
    int depth = 8;
    String before = System.getProperty(LeiosNotifyWindow.DEPTH_PROPERTY);
    System.setProperty(LeiosNotifyWindow.DEPTH_PROPERTY, Integer.toString(depth));
    byte[] rb = new byte[32];
    byte[] sig = new byte[48];
    sig[0] = (byte) 0x80; // the vote decoder requires the compressed-G1 flag
    DemoLeiosNotify.Votes votes =
        new DemoLeiosNotify.Votes(List.of(new DemoLeiosNotify.Vote(rb, 1, sig)));
    AtomicBoolean running = new AtomicBoolean(true);
    List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
    try {
      withPair(
          (consumer, producer) -> {
            producer(
                producer,
                p -> {
                  for (int i = 0; i < depth; i++) {
                    seen.add(read(p)); // the whole window: RequestNext [3] x depth
                  }
                  running.set(false); // the consumer stops after this reply
                  p.send(votes.encode(WireGeneration.W41));
                  seen.add(read(p)); // MsgQuit [1]: no refill first
                  for (int i = 0; i < depth - 1; i++) {
                    p.send(HEX.parseHex("8102")); // MsgCanceled for each owed request
                  }
                  p.send(HEX.parseHex("8100")); // MsgDone
                });
            // A quit that did not read the owed replies would take a MsgCanceled for its MsgDone
            // and throw ProtocolException here.
            consume(consumer, WireGeneration.W41, running);
          });
    } finally {
      if (before == null) {
        System.clearProperty(LeiosNotifyWindow.DEPTH_PROPERTY);
      } else {
        System.setProperty(LeiosNotifyWindow.DEPTH_PROPERTY, before);
      }
    }
    List<String> expected = new java.util.ArrayList<>();
    for (int i = 0; i < depth; i++) {
      expected.add("8103");
    }
    expected.add("8101");
    assertEquals(expected, seen);
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(=) W36: the producer's Done [5] still ends the loop")
  void w36DoneStillEnds() throws Exception {
    withPair(
        (consumer, producer) -> {
          producer(
              producer,
              p -> {
                read(p);
                p.send(HEX.parseHex("8105"));
              });
          consume(consumer, WireGeneration.W36, new AtomicBoolean(true));
        });
  }
}
