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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Responders;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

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
    } catch (OwnerCallbackFailure ownerFailure) {
      // The owner capability failed. End this responder, but do not attribute it to the peer.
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

      List<TxSubmission2Message.TxIdAndSize> toRequest = new ArrayList<>();
      for (TxSubmission2Message.TxIdAndSize e : ids.txIds()) {
        if (!owner(() -> consumer.hasTx(e.txId()))) {
          toRequest.add(e);
        }
      }
      if (!toRequest.isEmpty()) {
        channel.send(
            TxSubmission2.encode(
                new TxSubmission2Message.RequestTxs(
                    toRequest.stream().map(TxSubmission2Message.TxIdAndSize::txId).toList())));
        TxSubmission2Message txsReply = channel.receive(TxSubmission2::decode);
        if (!(txsReply instanceof TxSubmission2Message.ReplyTxs txs)) {
          throw new ProtocolException(
              "expected TxSubmission2 MsgReplyTxs, got " + txsReply.getClass().getSimpleName());
        }
        // N2N-5/FAD-13: the provider must return exactly the transactions we requested, in order.
        if (txs.txs().size() != toRequest.size()) {
          throw new ProtocolException(
              "provider returned "
                  + txs.txs().size()
                  + " txs for "
                  + toRequest.size()
                  + " requested");
        }
        // FAD-13/N2N-5: enforce the returned-tx anti-spoof binding for consumers that want it (the
        // mempool). A CAPTURE consumer opts out (enforceReturnedTxBinding()=false) so it can RECORD
        // adversarial / malformed / spoofed-txid bodies — its whole purpose — instead of the
        // binding
        // ending the responder before those bodies ever reach receive().
        boolean enforceBinding = owner(consumer::enforceReturnedTxBinding);
        for (int i = 0; i < txs.txs().size(); i++) {
          byte[] tx = txs.txs().get(i);
          if (enforceBinding) {
            verifyReturnedTx(toRequest.get(i), tx);
          }
          owner(() -> consumer.receive(tx));
        }
      }
      ackNext = ids.txIds().size(); // acknowledge this batch next round
    }
  }

  /**
   * The HardFork era arm {@code [eraIndex, …]} around a tx on the wire: 1-byte array header + the
   * 1-byte small-int era index. Stock cardano-nodes (observed 10.7/11.0, all three ZW3RK mainnet
   * relays, 2026-07-19) advertise the tx {@code SizeInBytes} <em>including</em> this arm — exactly
   * {@link TxSubmission2#txWireSize} + 2 — while bean's model excludes it (the #127 ledger
   * accounting). Both are accepted as exact.
   */
  private static final long ERA_ARM_OVERHEAD = 2L;

  private static void verifyReturnedTx(TxSubmission2Message.TxIdAndSize requested, byte[] tx) {
    if (!Arrays.equals(txIdOf(tx), requested.txId())) {
      throw new ProtocolException("provider returned a tx body with the wrong txid");
    }
    long size = TxSubmission2.txWireSize(tx.length);
    long advertised = requested.size();
    // Strict equality against the TWO known-correct accountings only (owner call, 2026-07-19):
    // bean's ledger model, or the stock node's era-arm-inclusive form. Any other delta is a
    // violation exactly as before.
    if (advertised != size && advertised != size + ERA_ARM_OVERHEAD) {
      throw new ProtocolException(
          "provider returned tx size " + size + ", advertised " + advertised);
    }
  }

  private static byte[] txIdOf(byte[] standaloneTx) {
    try {
      CborReader reader = new CborReader(MemorySegment.ofArray(standaloneTx));
      long arity = reader.readArrayHeader();
      // A standalone transaction is either the Conway 4-element [body, witness_set, is_valid,
      // auxiliary_data/null] or the Dijkstra 3-element [body, witness_set, auxiliary_data/null].
      // Dijkstra (pv-12, e.g. the live Musashi/Leios net) dropped the top-level is_valid bool to
      // the block-level invalid_transactions. transaction_body is the FIRST element in BOTH, so the
      // txid Blake2b256(body) is identical across the fork. Accept both arities so a live Dijkstra
      // peer's arity-3 tx is handled per its era, not mis-treated as a (fatal) protocol violation.
      // Any other arity is genuinely malformed.
      if (arity != 3 && arity != 4) {
        throw new ProtocolException(
            "provider returned tx with arity " + arity + ", expected 3 (Dijkstra) or 4 (Conway)");
      }
      byte[] body = reader.readRawItem().toArray(ValueLayout.JAVA_BYTE);
      return Blake2b.hash256(body);
    } catch (RuntimeException malformed) {
      if (malformed instanceof ProtocolException) {
        throw malformed;
      }
      throw new ProtocolException("provider returned an undecodable tx body", malformed);
    }
  }

  private static <T> T owner(Supplier<T> callback) {
    try {
      return callback.get();
    } catch (RuntimeException failure) {
      throw new OwnerCallbackFailure(failure);
    }
  }

  private static void owner(Runnable callback) {
    try {
      callback.run();
    } catch (RuntimeException failure) {
      throw new OwnerCallbackFailure(failure);
    }
  }

  private static final class OwnerCallbackFailure extends RuntimeException {
    private OwnerCallbackFailure(RuntimeException cause) {
      super(cause);
    }
  }
}
