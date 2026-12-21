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
package com.zw3rk.bean.network.protocols.objectdiffusion;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.ProtocolViolationType;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * The <b>inbound (client/initiator)</b> side of ObjectDiffusion: pulls ids and objects from the
 * peer with pipelined requests, ported from upstream {@code objectDiffusionInbound} (consensus
 * {@code MiniProtocol/ObjectDiffusion/Inbound.hs}, itself modeled on TxSubmission inbound).
 *
 * <p>State mirrors upstream {@code InboundSt}: {@code numIdsInFlight + outstandingFifo.size()}
 * never exceeds {@code maxUnacked} (the ids-request size is clamped to the remaining headroom),
 * objects are added to the pool in announcement order (the longest ready prefix of the
 * outstanding FIFO), and ids already in the pool are pre-acknowledged without being requested.
 * Re-announcement of an id still in the FIFO is {@code ProtocolErrorObjectIdsAlreadyKnown}; a
 * re-announcement after acknowledgement is idempotent — the pool check pre-acknowledges it
 * again and nothing is stored twice.
 *
 * <p>All four upstream {@code ObjectDiffusionInboundError} checks throw {@link
 * ObjectDiffusionProtocolException} with the matching {@link Kind}: the driver records a
 * {@link ProtocolViolation}, closes the whole mux (the only peer-visible teardown a {@link
 * MuxChannel} has) and propagates the exception. A peer that simply goes away ({@link
 * MuxException}) ends {@link #run()} cleanly.
 *
 * @param <I> the object-identifier type
 * @param <O> the object type
 */
public final class ObjectDiffusionInbound<I, O> {

  /** The receiving pool (upstream {@code ObjectPoolWriter}). */
  public interface PoolWriter<I, O> {
    /** The id of a received object. */
    I idOf(O object);

    /** Whether the pool already holds {@code id} (pre-acknowledge, don't re-request). */
    boolean hasObject(I id);

    /** Add newly collected objects (announcement order); never called with duplicates. */
    void addObjects(List<O> objects);
  }

  /** An expected pipelined reply, in send order. */
  private sealed interface Expected<I> {
    record Ids<I>(boolean blocking, int reqCount) implements Expected<I> {}

    record Objs<I>(Set<I> requestedIds) implements Expected<I> {}
  }

  private final MuxChannel channel;
  private final ObjectDiffusion.Codec<I, O> codec;
  private final ObjectDiffusion.Caps caps;
  private final PoolWriter<I, O> writer;
  private final String peer;
  private final ProtocolViolationLog violations;
  private final BooleanSupplier terminateRequested;
  /** M-1 shortWait: deadline for non-blocking/object replies (upstream {@code shortWait} 10 s). */
  private final long shortWaitNanos;

  /** Upstream {@code shortWait} default for {@code StObjects}/{@code StNonBlocking} (10 s). */
  public static final long DEFAULT_SHORT_WAIT_NANOS = 10_000_000_000L;

  // InboundSt (upstream): all guarded by this driver's single thread.
  private int numIdsInFlight;
  private final Deque<I> outstandingFifo = new ArrayDeque<>();
  private final Set<I> canRequestNext = new LinkedHashSet<>();
  /** Downloaded-or-skipped ids awaiting acknowledgement; empty = already in pool (skip). */
  private final Map<I, Optional<O>> pendingObjects = new LinkedHashMap<>();
  private int numToAckOnNextReq;
  private final Deque<Expected<I>> expected = new ArrayDeque<>();

  public ObjectDiffusionInbound(
      MuxChannel channel,
      ObjectDiffusion.Codec<I, O> codec,
      ObjectDiffusion.Caps caps,
      PoolWriter<I, O> writer,
      String peer,
      ProtocolViolationLog violations,
      BooleanSupplier terminateRequested) {
    this.channel = Objects.requireNonNull(channel, "channel");
    this.codec = Objects.requireNonNull(codec, "codec");
    this.caps = Objects.requireNonNull(caps, "caps");
    this.writer = Objects.requireNonNull(writer, "writer");
    this.peer = Objects.requireNonNull(peer, "peer");
    this.violations = Objects.requireNonNull(violations, "violations");
    this.terminateRequested =
        terminateRequested == null ? () -> false : terminateRequested;
    this.shortWaitNanos = DEFAULT_SHORT_WAIT_NANOS;
  }

  /** As the primary constructor with an explicit {@code shortWaitNanos} (tests shrink it). */
  public ObjectDiffusionInbound(
      MuxChannel channel,
      ObjectDiffusion.Codec<I, O> codec,
      ObjectDiffusion.Caps caps,
      PoolWriter<I, O> writer,
      String peer,
      ProtocolViolationLog violations,
      BooleanSupplier terminateRequested,
      long shortWaitNanos) {
    this.channel = Objects.requireNonNull(channel, "channel");
    this.codec = Objects.requireNonNull(codec, "codec");
    this.caps = Objects.requireNonNull(caps, "caps");
    this.writer = Objects.requireNonNull(writer, "writer");
    this.peer = Objects.requireNonNull(peer, "peer");
    this.violations = Objects.requireNonNull(violations, "violations");
    this.terminateRequested =
        terminateRequested == null ? () -> false : terminateRequested;
    if (shortWaitNanos <= 0) {
      throw new IllegalArgumentException("shortWaitNanos must be positive");
    }
    this.shortWaitNanos = shortWaitNanos;
  }

  /** Convenience form: no violations sink needed beyond the shared log, never terminates. */
  public ObjectDiffusionInbound(
      MuxChannel channel,
      ObjectDiffusion.Codec<I, O> codec,
      ObjectDiffusion.Caps caps,
      PoolWriter<I, O> writer,
      String peer) {
    this(channel, codec, caps, writer, peer, ProtocolViolationLog.shared(), null);
  }

  /** Ids currently announced-but-unacknowledged (diagnostics/tests). */
  public int outstandingCount() {
    return outstandingFifo.size();
  }

  /**
   * Run the pull loop until {@link #terminateRequested} (drain pipelined replies, then {@code
   * MsgDone}), the channel closes, or a protocol violation tears the connection down.
   *
   * @throws ObjectDiffusionProtocolException on any of the four inbound protocol errors
   * @throws ProtocolException on an out-of-state or malformed message
   */
  public void run() {
    try {
      send(new ObjectDiffusion.Init<>());
      runLoop();
    } catch (ObjectDiffusionProtocolException violation) {
      fail(ProtocolViolationType.PROTOCOL_STATE, violation.getMessage());
      throw violation;
    } catch (CborException malformed) {
      ProtocolException wrapped = new ProtocolException("malformed ObjectDiffusion CBOR", malformed);
      fail(ProtocolViolationType.MALFORMED_CBOR, wrapped.getMessage());
      throw wrapped;
    } catch (ProtocolException violation) {
      fail(ProtocolViolationType.PROTOCOL_STATE, violation.getMessage());
      throw violation;
    } catch (MuxException peerGone) {
      // The mux/bearer went away under us (peer disconnect or our own close): clean end.
    }
  }

  private void fail(ProtocolViolationType type, String detail) {
    violations.record(new ProtocolViolation(peer, type, detail));
    channel.mux().close();
  }

  private void runLoop() {
    while (true) {
      if (terminateRequested.getAsBoolean()) {
        drain();
        // NEW HIGH-1: never send MsgDone while the server still holds agency. If drain()
        // timed out on shortWait, receiveFor closed the mux and the channel is no longer
        // open — sending [5] then would be an out-of-state message on a dead agency.
        if (channel.isOpen()) {
          try {
            send(new ObjectDiffusion.Done<>());
          } catch (MuxException peerGone) {
            // Nothing left to notify.
          }
        }
        return;
      }
      if (!canRequestNext.isEmpty()) {
        // Pipelined objects request, then (headroom permitting) a pipelined ids request.
        List<I> toRequest =
            canRequestNext.stream().limit(caps.maxObjsReq()).toList();
        canRequestNext.removeAll(toRequest);
        send(new ObjectDiffusion.RequestObjects<>(toRequest));
        expected.addLast(new Expected.Objs<>(new HashSet<>(toRequest)));
        int n = numIdsToReq();
        if (n > 0) {
          sendIdsRequest(false, n);
        }
      } else if (expected.isEmpty()) {
        // Nothing in flight and nothing requestable: blocking ids request (upstream). The
        // defensive non-blocking fallback covers a FIFO that is non-empty here, which the
        // upstream asserts cannot happen; a non-blocking request is protocol-legal then.
        int n = numIdsToReq();
        if (n <= 0) {
          throw new ProtocolException(
              "ObjectDiffusion inbound cannot make progress: pipeline full with nothing"
                  + " requestable (maxUnacked=" + caps.maxUnacked() + ")");
        }
        sendIdsRequest(outstandingFifo.isEmpty(), n);
      }
      collectOne();
    }
  }

  /** Headroom-clamped ids-request size: {@code min(maxIdsReq, maxUnacked - fifo - inFlight)}. */
  private int numIdsToReq() {
    return Math.min(
        caps.maxIdsReq(), caps.maxUnacked() - outstandingFifo.size() - numIdsInFlight);
  }

  private void sendIdsRequest(boolean blocking, int n) {
    send(new ObjectDiffusion.RequestObjectIds<>(blocking, numToAckOnNextReq, n));
    numIdsInFlight += n;
    numToAckOnNextReq = 0;
    expected.addLast(new Expected.Ids<>(blocking, n));
  }

  private void drain() {
    while (!expected.isEmpty()) {
      try {
        receiveReply();
      } catch (MuxException peerGone) {
        expected.clear();
        return;
      }
    }
  }

  private void collectOne() {
    Expected<I> head = expected.peekFirst();
    ObjectDiffusion<I, O> msg = receiveFor(head);
    if (msg instanceof ObjectDiffusion.ReplyObjectIds<I, O> reply) {
      if (!(head instanceof Expected.Ids<?> ids)) {
        throw new ProtocolException("ObjectDiffusion: unexpected MsgReplyObjectIds (none expected)");
      }
      expected.pollFirst();
      onReplyObjectIds(ids.reqCount(), reply.ids(), ids.blocking());
      return;
    }
    if (msg instanceof ObjectDiffusion.ReplyObjects<I, O> reply) {
      if (!(head instanceof Expected.Objs<?> objs)) {
        throw new ProtocolException("ObjectDiffusion: unexpected MsgReplyObjects (none expected)");
      }
      expected.pollFirst();
      @SuppressWarnings("unchecked")
      Set<I> requestedIds = ((Expected.Objs<I>) objs).requestedIds();
      onReplyObjects(requestedIds, reply.objects());
      return;
    }
    throw new ProtocolException("ObjectDiffusion inbound: unexpected message from server: " + msg);
  }

  /**
   * Consume one pipelined reply on the drain path, validated against {@code head} exactly like
   * {@link #collectOne()} (M-5): an out-of-state message during drain is a protocol error, not
   * silently dropped.
   */
  private void receiveReply() {
    Expected<I> head = expected.peekFirst();
    if (head == null) {
      return;
    }
    ObjectDiffusion<I, O> msg = receiveFor(head);
    if (msg instanceof ObjectDiffusion.ReplyObjectIds<I, O> reply
        && head instanceof Expected.Ids<?> ids) {
      expected.pollFirst();
      onReplyObjectIds(ids.reqCount(), reply.ids(), ids.blocking());
      return;
    }
    if (msg instanceof ObjectDiffusion.ReplyObjects<I, O> reply
        && head instanceof Expected.Objs<?> objs) {
      expected.pollFirst();
      @SuppressWarnings("unchecked")
      Set<I> requestedIds = ((Expected.Objs<I>) objs).requestedIds();
      onReplyObjects(requestedIds, reply.objects());
      return;
    }
    throw new ProtocolException(
        "ObjectDiffusion inbound (drain): unexpected message for head " + head + ": " + msg);
  }

  private void onReplyObjectIds(int numRequested, List<I> collectedIds, boolean blocking) {
    // Upstream checks, in order: too many, duplicates, already-known.
    if (collectedIds.size() > numRequested) {
      throw new ObjectDiffusionProtocolException(
          ObjectDiffusionProtocolException.Kind.OBJECT_IDS_NOT_REQUESTED,
          "ObjectDiffusion: peer replied with more objectIds than requested: expected "
              + numRequested
              + ", received "
              + collectedIds.size());
    }
    if (blocking && collectedIds.isEmpty()) {
      throw new ProtocolException(
          "codecObjectDiffusion: MsgReplyObjectIds: empty list not permitted for a blocking reply");
    }
    Map<I, Integer> counts = new HashMap<>();
    for (I id : collectedIds) {
      counts.merge(id, 1, Integer::sum);
    }
    Map<I, Integer> duplicates = new LinkedHashMap<>();
    counts.forEach((id, c) -> {
      if (c > 1) {
        duplicates.put(id, c);
      }
    });
    if (!duplicates.isEmpty()) {
      throw new ObjectDiffusionProtocolException(
          ObjectDiffusionProtocolException.Kind.OBJECT_IDS_DUPLICATE,
          "ObjectDiffusion: peer replied with a batch of objectIds containing duplicates: "
              + duplicates);
    }
    Set<I> alreadyKnown = new LinkedHashSet<>();
    for (I id : outstandingFifo) {
      if (counts.containsKey(id)) {
        alreadyKnown.add(id);
      }
    }
    if (!alreadyKnown.isEmpty()) {
      throw new ObjectDiffusionProtocolException(
          ObjectDiffusionProtocolException.Kind.OBJECT_IDS_ALREADY_KNOWN,
          "ObjectDiffusion: peer replied with objectIds already announced and unacknowledged: "
              + alreadyKnown);
    }
    numIdsInFlight -= numRequested;
    preAcknowledge(collectedIds);
  }

  /**
   * Extend the FIFO with freshly announced ids; ids the pool already holds are marked pending-
   * absent and the ready prefix is acknowledged immediately (upstream {@code preAcknowledge}).
   */
  private void preAcknowledge(List<I> collectedIds) {
    if (collectedIds.isEmpty()) {
      return;
    }
    outstandingFifo.addAll(collectedIds);
    for (I id : collectedIds) {
      if (writer.hasObject(id)) {
        pendingObjects.put(id, Optional.empty());
      } else {
        canRequestNext.add(id);
      }
    }
    ackReadyPrefix();
  }

  private void onReplyObjects(Set<I> requestedIds, List<O> collectedObjects) {
    Set<I> obtainedIds = new HashSet<>();
    for (O object : collectedObjects) {
      // M-5: duplicate objects for one requested id are a protocol error (the pending map
      // would silently overwrite the earlier object) — never accept a second copy.
      if (!obtainedIds.add(writer.idOf(object))) {
        throw new ObjectDiffusionProtocolException(
            ObjectDiffusionProtocolException.Kind.OBJECTS_DIFFERENT_THAN_REQUESTED,
            "ObjectDiffusion: peer replied with duplicate objects for id "
                + writer.idOf(object)
                + " (requested "
                + requestedIds.size()
                + " objects, received "
                + collectedObjects.size()
                + ")");
      }
    }
    if (collectedObjects.size() != requestedIds.size()) {
      throw new ObjectDiffusionProtocolException(
          ObjectDiffusionProtocolException.Kind.OBJECTS_DIFFERENT_THAN_REQUESTED,
          "ObjectDiffusion: peer replied with a different number of objects than requested:"
              + " requested "
              + requestedIds.size()
              + ", received "
              + collectedObjects.size());
    }
    if (!obtainedIds.equals(requestedIds)) {
      Set<I> reqNotRecv = new HashSet<>(requestedIds);
      reqNotRecv.removeAll(obtainedIds);
      Set<I> recvNotReq = new HashSet<>(obtainedIds);
      recvNotReq.removeAll(requestedIds);
      throw new ObjectDiffusionProtocolException(
          ObjectDiffusionProtocolException.Kind.OBJECTS_DIFFERENT_THAN_REQUESTED,
          "ObjectDiffusion: peer replied with different objects than requested: requested but"
              + " didn't receive "
              + reqNotRecv
              + "; received but didn't request "
              + recvNotReq);
    }
    for (O object : collectedObjects) {
      pendingObjects.put(writer.idOf(object), Optional.of(object));
    }
    List<O> ready = ackReadyPrefix();
    if (!ready.isEmpty()) {
      writer.addObjects(ready);
    }
  }

  /** Acknowledge the longest FIFO prefix present in {@code pendingObjects}; return its objects. */
  private List<O> ackReadyPrefix() {
    List<O> ready = new java.util.ArrayList<>();
    while (!outstandingFifo.isEmpty() && pendingObjects.containsKey(outstandingFifo.peekFirst())) {
      I id = outstandingFifo.pollFirst();
      Optional<O> object = pendingObjects.remove(id);
      numToAckOnNextReq++;
      object.ifPresent(ready::add);
    }
    return ready;
  }

  private void send(ObjectDiffusion<I, O> message) {
    channel.send(codec.encode(message));
  }

  /**
   * Receive the reply owed for {@code head} (M-1): untimed only for a blocking ids wait
   * (upstream {@code waitForever}); {@code shortWait} for object replies and non-blocking ids
   * replies, so a peer that goes silent on 16/17 while answering KeepAlive cannot park us.
   */
  private ObjectDiffusion<I, O> receiveFor(Expected<I> head) {
    try {
      if (head instanceof Expected.Ids<?> ids && ids.blocking()) {
        return channel.receive(codec::decode);
      }
      return channel.receive(codec::decode, shortWaitNanos);
    } catch (MuxException e) {
      // NEW HIGH-1 (mirroring TxSubmission2Server): a shortWait timeout leaves the channel
      // and mux OPEN with an unread, pinned channel. If we are still open it was a timeout
      // rather than teardown — close the mux so the unresponsive peer is torn down instead
      // of leaking the channel on a live bearer.
      if (channel.isOpen()) {
        channel.mux().close();
      }
      throw e;
    }
  }
}
