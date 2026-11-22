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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * LF4 (w41 step 3): the LeiosNotify <b>consumer</b>'s message discipline per wire generation
 * ({@link LeiosNotifyConsumer}).
 *
 * <p>The rule, ouroboros-consensus {@code 5cc95f4c}, {@code
 * ouroboros-consensus/src/ouroboros-consensus/LeiosDemoOnlyTestNotify.hs}: a reply to {@code
 * MsgLeiosNotificationRequestNext} is a {@code StBusy} message, and {@code MsgCanceled} is one only
 * after the client's {@code MsgQuit} ({@code leiosNotifyClientPeerPipelined}'s invariant, {@code
 * :534-535}); the node's client throws {@code LeiosNotifyUnexpectedMsgCancel} on an earlier one
 * ({@code ouroboros-consensus-diffusion/.../Ouroboros/Consensus/Network/NodeToNode.hs:764}). {@code
 * MsgDone} exists only as {@code StQuit → StDone} ({@code :206-207}); the decoder has no {@code
 * (SingBusy, 1, 0)} case ({@code :362-396}). To end, the client sends {@code MsgQuit}, collects the
 * replies still outstanding (any of which may be {@code MsgCanceled}; {@code drainThePipe}, {@code
 * :626-635}) and awaits {@code MsgDone} within {@code longWait} = 60 s ({@code
 * timeLimitsLeiosNotify}, {@code :249-255}; ouroboros-network {@code 96ee6e0e} {@code
 * ouroboros-network/api/lib/Ouroboros/Network/Protocol/Limits.hs:139-140}). W36 ({@code cbd10033})
 * has no {@code MsgQuit}/{@code MsgCanceled}, and bean's W36 consumers stay as they are. The
 * cardano-ledger trees the remediation pins carry no Leios mini-protocol.
 */
final class LeiosNotifyConsumerW41Test {

  /**
   * The quit side runs on a thread of its own: on a 2-vCPU runner the common pool has one worker,
   * and a task another test left blocked on it would keep {@code quit} from ever starting.
   */
  private static final Executor OWN_THREAD = task -> Thread.ofVirtual().start(task);

  private static DemoLeiosNotify.Votes votes(int seed) {
    byte[] rb = new byte[32];
    byte[] sig = new byte[48];
    java.util.Arrays.fill(rb, (byte) seed);
    java.util.Arrays.fill(sig, (byte) (seed + 1));
    sig[0] |= (byte) 0x80; // the vote decoder requires the compressed-G1 flag
    return new DemoLeiosNotify.Votes(List.of(new DemoLeiosNotify.Vote(rb, seed, sig)));
  }

