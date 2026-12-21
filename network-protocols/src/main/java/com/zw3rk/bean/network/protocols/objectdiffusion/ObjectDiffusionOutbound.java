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
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * The <b>outbound (server/responder)</b> side of ObjectDiffusion: serves ids and objects from a
 * monotonic ticket-cursor view over the local store, ported from upstream {@code
 * objectDiffusionOutbound} (consensus {@code MiniProtocol/ObjectDiffusion/Outbound.hs}).
 *
 * <p>The cursor ({@code lastTicketNo}) only advances when new ids are advertised; acknowledged
 * ids drop off the head of the outstanding FIFO (pre-acknowledgement on every ids request);
 * objects are served from the FIFO itself, so an object can be requested iff it was announced
 * and not yet acknowledged. Blocking ids requests wait on {@link PoolReader#awaitObjectsAfter}
 * — upstream's STM {@code retry} — and loop if the awaited content was garbage-collected before
 * it could be read.
 *
 * <p>All seven upstream {@code ObjectDiffusionOutboundError} checks throw {@link
 * ObjectDiffusionProtocolException} with the matching {@link
 * ObjectDiffusionProtocolException.Kind}, record a {@link ProtocolViolation}, close the mux and
 * propagate: an outbound violation is always the requesting peer's fault, so the connection —
 * never the node — is torn down.
 *
 * @param <I> the object-identifier type
 * @param <O> the object type
 */
public final class ObjectDiffusionOutbound<I, O> {

  /** The serving pool (upstream {@code ObjectPoolReader}); tickets are local, ids global. */
  public interface PoolReader<I, O> {
    /** The global id of a pooled object. */
    I idOf(O object);

    /** The ticket before the first pooled object (upstream {@code oprZeroTicketNo}). */
    long zeroTicket();

    /**
     * Non-blocking snapshot of up to {@code max} objects with ticket strictly greater than
     * {@code ticket}, keyed by ticket (ascending); empty when nothing new is available.
     */
    NavigableMap<Long, O> objectsAfter(long ticket, int max);

    /**
     * Blocking form of {@link #objectsAfter}: wait until at least one object after {@code
     * ticket} exists (or the waiting thread is interrupted / the pool closes and the result is
     * empty). Upstream parity: the STM layer retries until content is signalled.
     */
    NavigableMap<Long, O> awaitObjectsAfter(long ticket, int max) throws InterruptedException;

    /** Whether the pool is closed (C-3): a closed pool ends the outbound loop cleanly. */
    default boolean isClosed() {
      return false;
    }
  }

  private final MuxChannel channel;
  private final ObjectDiffusion.Codec<I, O> codec;
  private final int maxUnacked;
  private final PoolReader<I, O> reader;
  private final String peer;
  private final ProtocolViolationLog violations;

  private final Deque<O> outstandingFifo = new ArrayDeque<>();
  /** H-4 at-most-once: ids already served via MsgRequestObjects and not yet acknowledged. */
  private final Set<I> alreadyRequested = new HashSet<>();
  private long lastTicketNo;

  public ObjectDiffusionOutbound(
      MuxChannel channel,
      ObjectDiffusion.Codec<I, O> codec,
      int maxUnacked,
      PoolReader<I, O> reader,
      String peer,
      ProtocolViolationLog violations) {
    this.channel = Objects.requireNonNull(channel, "channel");
    this.codec = Objects.requireNonNull(codec, "codec");
    if (maxUnacked <= 0) {
      throw new IllegalArgumentException("maxUnacked must be positive");
    }
    this.maxUnacked = maxUnacked;
    this.reader = Objects.requireNonNull(reader, "reader");
    this.peer = Objects.requireNonNull(peer, "peer");
    this.violations = Objects.requireNonNull(violations, "violations");
    this.lastTicketNo = reader.zeroTicket();
  }

  /** Convenience form with the shared violation log. */
  public ObjectDiffusionOutbound(
      MuxChannel channel,
      ObjectDiffusion.Codec<I, O> codec,
      int maxUnacked,
      PoolReader<I, O> reader,
      String peer) {
    this(channel, codec, maxUnacked, reader, peer, ProtocolViolationLog.shared());
  }

  /** Unacknowledged announced objects currently held (diagnostics/tests). */
  public int outstandingCount() {
    return outstandingFifo.size();
  }

  /** The ticket cursor: every object at or below it has been advertised to this peer. */
  public long lastTicketNo() {
    return lastTicketNo;
  }

  /**
   * Serve until {@code MsgDone}, the channel closes, or a protocol violation tears the
   * connection down.
   *
   * @throws ObjectDiffusionProtocolException on any of the seven outbound protocol errors
   * @throws ProtocolException on an out-of-state or malformed message
   */
  public void run() {
    // C-3: peer/mux disconnect closes the channel -> interrupt this thread out of the pool
    // await (the store monitors cannot be woken by channel close alone alone). Unregistered on exit.
    AutoCloseable closeHandle = channel.onClose(Thread.currentThread()::interrupt);
    try {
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
      // Peer disconnect or our own close: clean end.
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } finally {
      try {
        closeHandle.close();
      } catch (Exception ignored) {
        // unregister is best-effort; the listener set is per-channel and dies with the channel
      }
    }
  }

  private void fail(ProtocolViolationType type, String detail) {
    violations.record(new ProtocolViolation(peer, type, detail));
    channel.mux().close();
  }

  private void runLoop() throws InterruptedException {
    ObjectDiffusion<I, O> first = receive();
    if (!(first instanceof ObjectDiffusion.Init)) {
      throw new ProtocolException(
          "ObjectDiffusion outbound: expected MsgInit first, got " + first);
    }
    while (channel.isOpen()) {
      ObjectDiffusion<I, O> msg = receive();
      if (msg instanceof ObjectDiffusion.Done) {
        return;
      }
      if (msg instanceof ObjectDiffusion.RequestObjectIds<I, O> request) {
        if (!onRequestObjectIds(request)) {
          return; // clean C-3 exit: closed channel/pool, never an empty blocking reply
        }
      } else if (msg instanceof ObjectDiffusion.RequestObjects<I, O> request) {
        onRequestObjects(request.ids());
      } else {
        throw new ProtocolException(
            "ObjectDiffusion outbound: unexpected message from client: " + msg);
      }
    }
  }

  /** @return false when the loop must end cleanly (channel closed / pool closed mid-block). */
  private boolean onRequestObjectIds(ObjectDiffusion.RequestObjectIds<I, O> request)
      throws InterruptedException {
    int ack = request.ack();
    int req = request.req();
    // Upstream checks, in order: acked-too-many, too-many-in-flight (pre-ack), then per-kind.
    if (ack > outstandingFifo.size()) {
      throw new ObjectDiffusionProtocolException(
          ObjectDiffusionProtocolException.Kind.ACKED_TOO_MANY_OBJECT_IDS,
          "ObjectDiffusion: peer acknowledged more objectIds than are available to acknowledge");
    }
    if (outstandingFifo.size() - ack + req > maxUnacked) {
      throw new ObjectDiffusionProtocolException(
          ObjectDiffusionProtocolException.Kind.REQUESTED_TOO_MANY_OBJECT_IDS,
          "ObjectDiffusion: peer requested "
              + req
              + " objectIds which would put the total in flight over the limit of "
              + maxUnacked);
    }
    for (int i = 0; i < ack; i++) {
      O polled = outstandingFifo.pollFirst();
      if (polled != null) {
        alreadyRequested.remove(reader.idOf(polled)); // H-4: ack frees the at-most-once slot
      }
    }
    if (request.blocking()) {
      if (req == 0) {
        throw new ObjectDiffusionProtocolException(
            ObjectDiffusionProtocolException.Kind.REQUESTED_NOTHING,
            "ObjectDiffusion: peer requested zero objectIds (blocking)");
      }
      if (!outstandingFifo.isEmpty()) {
        throw new ObjectDiffusionProtocolException(
            ObjectDiffusionProtocolException.Kind.REQUEST_BLOCKING,
            "ObjectDiffusion: peer made a blocking request for more objectIds while"
                + " unacknowledged objectIds remain; it should have used a non-blocking request");
      }
      NavigableMap<Long, O> content = awaitContent(req);
      if (content.isEmpty()) {
        // C-3: channel closed or pool closed while blocked — end the loop WITHOUT sending an
        // (illegal) empty blocking reply on a retired channel.
        return false;
      }
      List<O> fresh = advertise(content);
      send(new ObjectDiffusion.ReplyObjectIds<>(idsOf(fresh)));
    } else {
      if (req == 0 && ack == 0) {
        throw new ObjectDiffusionProtocolException(
            ObjectDiffusionProtocolException.Kind.REQUESTED_NOTHING,
            "ObjectDiffusion: peer requested zero objectIds (non-blocking, no ack)");
      }
      if (outstandingFifo.isEmpty()) {
        throw new ObjectDiffusionProtocolException(
            ObjectDiffusionProtocolException.Kind.REQUEST_NON_BLOCKING,
            "ObjectDiffusion: peer made a non-blocking request for more objectIds while no"
                + " objectIds are outstanding; it should have used a blocking request");
      }
      NavigableMap<Long, O> content = reader.objectsAfter(lastTicketNo, req);
      List<O> fresh = advertise(content == null ? new TreeMap<>() : content);
      send(new ObjectDiffusion.ReplyObjectIds<>(idsOf(fresh)));
    }
    return true;
  }

  /** Block until fresh content exists (looping over GC-raced empty reads, upstream parity).
   * Returns empty only when the channel or pool closed underneath the wait (C-3). */
  private NavigableMap<Long, O> awaitContent(int req) throws InterruptedException {
    while (channel.isOpen() && !reader.isClosed()) {
      NavigableMap<Long, O> content;
      try {
        content = reader.awaitObjectsAfter(lastTicketNo, req);
      } catch (IllegalStateException poolClosed) {
        return new TreeMap<>(); // closed-pool race: clean empty, caller ends the loop
      }
      if (content != null && !content.isEmpty()) {
        return content;
      }
      if (Thread.currentThread().isInterrupted()) {
        throw new InterruptedException();
      }
      if (reader.isClosed()) {
        return new TreeMap<>();
      }
    }
    return new TreeMap<>();
  }

  /** Append freshly advertised objects to the FIFO and advance the ticket cursor. */
  private List<O> advertise(NavigableMap<Long, O> content) {
    List<O> fresh = new ArrayList<>(content.size());
    for (Map.Entry<Long, O> entry : content.entrySet()) {
      fresh.add(entry.getValue());
      lastTicketNo = entry.getKey();
    }
    outstandingFifo.addAll(fresh);
    return fresh;
  }

  private List<I> idsOf(List<O> objects) {
    List<I> ids = new ArrayList<>(objects.size());
    for (O object : objects) {
      ids.add(reader.idOf(object));
    }
    return ids;
  }

  private void onRequestObjects(List<I> requestedIds) {
    if (requestedIds.isEmpty()) {
      throw new ObjectDiffusionProtocolException(
          ObjectDiffusionProtocolException.Kind.REQUESTED_NOTHING,
          "ObjectDiffusion: peer requested zero objects");
    }
    // H-4 at-most-once: re-requesting an already-served (unacked) id is the 10,000x egress
    // amplification vector — refuse it exactly like a never-announced id.
    for (I id : requestedIds) {
      if (alreadyRequested.contains(id)) {
        throw new ObjectDiffusionProtocolException(
            ObjectDiffusionProtocolException.Kind.REQUESTED_UNAVAILABLE_OBJECT,
            "ObjectDiffusion: peer requested an object which is not available (never announced,"
                + " already acknowledged, or already requested): " + requestedIds);
      }
    }
    Set<I> requested = new HashSet<>(requestedIds);
    if (requested.size() != requestedIds.size()) {
      throw new ObjectDiffusionProtocolException(
          ObjectDiffusionProtocolException.Kind.REQUESTED_DUPLICATE_OBJECT,
          "ObjectDiffusion: peer requested the same object twice: " + requestedIds);
    }
    List<O> found = new ArrayList<>();
    for (O object : outstandingFifo) {
      if (requested.contains(reader.idOf(object))) {
        found.add(object);
      }
    }
    if (found.size() != requested.size()) {
      throw new ObjectDiffusionProtocolException(
          ObjectDiffusionProtocolException.Kind.REQUESTED_UNAVAILABLE_OBJECT,
          "ObjectDiffusion: peer requested an object which is not available (never announced,"
              + " already acknowledged, or already requested): " + requestedIds);
    }
    alreadyRequested.addAll(requested);
    send(new ObjectDiffusion.ReplyObjects<>(found));
  }

  private void send(ObjectDiffusion<I, O> message) {
    channel.send(codec.encode(message));
  }

  private ObjectDiffusion<I, O> receive() {
    return channel.receive(codec::decode);
  }
}
