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

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.concurrent.TimeUnit;

/**
 * The <b>consumer</b> (client) side of the {@link DemoLeiosNotify} message discipline, per wire
 * generation — what bean's LeiosNotify consumer loops ({@link LeiosVoteCarry}, {@link
 * LeiosOfferIntake}, {@link LeiosEbFollower}, the diagnostic follower) share.
 *
 * <p><b>{@link WireGeneration#W36}</b>: exactly what those loops did before. {@link #requestNext}
 * sends {@code [0]}, {@link #reply} is {@link DemoLeiosNotify#decode(byte[])}, and {@link #quit}
 * sends nothing: the w36 line ({@code cbd10033}) has no {@code MsgQuit}, and bean's W36 consumers
 * end by leaving their loop (a producer's {@code Done [5]} still ends it).
 *
 * <p><b>{@link WireGeneration#W41}</b> (rc-2026w41; ouroboros-consensus {@code 5cc95f4c}, {@code
 * ouroboros-consensus/src/ouroboros-consensus/LeiosDemoOnlyTestNotify.hs}):
 *
 * <ul>
 *   <li>A reply to {@code RequestNext} is one of the {@code StBusy → StIdle} messages: an
 *       announcement, an offer, a txs offer, votes or {@code MsgCanceled} (decoder {@code
 *       :362-396}, the {@code SingBusy} rows).
 *   <li>{@code MsgCanceled} is legal only after our {@code MsgQuit}: the client's invariant ({@code
 *       :534-535}), and the node throws {@code LeiosNotifyUnexpectedMsgCancel} on an earlier one
 *       ({@code ouroboros-consensus-diffusion/.../Ouroboros/Consensus/Network/NodeToNode.hs:764}).
 *   <li>{@code MsgDone} is the producer's answer to {@code MsgQuit} ({@code StQuit → StDone},
 *       {@code :206-207}); without our {@code MsgQuit} it has no {@code StBusy} decoding.
 *   <li>To end, the consumer sends {@code MsgQuit} ({@code StIdle → StQuit}, {@code :208-209}),
 *       reads the replies to the requests still outstanding, any of which may be {@code
 *       MsgCanceled} ({@code drainThePipe}, {@code :626-635}; their content is dropped, {@code
 *       :619-624}), then requires {@code MsgDone} within {@code longWait} ({@code
 *       timeLimitsLeiosNotify}, {@code :249-255}).
 * </ul>
 *
 * A violation throws {@link ProtocolException}, which the loops' callers handle as they handle a
 * message that does not decode.
 */
public final class LeiosNotifyConsumer {

  /**
   * How long a quitting consumer waits for {@code MsgDone}: ouroboros-network {@code longWait} = 60
   * s ({@code 96ee6e0e}, {@code
   * ouroboros-network/api/lib/Ouroboros/Network/Protocol/Limits.hs:139-140}), the {@code StQuit}
   * time limit.
   */
  public static final long DONE_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(60);

  private LeiosNotifyConsumer() {}

  /**
   * The {@code RequestNext} encoding ({@code [key]} = {@code 0x81 key}) per wire: W36 keys it 0,
   * W41/W42 key it 3. Shared constants: {@code send} copies into mux frames, so the arrays are
   * never retained or mutated.
   */
  private static final byte[] REQUEST_NEXT_W36 = new byte[] {(byte) 0x81, (byte) 0x00};

  private static final byte[] REQUEST_NEXT_W41 = new byte[] {(byte) 0x81, (byte) 0x03};

  /** Send {@code MsgLeiosNotificationRequestNext} on {@code wire}'s table. */
  public static void requestNext(MuxChannel notify, WireGeneration wire) {
    notify.send(
        switch (wire) {
          case W36 -> REQUEST_NEXT_W36;
          // W49 keeps the W41 RequestNext encoding ([3]).
          case W41, W42, W49 -> REQUEST_NEXT_W41;
        });
  }

  /**
   * Decode {@code item}, the producer's reply to our {@code RequestNext}, on {@code wire}'s table.
   * W36: {@link DemoLeiosNotify#decode(byte[])}, unchanged. W41: also refuses what is not a reply
   * to a request: {@code MsgCanceled} before our {@code MsgQuit}, {@code MsgDone} without it, and a
   * consumer's own message.
   *
   * @throws ProtocolException on a W41 violation
   */
  public static DemoLeiosNotify reply(byte[] item, WireGeneration wire) {
    return switch (wire) {
      case W36 -> DemoLeiosNotify.decode(item);
      // W49 decodes on its own frozen table (votes held to 1..16).
      case W41, W42, W49 -> busyReply(DemoLeiosNotify.decode(item, wire), false);
    };
  }

