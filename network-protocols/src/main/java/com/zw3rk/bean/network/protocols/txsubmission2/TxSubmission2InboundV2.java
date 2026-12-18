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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The tx-submission V2 inbound: bean pulling a peer's transactions the way a {@code
 * TxSubmissionLogicV2} node does (ouroboros-network {@code 2f1c154f} {@code
 * TxSubmission/Inbound/V2.hs}, the shared state of {@link TxInboundV2Registry}).
 *
 * <p><b>The state machine</b> ({@code V2.hs:89-131}). After MsgInit the session waits the initial
 * delay and joins the tiers ({@code :165-172}). It then repeats one decision ({@code
 * nextPeerAction}, {@code State.hs:181-247}):
 *
 * <ol>
 *   <li>Submit buffered bodies in announcement order, never ahead of an earlier txid still in
 *       flight here or elsewhere ({@code pickSubmitAction}, {@code State.hs:424-469}).
 *   <li>Request the bodies this peer may claim, pipelined, at most {@link #MAX_OUTSTANDING_BATCHES}
 *       requests in flight ({@code pickRequestTxsAction}, {@code :477-557}).
 *   <li>Request txids, acknowledging the longest ackable prefix ({@code pickRequestTxIdsAction},
 *       {@code :560-624}): blocking when nothing would stay unacknowledged and nothing is in
 *       flight, otherwise non-blocking, which needs something to acknowledge and room to request,
 *       and keeps at least one txid unacknowledged. On the slow tier the gate spaces these.
 *   <li>Otherwise collect the oldest outstanding reply ({@code handleReplies}, {@code
 *       V2.hs:383-430}), or, with nothing outstanding, wait for the shared state to move.
 * </ol>
 *
 * <p>Reply checks ({@code V2.hs:362-363, 395-452}, #5458 {@code handleReceivedTxs}): more txids
 * than requested is {@code ProtocolErrorTxIdsNotRequested}; a body for a txid not requested is
 * {@code ProtocolErrorTxNotRequested}; a txid twice in one {@code MsgReplyTxs} is invalid too
 * ({@code ProtocolErrorTxNotRequested}); a size more than {@code const_MAX_TX_SIZE_DISCREPANCY}
 * (32) off the advertised one is {@code ProtocolErrorTxSizeError}. Omitted bodies are allowed and
 * release the claim.
 *
 * <p><b>{@code -Dcardano.bean.txsub2.ingest.pipeline}.</b> Upstream acknowledges a txid only once
 * it is resolved, so a batch of novel txs from one peer costs two round trips: the bodies, then the
 * acknowledging request. bean's V1 pipelined loop sends the body request and the acknowledging
 * blocking request in one flight instead (one round trip). With the flag set, this loop does the
 * same: a txid whose body request is already on the wire also counts as ackable, and the blocking
 * request may follow body requests. That is safe for the same reason as in V1: the provider sees
 * the body request first. Txids another peer is fetching still stay unacknowledged. Without the
 * flag the loop follows upstream's rule.
 *
 * <p><b>Bounded waits.</b> A txid waiting on another peer's fetch longer than {@link
 * TxSubmission2Server.IdlePolicy#responseNanos()} is given up and acknowledged ({@link
 * #unresolvedAcks()}). Replies owed at once (bodies, non-blocking txids) have the same bound; the
 * blocking txid request keeps the idle policy of {@link TxSubmission2Server}.
 */
final class TxSubmission2InboundV2 {

  private static final System.Logger LOG = System.getLogger(TxSubmission2InboundV2.class.getName());

  /** {@code const_MAX_TX_SIZE_DISCREPANCY} ({@code Inbound/V2/Types.hs:128-129}). */
  static final long MAX_TX_SIZE_DISCREPANCY = 32;

  /**
   * {@code maxOutstandingTxBatchesPerPeer} ({@code Policy.hs:55-56, 117}). A cap kept for parity,
   * not one this loop reaches: replies are collected oldest first and the loop blocks on each, as
   * upstream's {@code CollectPipelined Nothing} does ({@code V2.hs:386-387}), so new body requests
   * come only in a burst of decisions between two collections. One burst takes every claimable txid
   * in one batch, plus at most one soft batch past the byte budget, after which bytes in flight are
   * at the limit. The byte budget binds first; {@code theInFlightByteBudgetBoundsBodyRequests} pins
   * it.
   */
  static final int MAX_OUTSTANDING_BATCHES = 4;

  /** The slice a wait is re-armed in, so a closed channel ends the session promptly. */
  private static final long SLICE_NANOS = 1_000_000_000L;

  private static final AtomicLong UNRESOLVED_ACKS = new AtomicLong();

  private final TxSubmission2Server server;
  private final TxConsumer consumer;
  private final TxInboundV2Registry registry;
  private final TxInboundV2Policy policy;
  private final long initDelayNanos;
  private final boolean ackOwnInFlight;

  /** One announced txid, unacknowledged, in announcement order. */
  private record Slot(
      TxInboundV2Registry.Key key, TxSubmission2Message.TxIdAndSize id, long since) {}

  /** A request whose reply is still to be collected, in send order. */
  private sealed interface Outstanding permits Bodies, TxIds {}

  private record Bodies(List<TxSubmission2Message.TxIdAndSize> ids) implements Outstanding {}

  private record TxIds(int requested, boolean blocking) implements Outstanding {}

  private final ArrayDeque<Slot> unacked = new ArrayDeque<>();
  private final Map<TxInboundV2Registry.Key, Integer> queued = new HashMap<>();
  // acknowledged txids whose body is still in flight from this peer or buffered here, in order
  private final ArrayDeque<TxInboundV2Registry.Key> ackedPending = new ArrayDeque<>();
  private final Map<TxInboundV2Registry.Key, byte[]> buffered = new LinkedHashMap<>();
  // issue#1: the HardFork arm each buffered body came under (a GenTxWire arm code), so a
  // historical-era body is matched to the tip era at submission. Entries are added and removed
  // with the buffered bodies they describe, so it never holds more keys than `buffered`.
  private final Map<TxInboundV2Registry.Key, Integer> bufferedArm = new HashMap<>();
  private final Map<TxInboundV2Registry.Key, Long> requestedHere = new HashMap<>();
  private final ArrayDeque<Outstanding> outstanding = new ArrayDeque<>();
  private int bodyBatches;
  private boolean txIdRequestOut;
  private boolean blockingOut;
  // CN178: the last txid reply was empty (peerLastTxIdReplyWasEmpty, State.hs:539-545).
  private boolean lastTxIdReplyWasEmpty;

  TxSubmission2InboundV2(TxSubmission2Server server, TxInboundLogic logic) {
    this.server = server;
    this.consumer = server.consumer();
    this.registry = logic.registry();
    this.policy = registry.policy();
    this.initDelayNanos = logic.initDelayNanos();
    this.ackOwnInFlight = server.pipeline();
  }

  /** Txids acknowledged unresolved after waiting on another peer past the response bound. */
  static long unresolvedAcks() {
    return UNRESOLVED_ACKS.get();
  }

  /** The loop after MsgInit; returns on MsgDone or a closed channel. */
  void pull(TxIngestActivity.Session session) {
    if (!sleepWhileOpen(initDelayNanos)) {
      return;
    }
    try (TxInboundV2Registry.Peer peer = registry.join(server.peer())) {
      while (true) {
        long generation = registry.generation();
        if (submitReady(peer) || requestBodies(peer) || requestTxIds(peer)) {
          continue;
        }
        if (!outstanding.isEmpty()) {
          if (outstanding.peekFirst() instanceof TxIds t && t.blocking() && !buffered.isEmpty()) {
            // the blocking reply may never come: first submit what is ours, once whoever is
            // submitting the same txid elsewhere is done
            if (!await(generation, SLICE_NANOS)) {
              return;
            }
            continue;
          }
          if (!collect(peer, session)) {
            return; // MsgDone
          }
          continue;
        }
        if (!await(generation, waitNanos(peer))) {
          return;
        }
      }
    }
  }

  // ----- decisions ---------------------------------------------------------------------------

  /** Whether the slot may be acknowledged now ({@code txIdAckable}, {@code State.hs:899-921}). */
  private boolean ackable(TxInboundV2Registry.Peer peer, Slot s, long now) {
    TxInboundV2Registry.Key k = s.key();
    if (buffered.containsKey(k) || requestedHere.containsKey(k)) {
      return ackOwnInFlight;
    }
    if (registry.ackable(peer, k)) {
      return true;
    }
    return now - s.since() - server.responseNanos() >= 0; // given up on the other peer
  }

  /**
   * Submit what may be submitted, in order: the acknowledged bodies first (they precede every
   * unacknowledged txid), then the unacknowledged ones, stopping at the first txid neither buffered
   * here nor resolved.
   */
  private boolean submitReady(TxInboundV2Registry.Peer peer) {
    boolean progress = false;
    int accepted = 0;
    int rejected = 0;
    List<TxInboundV2Registry.Key> order = new ArrayList<>(ackedPending);
    for (Slot s : unacked) {
      order.add(s.key());
    }
    Set<TxInboundV2Registry.Key> seen = new HashSet<>();
    long now = System.nanoTime();
    Map<TxInboundV2Registry.Key, Slot> slotOf = new HashMap<>();
    for (Slot s : unacked) {
      slotOf.putIfAbsent(s.key(), s);
    }
    for (TxInboundV2Registry.Key k : order) {
      if (!seen.add(k)) {
        continue;
      }
      byte[] body = buffered.get(k);
      if (body != null) {
        if (registry.orphaned(peer, k)) {
          // another peer resolved it meanwhile: the body can never be submitted (State.hs:113-146)
          buffered.remove(k);
          bufferedArm.remove(k);
          registry.abandon(peer, k);
          ackedPending.remove(k);
          progress = true;
          continue;
        }
        if (!registry.markSubmitting(peer, k)) {
          break; // another peer is submitting it: hold this and every later body
        }
        buffered.remove(k);
        ackedPending.remove(k);
        Integer armOrNull = bufferedArm.remove(k);
        int arm = armOrNull == null ? -1 : armOrNull;
        TxConsumer.Verdict verdict = owner(() -> consumer.admit(body, arm));
        registry.submitted(peer, k, verdict != TxConsumer.Verdict.REJECTED);
        if (verdict == TxConsumer.Verdict.ACCEPTED) {
          accepted++;
        } else if (verdict == TxConsumer.Verdict.REJECTED) {
          rejected++;
        }
        progress = true;
        continue;
      }
      if (requestedHere.containsKey(k)) {
        break; // its body is on its way from this peer
      }
      Slot s = slotOf.get(k);
      if (s == null || registry.ackable(peer, k) || now - s.since() - server.responseNanos() >= 0) {
        continue; // resolved (or given up)
      }
      break; // in flight elsewhere
    }
    if (accepted > 0 || rejected > 0) {
      if (accepted > 0) {
        lastTxIdReplyWasEmpty = false; // CN178: the mempool took a tx of this peer's
      }
      registry.applyEvents(peer, accepted, rejected);
      registry.recordAccepted(peer, accepted);
    }
    return progress;
  }

  /** Request the bodies this peer may claim now, pipelined behind what is in flight. */
  private boolean requestBodies(TxInboundV2Registry.Peer peer) {
    if (blockingOut || bodyBatches >= MAX_OUTSTANDING_BATCHES) {
      return false;
    }
    List<TxSubmission2Message.TxIdAndSize> candidates = new ArrayList<>();
    Set<TxInboundV2Registry.Key> seen = new HashSet<>();
    for (Slot s : unacked) {
      if (seen.add(s.key())
          && !buffered.containsKey(s.key())
          && !requestedHere.containsKey(s.key())) {
        candidates.add(s.id());
      }
    }
    if (candidates.isEmpty()) {
      return false;
    }
    long inFlight = 0;
    for (long size : requestedHere.values()) {
      inFlight += size;
    }
    List<TxSubmission2Message.TxIdAndSize> claimed =
        registry.claim(peer, candidates, buffered.keySet(), inFlight);
    if (claimed.isEmpty()) {
      return false;
    }
    server.send(
        new TxSubmission2Message.RequestTxs(
            claimed.stream().map(TxSubmission2Message.TxIdAndSize::txId).toList(),
            claimed.stream().map(TxSubmission2Message.TxIdAndSize::era).toList()));
    for (TxSubmission2Message.TxIdAndSize id : claimed) {
      requestedHere.put(new TxInboundV2Registry.Key(id.txId()), id.size());
    }
    outstanding.addLast(new Bodies(claimed));
    bodyBatches++;
    return true;
  }

  /**
   * Request txids, acknowledging the ackable prefix ({@code pickRequestTxIdsAction}, {@code
   * State.hs:560-624}).
   */
  private boolean requestTxIds(TxInboundV2Registry.Peer peer) {
    if (txIdRequestOut) {
      return false;
    }
    long now = System.nanoTime();
    int prefix = 0;
    for (Slot s : unacked) {
      if (!ackable(peer, s, now)) {
        break;
      }
      prefix++;
    }
    int remaining = unacked.size() - prefix;
    int room = Math.min(policy.maxNumTxIdsToRequest(), policy.maxUnacknowledgedTxIds() - remaining);
    boolean blocking = remaining == 0;
    if (blocking) {
      // upstream sends a blocking request only with nothing in flight (V2.hs:351-367); the
      // pipeline flag lets it follow body requests, as V1's pipelined loop does
      if (room <= 0 || (!outstanding.isEmpty() && !ackOwnInFlight)) {
        return false;
      }
    } else if (room <= 0) {
      return false;
    } else if (prefix == 0 && (!ackOwnInFlight || lastTxIdReplyWasEmpty)) {
      // CN178: the reference fires a pipelined ack=0 request while the unacked head is
      // unackable (State.hs:533-545), backing off after an empty reply until the peer shows
      // progress (a non-empty reply, an accepted body, something to acknowledge). Bean sends it
      // only under the existing pipeline flag (default off, like the own-in-flight ack above);
      // without the flag a non-blocking request must both acknowledge and request (State.hs:566-571
      // at 2f1c154f), pinned by withoutTheFlagUpstreamsRuleHoldsTheAcknowledgement.
      return false;
    }
    if (registry.gateWaitNanos(peer) > 0) {
      return false; // the slow tier's gate (State.hs:274-279)
    }
    for (int i = 0; i < prefix; i++) {
      acknowledge(peer, unacked.removeFirst(), now);
    }
    server.send(new TxSubmission2Message.RequestTxIds(blocking, prefix, room));
    registry.noteTxIdRequest(peer);
    outstanding.addLast(new TxIds(room, blocking));
    txIdRequestOut = true;
    blockingOut = blocking;
    return true;
  }

  private void acknowledge(TxInboundV2Registry.Peer peer, Slot s, long now) {
    TxInboundV2Registry.Key k = s.key();
    int left = queued.merge(k, -1, Integer::sum);
    if (left <= 0) {
      queued.remove(k);
    }
    if (buffered.containsKey(k) || requestedHere.containsKey(k)) {
      if (!ackedPending.contains(k)) {
        ackedPending.addLast(k);
      }
      return;
    }
    if (!registry.ackable(peer, k) && now - s.since() - server.responseNanos() >= 0) {
      long n = UNRESOLVED_ACKS.incrementAndGet();
      if ((n & (n - 1)) == 0) {
        LOG.log(
            System.Logger.Level.WARNING,
            "tx-submission V2: "
                + server.peer()
                + " — acknowledging a txid still in flight elsewhere after "
                + server.responseNanos() / 1_000_000_000L
                + "s ("
                + n
                + " so far)");
      }
    }
    if (left <= 0) {
      registry.unadvertise(peer, List.of(k));
    }
  }

  // ----- replies -----------------------------------------------------------------------------

  /** Collect the oldest outstanding reply. {@code false} on MsgDone. */
  private boolean collect(TxInboundV2Registry.Peer peer, TxIngestActivity.Session session) {
    Outstanding head = outstanding.removeFirst();
    if (head instanceof Bodies b) {
      bodyBatches--;
      receiveBodies(peer, b.ids());
      return true;
    }
    TxIds t = (TxIds) head;
    txIdRequestOut = false;
    blockingOut = false;
    TxSubmission2Message.ReplyTxIds ids =
        t.blocking()
            ? server.awaitOffer(session, t.requested(), true)
            : server.awaitOwedOffer(session, t.requested());
    if (ids == null) {
      return false;
    }
    lastTxIdReplyWasEmpty = ids.txIds().isEmpty();
    // A poison id (its body broke a session before) counts as known: never fetched again.
    registry.advertise(
        peer,
        ids.txIds(),
        txId -> PoisonTxIds.contains(txId) || owner(() -> consumer.hasTx(txId)));
    long now = System.nanoTime();
    for (TxSubmission2Message.TxIdAndSize id : ids.txIds()) {
      TxInboundV2Registry.Key k = new TxInboundV2Registry.Key(id.txId());
      unacked.addLast(new Slot(k, id, now));
      queued.merge(k, 1, Integer::sum);
    }
    return true;
  }

  /** Check a {@code MsgReplyTxs} as upstream does, and buffer what answers. */
  private void receiveBodies(
      TxInboundV2Registry.Peer peer, List<TxSubmission2Message.TxIdAndSize> claimed) {
    TxSubmission2Message.ReplyTxs reply = null;
    Map<TxInboundV2Registry.Key, byte[]> received = new LinkedHashMap<>();
    Map<TxInboundV2Registry.Key, Integer> receivedArms = new HashMap<>();
    Map<TxInboundV2Registry.Key, TxSubmission2Message.TxIdAndSize> requested;
    try {
      reply = server.awaitBodies(claimed.size());
      requested = checkReply(claimed, reply, received, receivedArms);
    } catch (RuntimeException fault) {
      // The violation closes the connection; keep the redial from fetching these bodies again. A
      // reply that did not decode at all (reply still null) poisons the whole claim.
      if (TxSubmission2Server.poisonsOn(fault)) {
        PoisonTxIds.onBadReply(claimed, reply, server.peer(), fault);
      }
      throw fault;
    }
    deliverChecked(peer, requested, received, receivedArms);
  }

  /** Upstream's checks of a {@code MsgReplyTxs}; fills {@code received} with what answers. */
  private Map<TxInboundV2Registry.Key, TxSubmission2Message.TxIdAndSize> checkReply(
      List<TxSubmission2Message.TxIdAndSize> claimed,
      TxSubmission2Message.ReplyTxs reply,
      Map<TxInboundV2Registry.Key, byte[]> received,
      Map<TxInboundV2Registry.Key, Integer> receivedArms) {
    Map<TxInboundV2Registry.Key, TxSubmission2Message.TxIdAndSize> requested =
        new LinkedHashMap<>();
    for (TxSubmission2Message.TxIdAndSize id : claimed) {
      requested.put(new TxInboundV2Registry.Key(id.txId()), id);
    }
    // #5458: a txid twice in one MsgReplyTxs is invalid (ouroboros-network 7732e7ec5
    // Inbound/V2.hs handleReceivedTxs: invalidTxs | not (null invalidTxs) = throwError
    // (ProtocolErrorTxNotRequested ...)). The subset check alone cannot see it — Map.fromList
    // would collapse the pair — so a repeated txid is rejected before the subset check. (RV4
    // documented the older rule, Map.fromList last-wins with no violation; #5458 reverses it.)
    for (int t = 0; t < reply.txs().size(); t++) {
      byte[] tx = reply.txs().get(t);
      TxInboundV2Registry.Key k =
          new TxInboundV2Registry.Key(TxSubmission2Server.txIdOf(tx, reply.eraOf(t)));
      // issue#1 review N2: the era-tagged id — the same hash under another arm was not requested.
      if (!requested.containsKey(k)
          || !TxSubmission2Server.armsAgree(requested.get(k).era(), reply.eraOf(t))) {
        // A requested id under another arm names that id; an unrequested one names none.
        throw PoisonTxIds.offending(
            com.zw3rk.bean.network.mux.Quarantine.attach(
                new TxSubmissionV2ProtocolError(
                    TxSubmissionV2ProtocolError.Kind.TX_NOT_REQUESTED,
                    "MsgReplyTxs body " + t + " answers a txid not requested"),
                tx,
                "a tx of MsgReplyTxs whose id was not requested",
                reply.eraOf(t)),
            requested.containsKey(k) ? List.of(k.id()) : List.of());
      }
      if (received.containsKey(k)) {
        throw PoisonTxIds.offending(
            new TxSubmissionV2ProtocolError(
                TxSubmissionV2ProtocolError.Kind.TX_NOT_REQUESTED,
                "MsgReplyTxs body " + t + " repeats a txid already answered in this reply"),
            List.of(k.id()));
      }
      received.put(k, tx);
      receivedArms.put(k, reply.eraOf(t));
    }
    List<String> wrongSized = new ArrayList<>();
    List<byte[]> wrongSizedIds = new ArrayList<>();
    for (Map.Entry<TxInboundV2Registry.Key, byte[]> r : received.entrySet()) {
      long receivedSize = TxSubmission2.advertisedTxSize(r.getValue().length);
      long advertisedSize = requested.get(r.getKey()).size();
      if (Math.abs(receivedSize - advertisedSize) > MAX_TX_SIZE_DISCREPANCY) {
        wrongSized.add("received " + receivedSize + " advertised " + advertisedSize);
        wrongSizedIds.add(r.getKey().id());
      }
    }
    if (!wrongSized.isEmpty()) {
      throw PoisonTxIds.offending(
          new TxSubmissionV2ProtocolError(
              TxSubmissionV2ProtocolError.Kind.TX_SIZE_ERROR, String.join(", ", wrongSized)),
          wrongSizedIds);
    }
    return requested;
  }

  /** Buffer or release each checked body, as upstream does. */
  private void deliverChecked(
      TxInboundV2Registry.Peer peer,
      Map<TxInboundV2Registry.Key, TxSubmission2Message.TxIdAndSize> requested,
      Map<TxInboundV2Registry.Key, byte[]> received,
      Map<TxInboundV2Registry.Key, Integer> receivedArms) {
    int penalty = 0;
    for (TxInboundV2Registry.Key k : requested.keySet()) {
      requestedHere.remove(k);
      byte[] tx = received.get(k);
      if (tx == null) {
        registry.omit(peer, k); // allowed; the claim is released for the other advertisers
        ackedPending.remove(k);
        penalty++;
        continue;
      }
      boolean inMempool = owner(() -> consumer.hasTx(k.id()));
      if (registry.deliver(peer, k, inMempool) == TxInboundV2Registry.Delivery.BUFFERED) {
        buffered.put(k, tx);
        bufferedArm.put(k, receivedArms.get(k));
      } else {
        ackedPending.remove(k);
        penalty++; // a late body (State.hs:1286-1365; Registry.hs applyReceivedTxsImp)
      }
    }
    if (penalty > 0) {
      registry.applyEvents(peer, 0, penalty);
    }
  }

  // ----- waiting -----------------------------------------------------------------------------

  /** How long to park with nothing outstanding: the gate, a claim, a bump or a give-up. */
  private long waitNanos(TxInboundV2Registry.Peer peer) {
    long best = SLICE_NANOS;
    long gate = registry.gateWaitNanos(peer);
    if (gate > 0) {
      best = Math.min(best, gate);
    }
    List<TxInboundV2Registry.Key> pending = new ArrayList<>();
    long now = System.nanoTime();
    for (Slot s : unacked) {
      pending.add(s.key());
      long giveUp = s.since() + server.responseNanos() - now;
      if (giveUp > 0
          && !buffered.containsKey(s.key())
          && !requestedHere.containsKey(s.key())
          && !registry.ackable(peer, s.key())) {
        best = Math.min(best, giveUp); // a txid in flight elsewhere: when it is given up
      }
    }
    long wake = registry.nextWakeNanos(peer, pending, buffered.keySet());
    if (wake > 0) {
      best = Math.min(best, wake);
    }
    return Math.max(1, best);
  }

  /** Park until the shared state moves or {@code nanos}; {@code false} when the session ended. */
  private boolean await(long generation, long nanos) {
    if (!server.channelOpen()) {
      return false;
    }
    try {
      registry.awaitChange(generation, nanos);
      return server.channelOpen();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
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
