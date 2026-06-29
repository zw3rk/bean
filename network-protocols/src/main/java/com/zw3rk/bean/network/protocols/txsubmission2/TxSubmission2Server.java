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
package com.zw3rk.bean.network.protocols.txsubmission2;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Responders;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Responder side of TxSubmission2 — the tx <em>consumer</em>: we pull a peer's mempool into ours.
 * After awaiting the provider's {@link TxSubmission2Message.Init}, each round acknowledges the
 * previous batch (FIFO), requests a fresh window of txids, requests the full transactions for any
 * we do not already hold, and hands them to the {@link TxConsumer}.
 *
 * <p>Policy: process-then-acknowledge. Each batch is fully handled (txs fetched and admitted)
 * before the next request acknowledges it, so no more than {@code MAX_UNACKED} txids are ever
 * outstanding and every request is blocking (nothing remains outstanding after the ack) — simple
 * and protocol-correct, though it does not pipeline. The provider answers a blocking request with
 * at least one txid or {@link TxSubmission2Message.Done}; on Done we return. Run {@link #run} on
 * its own (virtual) thread.
 */
public final class TxSubmission2Server {

  /**
   * Maximum unacknowledged txids in flight — matches cardano-node's {@code txSubmissionMaxUnacked}.
   */
  public static final int MAX_UNACKED = 10;

  private final MuxChannel channel;
  private final TxConsumer consumer;
  private final String peer; // the connection label, for attributing a violation
  private final ProtocolViolationLog violations;
  private final Deque<byte[]> outstanding =
      new ArrayDeque<>(); // announced txids not yet acknowledged

  public TxSubmission2Server(MuxChannel channel, TxConsumer consumer) {
    this(channel, consumer, "?", ProtocolViolationLog.shared());
  }

  /**
   * As above, attributing any peer protocol violation to {@code peer} and routing it through {@code
   * violations} — the N2N-5 over-window / over-reply / wrong-type cases, and any malformed message,
   * are logged with the peer's identity and counted (so the peer is de-peerable).
   */
  public TxSubmission2Server(
      MuxChannel channel, TxConsumer consumer, String peer, ProtocolViolationLog violations) {
    this.channel = channel;
    this.consumer = consumer;
    this.peer = peer;
    this.violations = violations;
  }

  /** Pull the peer's transactions until it is done or the channel closes. */
  public void run() {
    try {
      pull();
    } catch (MuxException disconnected) {
      // peer disconnected / channel closed — expected, quiet
    } catch (RuntimeException violation) {
      // F1: a malformed message, or a window-violation we raised against the untrusted peer (the
      // N2N-5 over-window / over-reply / wrong-type cases) — end cleanly; the supervisor closes the
      // mux on our exit (MUX-W2), tearing the connection down, instead of dying on a bare thread.
      // Attribute the violation to the peer so it is logged + counted (peer de-peerable).
      Responders.endOnViolation(violations, peer, "tx-submission2", violation);
    }
  }

  private void pull() {
    TxSubmission2Message init = channel.receive(TxSubmission2::decode);
    if (!(init instanceof TxSubmission2Message.Init)) {
      throw new ProtocolException(
          "expected TxSubmission2 MsgInit, got " + init.getClass().getSimpleName());
    }

    int ackNext = 0; // txids announced last round, acknowledged on the next request
    while (true) {
      // Acknowledge last round's batch (already processed), then request a fresh window. With
      // everything acked, nothing is outstanding, so the request is blocking.
      channel.send(
          TxSubmission2.encode(new TxSubmission2Message.RequestTxIds(true, ackNext, MAX_UNACKED)));
      for (int i = 0; i < ackNext; i++) {
        outstanding.poll();
      }
      ackNext = 0;

      TxSubmission2Message reply = channel.receive(TxSubmission2::decode);
      if (reply instanceof TxSubmission2Message.Done) {
        return;
      }
      if (!(reply instanceof TxSubmission2Message.ReplyTxIds ids)) {
        throw new ProtocolException(
            "expected TxSubmission2 MsgReplyTxIds, got " + reply.getClass().getSimpleName());
      }
      // N2N-5: the provider must not exceed the window we requested. Without this it can flood us
      // with up to ~hundreds of thousands of txids per round (bounded only by the 16 MiB mux
      // message), forcing unbounded per-round fetch/validation work. A breach is a protocol
      // violation → tear the connection down.
      if (ids.txIds().size() > MAX_UNACKED) {
        throw new ProtocolException(
            "provider replied with "
                + ids.txIds().size()
                + " txids, exceeding the requested window "
                + MAX_UNACKED);
      }

      List<byte[]> toRequest = new ArrayList<>();
      for (TxSubmission2Message.TxIdAndSize e : ids.txIds()) {
        outstanding.add(e.txId());
        if (!consumer.hasTx(e.txId())) {
          toRequest.add(e.txId());
        }
      }
      if (!toRequest.isEmpty()) {
        channel.send(TxSubmission2.encode(new TxSubmission2Message.RequestTxs(toRequest)));
        TxSubmission2Message txsReply = channel.receive(TxSubmission2::decode);
        if (!(txsReply instanceof TxSubmission2Message.ReplyTxs txs)) {
          throw new ProtocolException(
              "expected TxSubmission2 MsgReplyTxs, got " + txsReply.getClass().getSimpleName());
        }
        // N2N-5: the provider must not return more transactions than we requested.
        if (txs.txs().size() > toRequest.size()) {
          throw new ProtocolException(
              "provider returned "
                  + txs.txs().size()
                  + " txs, more than the "
                  + toRequest.size()
                  + " requested");
        }
        for (byte[] tx : txs.txs()) {
          consumer.receive(tx);
        }
      }
      ackNext = ids.txIds().size(); // acknowledge this batch next round
    }
  }
}
