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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pooled, pre-authenticated per-peer BlockFetch connections for the swarm's on-demand body pulls
 * ({@link SwarmBodyFetcher}), #146 P2.2.
 *
 * <p>Each peer host keeps <b>one reusable, handshaked mux</b>: the first body pull dials +
 * handshakes it, and every subsequent pull reuses it — dropping a fresh TCP + handshake round-trip
 * off the diffusion-critical path (the old {@code SwarmBodyFetcher} opened a brand-new 5 s-connect
 * socket per body). BlockFetch is a request/response protocol that returns to idle after each
 * batch, so one mux serves body pulls back-to-back; a per-connection lease keeps exactly one
 * BlockFetch in flight on it (protocol-correct). If a body pull arrives while the pooled mux is
 * busy with another concurrent pull, that caller opens a one-shot transient connection rather than
 * blocking, so pooling never serialises unrelated pulls. A dial uses a <b>sub-second connect
 * timeout</b> so an unreachable peer fails fast into {@link SwarmBodyFetcher}'s parallel fan-out;
 * on any transport error the pooled mux is invalidated and re-dialed on the next pull.
 */
final class SwarmConnectionPool implements SwarmBodyFetcher.PeerBodyFetch, AutoCloseable {

  /** Sub-second connect so an unreachable peer fails fast (was the serial 5 s worst case, #146). */
  private static final int CONNECT_TIMEOUT_MILLIS = 800;

  /**
   * Steady-state read timeout on a pooled mux. {@code 0} disables it (blocking reads): a pooled mux
   * sits idle between on-demand pulls, and a positive socket read-timeout would let the mux ingress
   * reader tear an idle-but-healthy connection down. Liveness of a merely-slow pull is bounded by
   * {@link SwarmBodyFetcher#FETCH_DEADLINE_MILLIS} + the straggler interrupt instead.
   */
  private static final int READ_TIMEOUT_MILLIS = 0;

  private final int peerPort;
  private final long networkMagic;
  private final ConcurrentHashMap<String, PooledConn> byHost = new ConcurrentHashMap<>();
  private final AtomicInteger connectionsOpened = new AtomicInteger();
  private volatile boolean closed;

  SwarmConnectionPool(int peerPort, long networkMagic) {
    this.peerPort = peerPort;
    this.networkMagic = networkMagic;
  }

  /** One reusable, pre-authenticated mux per peer host; the lease serialises its one BlockFetch. */
  private static final class PooledConn {
    private final Semaphore lease = new Semaphore(1);
    private Mux mux; // guarded by `lease`
    private BlockFetchClient blockFetch; // guarded by `lease`
  }

  @Override
  public Optional<byte[]> fetch(String host, Point point) {
    if (closed) {
      return Optional.empty();
    }
    PooledConn conn = byHost.computeIfAbsent(host, h -> new PooledConn());
    if (!conn.lease.tryAcquire()) {
      // The pooled mux is busy with a concurrent pull to the same host — don't block; a one-shot
      // transient connection keeps this pull independent (rare: two body pulls, same host, at
      // once).
      return transientFetch(host, point);
    }
    try {
      if (conn.mux == null || conn.mux.isClosed()) {
        openLocked(conn, host);
      }
      if (conn.blockFetch == null) {
        return Optional.empty(); // dial / handshake failed — the fan-out's other peers cover it
      }
      try {
        return SwarmBodyFetcher.verifiedBody(conn.blockFetch.fetchRange(point, point), point);
      } catch (RuntimeException broken) {
        invalidateLocked(conn); // drop the mux; the next pull re-dials + re-authenticates
        return Optional.empty();
      }
    } finally {
      conn.lease.release();
    }
  }

  /** Dial + handshake a fresh mux into {@code conn} (caller holds the lease). Best-effort. */
  private void openLocked(PooledConn conn, String host) {
    invalidateLocked(conn); // close any stale/closed mux first
    try {
      Mux mux = Mux.connectTcp(host, peerPort, CONNECT_TIMEOUT_MILLIS, READ_TIMEOUT_MILLIS);
      connectionsOpened.incrementAndGet();
      if (!(HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), networkMagic)
          instanceof HandshakeResult.Accepted)) {
        mux.close();
        return;
      }
      conn.mux = mux;
      conn.blockFetch = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
    } catch (RuntimeException unreachable) {
      conn.mux = null;
      conn.blockFetch = null;
    }
  }

  private void invalidateLocked(PooledConn conn) {
    if (conn.mux != null) {
      try {
        conn.mux.close();
      } catch (RuntimeException ignored) {
        // best-effort close of a broken connection
      }
    }
    conn.mux = null;
    conn.blockFetch = null;
  }

  /** A one-shot connection for the contended case: dial, handshake, one pull, close. */
  private Optional<byte[]> transientFetch(String host, Point point) {
    try (Mux mux = Mux.connectTcp(host, peerPort, CONNECT_TIMEOUT_MILLIS, READ_TIMEOUT_MILLIS)) {
      connectionsOpened.incrementAndGet();
      if (!(HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), networkMagic)
          instanceof HandshakeResult.Accepted)) {
        return Optional.empty();
      }
      BlockFetchClient blockFetch = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
      return SwarmBodyFetcher.verifiedBody(blockFetch.fetchRange(point, point), point);
    } catch (RuntimeException peerDownOrNoBody) {
      return Optional.empty();
    }
  }

  /** Total muxes dialed — a test seam proving the pool reuses a connection across pulls (#146). */
  int connectionsOpened() {
    return connectionsOpened.get();
  }

  /** Pooled hosts currently held — a test seam for the RELAY-14 per-host eviction. */
  int pooledHostCount() {
    return byHost.size();
  }

  /**
   * RELAY-14: evict a departed peer's pooled connection. The hot path only {@code
   * computeIfAbsent}s, and {@link #close()} is the only bulk removal, so a sibling that leaves the
   * swarm's discovery set ({@link RelaySwarm#reconcileOnce}) would otherwise leave its pooled mux
   * lingering in {@code byHost} until process close. Remove the mapping first (so no later pull
   * reuses it), then close its mux under the lease when we can take it — so a concurrent pull is
   * not torn mid-fetch — else best-effort close, exactly as {@link #close()} handles the contended
   * case (a mid-flight pull then errors out and fails soft). Idempotent: forgetting an unknown host
   * is a no-op.
   */
  void forget(String host) {
    PooledConn conn = byHost.remove(host);
    if (conn == null) {
      return;
    }
    if (conn.lease.tryAcquire()) {
      try {
        invalidateLocked(conn);
      } finally {
        conn.lease.release();
      }
    } else {
      invalidateLocked(conn);
    }
  }

  @Override
  public void close() {
    closed = true;
    for (PooledConn conn : byHost.values()) {
      // Close even a mid-flight connection: an in-flight pull then errors out and fails soft.
      if (conn.lease.tryAcquire()) {
        try {
          invalidateLocked(conn);
        } finally {
          conn.lease.release();
        }
      } else {
        invalidateLocked(conn);
      }
    }
    byHost.clear();
  }
}