  /**
   * {@link #reply(byte[], WireGeneration)}, and under {@link WireGeneration#W41} the reply is also
   * held to the offer discipline through {@code offers}, this connection's state ({@link
   * LeiosOfferDiscipline.Receiver}): an offer that is too old, repeated, of a size outside 1..600
   * 000, or not announced on this connection is refused. W36 reads it exactly as before.
   *
   * @throws ProtocolException on a W41 violation
   */
  public static DemoLeiosNotify reply(
      byte[] item, WireGeneration wire, LeiosOfferDiscipline.Receiver offers) {
    DemoLeiosNotify message = reply(item, wire);
    return wire.atLeast(WireGeneration.W41) ? offers.accept(message) : message;
  }

  /** {@link #quit(MuxChannel, WireGeneration, int)} with no request outstanding. */
  public static void quit(MuxChannel notify, WireGeneration wire) {
    quit(notify, wire, 0);
  }

  /**
   * End the protocol. W36: nothing. W41: send {@code MsgQuit}, read the replies to the {@code
   * outstanding} requests still in flight (content or {@code MsgCanceled}, dropped), then require
   * {@code MsgDone} — the owed replies and {@code MsgDone} together within {@link
   * #DONE_TIMEOUT_NANOS}, so a producer that never answers a pipelined request cannot hold the
   * quitting consumer (whose inactivity watchdog has already stopped) for ever.
   *
   * @throws ProtocolException when the producer answers with anything else
   * @throws com.zw3rk.bean.network.mux.MuxException when the link ends or {@code MsgDone} does
   *     not arrive in time
   */
  public static void quit(MuxChannel notify, WireGeneration wire, int outstanding) {
    quit(notify, wire, outstanding, DONE_TIMEOUT_NANOS);
  }

  /** As above with an explicit {@code MsgDone} deadline (test seam). */
  static void quit(MuxChannel notify, WireGeneration wire, int outstanding, long doneTimeoutNanos) {
    if (outstanding < 0) {
      throw new IllegalArgumentException("outstanding requests: " + outstanding);
    }
    if (!wire.atLeast(WireGeneration.W41)) {
      return;
    }
    notify.send(new DemoLeiosNotify.Quit().encode(wire));
    long deadline = System.nanoTime() + doneTimeoutNanos;
    for (int i = 0; i < outstanding; i++) {
      busyReply(DemoLeiosNotify.decode(notify.receiveItem(remaining(deadline)), wire), true);
    }
    DemoLeiosNotify last = DemoLeiosNotify.decode(notify.receiveItem(remaining(deadline)), wire);
    if (!(last instanceof DemoLeiosNotify.Done)) {
      throw new ProtocolException(
          "LeiosNotify: expected MsgDone after our MsgQuit, received " + last);
    }
  }

  /**
   * Nanoseconds left until {@code deadline}, at least 1: {@code receiveItem} reads a non-positive
   * timeout as "wait for ever", and a spent deadline must time out instead.
   */
  private static long remaining(long deadline) {
    return Math.max(1, deadline - System.nanoTime());
  }

  /**
   * Hold a W41 message to the {@code StBusy → StIdle} set; {@code afterQuit} admits {@code
   * MsgCanceled}.
   */
  private static DemoLeiosNotify busyReply(DemoLeiosNotify m, boolean afterQuit) {
    return switch (m) {
      case DemoLeiosNotify.BlockAnnouncement ignored -> m;
      case DemoLeiosNotify.BlockOffer ignored -> m;
      case DemoLeiosNotify.BlockTxsOffer ignored -> m;
      case DemoLeiosNotify.Votes ignored -> m;
      case DemoLeiosNotify.Canceled ignored -> {
        if (!afterQuit) {
          throw new ProtocolException(
              "LeiosNotify: MsgCanceled before our MsgQuit (LeiosNotifyUnexpectedMsgCancel)");
        }
        yield m;
      }
      case DemoLeiosNotify.Done ignored ->
          throw new ProtocolException(
              afterQuit
                  ? "LeiosNotify: MsgDone before the replies to our outstanding requests"
                  : "LeiosNotify: MsgDone without our MsgQuit");
      case DemoLeiosNotify.Quit ignored ->
          throw new ProtocolException("LeiosNotify: the producer sent the consumer's MsgQuit");
      case DemoLeiosNotify.RequestNext ignored ->
          throw new ProtocolException("LeiosNotify: the producer sent the consumer's RequestNext");
    };
  }
}