  /** Request once on the W41 table and read the reply through the discipline. */
  private static DemoLeiosNotify requestAndReply(LeiosNotifyLoopback wire, String producerReply) {
    LeiosNotifyConsumer.requestNext(wire.consumer(), WireGeneration.W41);
    assertEquals(W41_REQUEST_NEXT, readHex(wire.producer()), "RequestNext is [3] on W41");
    sendHex(wire.producer(), producerReply);
    return LeiosNotifyConsumer.reply(
        wire.consumer().receiveItem(LeiosNotifyLoopback.READ_TIMEOUT_NANOS), WireGeneration.W41);
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) THE RULE: MsgCanceled before our MsgQuit is a violation")
  void earlyCanceledIsAViolation() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      ProtocolException refused =
          assertThrows(ProtocolException.class, () -> requestAndReply(wire, W41_CANCELED));
      assertEquals(
          "LeiosNotify: MsgCanceled before our MsgQuit (LeiosNotifyUnexpectedMsgCancel)",
          refused.getMessage());
    }
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) THE RULE: MsgDone without our MsgQuit is a violation")
  void doneWithoutQuitIsAViolation() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      ProtocolException refused =
          assertThrows(ProtocolException.class, () -> requestAndReply(wire, W41_DONE));
      assertEquals("LeiosNotify: MsgDone without our MsgQuit", refused.getMessage());
    }
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) a W41 reply is read on the W41 table")
  void w41ReplyIsRead() throws Exception {
    DemoLeiosNotify.Votes sent = votes(5);
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      assertEquals(sent, requestAndReply(wire, HEX.formatHex(sent.encode(WireGeneration.W41))));
    }
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) quit with nothing outstanding: MsgQuit [1], then MsgDone [0] ends it")
  void quitWithNothingOutstanding() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      CompletableFuture<Void> quit =
          CompletableFuture.runAsync(
              () -> LeiosNotifyConsumer.quit(wire.consumer(), WireGeneration.W41), OWN_THREAD);
      assertEquals(W41_QUIT, readHex(wire.producer()));
      sendHex(wire.producer(), W41_DONE);
      quit.get(10, TimeUnit.SECONDS);
    }
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName(
      "(+) quit with two requests outstanding: drain both (content or Canceled), then Done")
  void quitDrainsTheOutstandingReplies() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      LeiosNotifyConsumer.requestNext(wire.consumer(), WireGeneration.W41);
      LeiosNotifyConsumer.requestNext(wire.consumer(), WireGeneration.W41);
      CompletableFuture<Void> quit =
          CompletableFuture.runAsync(
              () -> LeiosNotifyConsumer.quit(wire.consumer(), WireGeneration.W41, 2), OWN_THREAD);
      assertEquals(W41_REQUEST_NEXT, readHex(wire.producer()));
      assertEquals(W41_REQUEST_NEXT, readHex(wire.producer()));
      assertEquals(W41_QUIT, readHex(wire.producer()), "MsgQuit is pipelined behind them");
      sendHex(wire.producer(), HEX.formatHex(votes(2).encode(WireGeneration.W41)));
      sendHex(wire.producer(), W41_CANCELED);
      sendHex(wire.producer(), W41_DONE);
      quit.get(10, TimeUnit.SECONDS);
    }
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) after our MsgQuit, only MsgDone may follow when nothing is outstanding")
  void quitRefusesAnythingButDone() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      CompletableFuture<Void> quit =
          CompletableFuture.runAsync(
              () -> LeiosNotifyConsumer.quit(wire.consumer(), WireGeneration.W41), OWN_THREAD);
      assertEquals(W41_QUIT, readHex(wire.producer()));
      sendHex(wire.producer(), HEX.formatHex(votes(9).encode(WireGeneration.W41)));
      Throwable cause =
          assertThrows(
                  java.util.concurrent.ExecutionException.class,
                  () -> quit.get(10, TimeUnit.SECONDS))
              .getCause();
      assertInstanceOf(ProtocolException.class, cause);
    }
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) no MsgDone within the StQuit time limit ends the wait")
  void quitTimesOut() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      assertEquals(TimeUnit.SECONDS.toNanos(60), LeiosNotifyConsumer.DONE_TIMEOUT_NANOS);
      assertThrows(
          MuxException.class,
          () ->
              LeiosNotifyConsumer.quit(
                  wire.consumer(), WireGeneration.W41, 0, TimeUnit.MILLISECONDS.toNanos(200)));
      assertEquals(W41_QUIT, readHex(wire.producer()));
    }
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(=) W36 is unchanged: RequestNext [0], Done [5] is a reply, quit sends nothing")
  void w36ConsumerUnchanged() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      LeiosNotifyConsumer.requestNext(wire.consumer(), WireGeneration.W36);
      assertEquals(W36_REQUEST_NEXT, readHex(wire.producer()));
      sendHex(wire.producer(), W36_DONE);
      assertInstanceOf(
          DemoLeiosNotify.Done.class,
          LeiosNotifyConsumer.reply(
              wire.consumer().receiveItem(LeiosNotifyLoopback.READ_TIMEOUT_NANOS),
              WireGeneration.W36));

      LeiosNotifyConsumer.quit(wire.consumer(), WireGeneration.W36);
      LeiosNotifyConsumer.requestNext(wire.consumer(), WireGeneration.W36);
      assertEquals(
          W36_REQUEST_NEXT, readHex(wire.producer()), "the W36 quit put nothing on the wire");
    }
  }
}
