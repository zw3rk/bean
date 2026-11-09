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
package com.zw3rk.bean.network.protocols.api;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/**
 * An owner-neutral handle to one inbound Node-to-Node listener and all responder sessions it owns.
 *
 * <p>The implementation owns its listening socket, bearers, muxes, responder tasks, and shutdown.
 * None of those mutable implementation objects crosses this boundary. Consumers inspect immutable
 * snapshots and drain copied events. Closing the handle is idempotent and tears down every active
 * responder session.
 */
public interface N2nResponderSession extends AutoCloseable {

  /** Start accepting connections exactly once. */
  void start();

  /** The bound TCP port (including the kernel-assigned value when configured with port zero). */
  int port();

  /** A point-in-time, immutable connection/resource snapshot. */
  Snapshot snapshot();

  /** Poll one copied event, waiting for at most {@code timeout}. A zero timeout is non-blocking. */
  Optional<Event> poll(Duration timeout) throws InterruptedException;

  /**
   * Set the soft limit for future connections; must be in {@code [1, snapshot().maxConnections()]}.
   */
  void setConnectionLimit(int limit);

  /**
   * Ask the listener to close active connections until at most {@code target} remain.
   *
   * @return the number of connections selected for asynchronous closure
   */
  int shedTo(int target);

  /** Whether this handle has been closed. */
  boolean isClosed();

  /** Idempotently stop accepting and close every owned connection. */
  @Override
  void close();

  /**
   * Listener resource state. {@code droppedEvents} makes bounded-queue loss explicit rather than
   * silently pretending an observer kept up.
   */
  record Snapshot(
      int activeConnections,
      int maxConnections,
      int effectiveConnectionLimit,
      long droppedEvents,
      boolean running) {
    public Snapshot {
      if (maxConnections < 1) {
        throw new IllegalArgumentException("maxConnections must be positive");
      }
      if (activeConnections < 0 || activeConnections > maxConnections) {
        throw new IllegalArgumentException("activeConnections must be within the hard limit");
      }
      if (effectiveConnectionLimit < 1 || effectiveConnectionLimit > maxConnections) {
        throw new IllegalArgumentException(
            "effectiveConnectionLimit must be within the hard limit");
      }
      if (droppedEvents < 0) {
        throw new IllegalArgumentException("droppedEvents must be non-negative");
      }
    }
  }

  /** A facade-owned chain point. Hash bytes are owned and copied on both ingress and access. */
  record Point(long slot, byte[] hash) {
    public Point {
      Objects.requireNonNull(hash, "hash");
      if (slot < -1 || (slot == -1 && hash.length != 0)) {
        throw new IllegalArgumentException("origin must be slot -1 with an empty hash");
      }
      if (slot >= 0 && hash.length != 32) {
        throw new IllegalArgumentException("a concrete point must have a 32-byte hash");
      }
      hash = hash.clone();
    }

    public static Point origin() {
      return new Point(-1, new byte[0]);
    }

    public static Point at(long slot, byte[] hash) {
      if (slot < 0) {
        throw new IllegalArgumentException("concrete point slot must be non-negative");
      }
      return new Point(slot, hash);
    }

    public boolean isOrigin() {
      return slot == -1;
    }

    /** Return a copy; callers never borrow the session's backing bytes. */
    @Override
    public byte[] hash() {
      return hash.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Point point && slot == point.slot && Arrays.equals(hash, point.hash);
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(slot) + Arrays.hashCode(hash);
    }
  }

  /** A facade-owned chain tip. */
  record Tip(Point point, long blockNumber) {
    public Tip {
      Objects.requireNonNull(point, "point");
      if (blockNumber < 0 && !point.isOrigin()) {
        throw new IllegalArgumentException("concrete tip block number must be non-negative");
      }
    }
  }

  /** A raw, era-tagged ChainSync header associated with its point. */
  record Header(Point point, byte[] rawCbor) {
    public Header {
      Objects.requireNonNull(point, "point");
      Objects.requireNonNull(rawCbor, "rawCbor");
      rawCbor = rawCbor.clone();
    }

    /** Return a copy; callers never borrow the session's backing bytes. */
    @Override
    public byte[] rawCbor() {
      return rawCbor.clone();
    }
  }

  /** Immutable events emitted by a responder session. */
  sealed interface Event {
    Instant at();

    record Connected(String peer, Instant at) implements Event {
      public Connected {
        requireText(peer, "peer");
        Objects.requireNonNull(at, "at");
      }
    }

    record Disconnected(String peer, Instant at) implements Event {
      public Disconnected {
        requireText(peer, "peer");
        Objects.requireNonNull(at, "at");
      }
    }

    record HeaderServed(String peer, Point point, Instant at) implements Event {
      public HeaderServed {
        requireText(peer, "peer");
        Objects.requireNonNull(point, "point");
        Objects.requireNonNull(at, "at");
      }
    }

    record Transaction(byte[] rawCbor, Instant at) implements Event {
      public Transaction {
        Objects.requireNonNull(rawCbor, "rawCbor");
        Objects.requireNonNull(at, "at");
        rawCbor = rawCbor.clone();
      }

      /** Return a copy; callers never borrow the session's backing bytes. */
      @Override
      public byte[] rawCbor() {
        return rawCbor.clone();
      }
    }

    record Violation(String peer, ViolationKind kind, String detail, Instant at) implements Event {
      public Violation {
        requireText(peer, "peer");
        Objects.requireNonNull(kind, "kind");
        requireText(detail, "detail");
        Objects.requireNonNull(at, "at");
      }
    }

    /** The listener and every responder task/resource have stopped. */
    record Closed(Instant at) implements Event {
      public Closed {
        Objects.requireNonNull(at, "at");
      }
    }

    private static void requireText(String value, String field) {
      if (value == null || value.isBlank()) {
        throw new IllegalArgumentException(field + " must not be blank");
      }
    }
  }

  /** Stable responder-side violation buckets; implementation exception classes do not leak. */
  enum ViolationKind {
    MALFORMED_CBOR,
    OVER_DEPTH_CBOR,
    PROTOCOL_STATE,
    OVERSIZED_FRAME,
    /** The version handshake was refused (no common version, magic mismatch, downgrade). */
    HANDSHAKE_REFUSED,
    /** An inbound header failed KES / VRF / operational-certificate validation. */
    HEADER_CRYPTO
  }
}
