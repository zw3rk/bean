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

import static com.zw3rk.bean.network.protocols.OwnerCallbackFailure.owner;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The tx-submission V2 inbound loop: bean pulling a peer's transactions the way a {@code
 * TxSubmissionLogicV2} node does (ouroboros-network {@code 2f1c154f} {@code
 * TxSubmission/Inbound/V2.hs}, with the shared state of {@link TxInboundV2Registry}).
 *
 * <p>Per session, after MsgInit:
 *
 * <ol>
 *   <li>Wait the initial delay ({@code TxSubmissionInitDelay}, 60 s), then join the tiers ({@code
 *       V2.hs:165-172}).
 *   <li>Each round: on the slow tier, wait out the gate ({@code slowGate}, {@code
 *       State.hs:274-279}); request {@code min(maxNumTxIdsToRequest, maxUnacknowledgedTxIds)}
 *       txids, acknowledging the previous batch. More txids than requested is {@code
 *       ProtocolErrorTxIdsNotRequested} ({@code V2.hs:362-363}).
 *   <li>Resolve the batch: a txid in the mempool or just resolved by any peer is not fetched. The
 *       others are fetched from this peer when it may claim them ({@link TxInboundV2Registry}),
 *       else left to the peer that has them and fetched here only if that one fails or stalls past
 *       its lease. A {@code MsgReplyTxs} body for a txid not in the request, or a txid twice, is
 *       {@code ProtocolErrorTxNotRequested}; a delivered size more than {@code
 *       const_MAX_TX_SIZE_DISCREPANCY} (32) from the advertised one is {@code
 *       ProtocolErrorTxSizeError} ({@code V2.hs:401-452}). Omitted bodies are allowed and release
 *       the claim. Bodies are submitted in announcement order, never ahead of an earlier txid still
 *       in flight ({@code pickSubmitAction}, {@code State.hs:424-469}).
 * </ol>
 *
 * <p><b>Deviation, deliberate.</b> Upstream pipelines body and txid requests and acknowledges the
 * ackable prefix as it goes. Bean keeps its V1 shape: one blocking request per round that
 * acknowledges the whole previous batch, once every txid of it is resolved (fetched here, resolved
 * elsewhere, or given up). The provider sees legal messages either way, and the anti-wedge bounds
 * of {@link TxSubmission2Server.IdlePolicy} keep applying unchanged. Waiting on another peer's
 * fetch is bounded by {@link TxSubmission2Server.IdlePolicy#responseNanos()}; past it the batch is
 * acknowledged unresolved and counted ({@link #unresolvedAcks()}).
 */
final class TxSubmission2InboundV2 {

  private static final System.Logger LOG = System.getLogger(TxSubmission2InboundV2.class.getName());

  /** {@code const_MAX_TX_SIZE_DISCREPANCY} ({@code Inbound/V2/Types.hs:128-129}). */
  static final long MAX_TX_SIZE_DISCREPANCY = 32;

  /** The slice a wait is re-armed in, so a closed channel ends the session promptly. */
  private static final long SLICE_NANOS = 1_000_000_000L;

  private static final AtomicLong UNRESOLVED_ACKS = new AtomicLong();

  private final TxSubmission2Server server;
  private final TxConsumer consumer;
  private final TxInboundV2Registry registry;
  private final TxInboundV2Policy policy;
  private final long initDelayNanos;

  TxSubmission2InboundV2(TxSubmission2Server server, TxInboundLogic logic) {
    this.server = server;
    this.consumer = server.consumer();
    this.registry = logic.registry();
    this.policy = registry.policy();
    this.initDelayNanos = logic.initDelayNanos();
  }

  /** Batches acknowledged with a txid still in flight elsewhere past the response bound. */
  static long unresolvedAcks() {
    return UNRESOLVED_ACKS.get();
  }

  /** The loop after MsgInit; returns on MsgDone or a closed channel. */
  void pull(TxIngestActivity.Session session) {
    if (!sleepWhileOpen(initDelayNanos)) {
      return;
    }
    try (TxInboundV2Registry.Peer peer = registry.join(server.peer())) {
      int ack = 0;
      while (true) {
        long gate = registry.gateWaitNanos(peer);
        if (gate > 0 && !sleepWhileOpen(gate)) {
          return;
        }
        int req = policy.txIdsPerRequest();
        server.send(new TxSubmission2Message.RequestTxIds(true, ack, req));
        registry.noteTxIdRequest(peer);
        ack = 0;
        TxSubmission2Message.ReplyTxIds ids = server.awaitOffer(session, req, true);
        if (ids == null) {
          return; // MsgDone
        }
        resolve(peer, ids.txIds());
        ack = ids.txIds().size();
      }
    }
  }

  /** Fetch, wait for or give up every txid of one announced batch; then it may be acknowledged. */
  private void resolve(TxInboundV2Registry.Peer peer, List<TxSubmission2Message.TxIdAndSize> ids) {
    Set<TxInboundV2Registry.Key> announced = new HashSet<>();
    for (TxSubmission2Message.TxIdAndSize id : ids) {
      announced.add(new TxInboundV2Registry.Key(id.txId()));
    }
    List<TxSubmission2Message.TxIdAndSize> active =
        registry.advertise(peer, ids, txId -> owner(() -> consumer.hasTx(txId)));
    Map<TxInboundV2Registry.Key, TxSubmission2Message.TxIdAndSize> open = new LinkedHashMap<>();
    for (TxSubmission2Message.TxIdAndSize id : active) {
      open.put(new TxInboundV2Registry.Key(id.txId()), id);
    }
    Map<TxInboundV2Registry.Key, byte[]> buffered = new LinkedHashMap<>();
    long deadline = System.nanoTime() + server.responseNanos();
    try {
      while (true) {
        long generation = registry.generation();
        submitReady(peer, open, buffered);
        open.keySet().removeIf(k -> !buffered.containsKey(k) && registry.ackable(peer, k));
        if (open.isEmpty()) {
          return;
        }
        List<TxSubmission2Message.TxIdAndSize> candidates = new ArrayList<>();
        for (Map.Entry<TxInboundV2Registry.Key, TxSubmission2Message.TxIdAndSize> e :
            open.entrySet()) {
          if (!buffered.containsKey(e.getKey())) {
            candidates.add(e.getValue());
          }
        }
        List<TxSubmission2Message.TxIdAndSize> claimed =
            registry.claim(peer, candidates, buffered.keySet());
        if (!claimed.isEmpty()) {
          fetch(peer, claimed, buffered);
          continue;
        }
        long now = System.nanoTime();
        if (now - deadline >= 0 || !server.channelOpen()) {
          long n = UNRESOLVED_ACKS.incrementAndGet();
          if ((n & (n - 1)) == 0) {
            LOG.log(
                System.Logger.Level.WARNING,
                "tx-submission V2: "
                    + server.peer()
                    + " — acknowledging "
                    + open.size()
                    + " txid(s) still in flight elsewhere after "
                    + server.responseNanos() / 1_000_000_000L
                    + "s ("
                    + n
                    + " such batch(es) so far)");
          }
          return;
        }
        long wake = registry.nextWakeNanos(peer, open.keySet(), buffered.keySet());
        long timeout =
            Math.min(deadline - now, wake > 0 ? Math.min(wake, SLICE_NANOS) : SLICE_NANOS);
        try {
          registry.awaitChange(generation, timeout);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return;
        }
      }
    } finally {
      for (TxInboundV2Registry.Key k : buffered.keySet()) {
        registry.abandon(peer, k);
      }
      registry.unadvertise(peer, announced);
    }
  }

  /**
   * Submit the buffered bodies in announcement order, up to the first txid neither buffered here
   * nor resolved: a later tx must not run ahead of an earlier one it may depend on ({@code
   * State.hs:433-469}).
   */
  private void submitReady(
      TxInboundV2Registry.Peer peer,
      Map<TxInboundV2Registry.Key, TxSubmission2Message.TxIdAndSize> open,
      Map<TxInboundV2Registry.Key, byte[]> buffered) {
    int accepted = 0;
    int rejected = 0;
    for (TxInboundV2Registry.Key k : open.keySet()) {
      byte[] body = buffered.get(k);
      if (body == null) {
        if (registry.ackable(peer, k)) {
          continue;
        }
        break; // in flight, here or elsewhere
      }
      if (registry.orphaned(peer, k)) {
        // another peer resolved it meanwhile: the body can never be submitted (State.hs:113-146)
        buffered.remove(k);
        registry.abandon(peer, k);
        continue;
      }
      if (!registry.markSubmitting(peer, k)) {
        break; // another peer is submitting it: hold this and every later body
      }
      buffered.remove(k);
      TxConsumer.Verdict verdict = owner(() -> consumer.admit(body));
      registry.submitted(peer, k, verdict != TxConsumer.Verdict.REJECTED);
      if (verdict == TxConsumer.Verdict.ACCEPTED) {
        accepted++;
      } else if (verdict == TxConsumer.Verdict.REJECTED) {
        rejected++;
      }
    }
    if (accepted > 0 || rejected > 0) {
      registry.applyEvents(peer, accepted, rejected);
      registry.recordAccepted(peer, accepted);
    }
  }

  /** Request the claimed bodies, check the reply as upstream does, and buffer what answers. */
  private void fetch(
      TxInboundV2Registry.Peer peer,
      List<TxSubmission2Message.TxIdAndSize> claimed,
      Map<TxInboundV2Registry.Key, byte[]> buffered) {
    server.send(
        new TxSubmission2Message.RequestTxs(
            claimed.stream().map(TxSubmission2Message.TxIdAndSize::txId).toList(),
            claimed.stream().map(TxSubmission2Message.TxIdAndSize::era).toList()));
    TxSubmission2Message.ReplyTxs reply = server.awaitBodies(claimed.size());
    Map<TxInboundV2Registry.Key, TxSubmission2Message.TxIdAndSize> requested =
        new LinkedHashMap<>();
    for (TxSubmission2Message.TxIdAndSize id : claimed) {
      requested.put(new TxInboundV2Registry.Key(id.txId()), id);
    }
    Map<TxInboundV2Registry.Key, byte[]> received = new LinkedHashMap<>();
    for (int t = 0; t < reply.txs().size(); t++) {
      byte[] tx = reply.txs().get(t);
      TxInboundV2Registry.Key k =
          new TxInboundV2Registry.Key(TxSubmission2Server.txIdOf(tx, reply.eraOf(t)));
      if (!requested.containsKey(k) || received.putIfAbsent(k, tx) != null) {
        throw new TxSubmissionV2ProtocolError(
            TxSubmissionV2ProtocolError.Kind.TX_NOT_REQUESTED,
            "MsgReplyTxs body "
                + t
                + " answers a txid "
                + (requested.containsKey(k) ? "already answered" : "not requested"));
      }
    }
    List<String> wrongSized = new ArrayList<>();
    for (Map.Entry<TxInboundV2Registry.Key, byte[]> r : received.entrySet()) {
      long receivedSize = TxSubmission2.advertisedTxSize(r.getValue().length);
      long advertisedSize = requested.get(r.getKey()).size();
      if (Math.abs(receivedSize - advertisedSize) > MAX_TX_SIZE_DISCREPANCY) {
        wrongSized.add("received " + receivedSize + " advertised " + advertisedSize);
      }
    }
    if (!wrongSized.isEmpty()) {
      throw new TxSubmissionV2ProtocolError(
          TxSubmissionV2ProtocolError.Kind.TX_SIZE_ERROR, String.join(", ", wrongSized));
    }
    int penalty = 0;
    for (Map.Entry<TxInboundV2Registry.Key, TxSubmission2Message.TxIdAndSize> q :
        requested.entrySet()) {
      TxInboundV2Registry.Key k = q.getKey();
      byte[] tx = received.get(k);
      if (tx == null) {
        registry.omit(peer, k); // allowed; the claim is released for the other advertisers
        penalty++;
        continue;
      }
      boolean inMempool = owner(() -> consumer.hasTx(k.id()));
      if (registry.deliver(peer, k, inMempool) == TxInboundV2Registry.Delivery.BUFFERED) {
        buffered.put(k, tx);
      } else {
        penalty++; // a late body (State.hs:1286-1365; Registry.hs applyReceivedTxsImp)
      }
    }
    if (penalty > 0) {
      registry.applyEvents(peer, 0, penalty);
    }
  }

  /** Sleep {@code nanos} in slices while the channel is open; {@code false} when it closed. */
  private boolean sleepWhileOpen(long nanos) {
    long until = System.nanoTime() + nanos;
    try {
      while (server.channelOpen()) {
        long left = until - System.nanoTime();
        if (left <= 0) {
          return true;
        }
        long slice = Math.min(left, SLICE_NANOS);
        Thread.sleep(slice / 1_000_000L, (int) (slice % 1_000_000L));
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
    return false;
  }
}
