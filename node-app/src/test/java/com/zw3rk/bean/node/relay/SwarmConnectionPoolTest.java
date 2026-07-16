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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import java.io.IOException;
import java.net.ServerSocket;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * RELAY-14: {@link SwarmConnectionPool#forget(String)} must evict a departed peer's pooled
 * connection. The hot path only {@code computeIfAbsent}s and {@link SwarmConnectionPool#close()} is
 * the only bulk removal, so before this a sibling that left the swarm's discovery set kept its
 * pooled mux resident until process close ({@link RelaySwarm#reconcileOnce} now calls this on
 * departure). Benign (bounded by fleet size) but a real per-host leak — closed here.
 *
 * <p>Driven purely through the pool's package-private seams ({@link
 * SwarmConnectionPool#pooledHostCount()} / {@link SwarmConnectionPool#forget(String)}) with no live
 * peer: a body pull to a REFUSED port still registers the host in the pool (the {@code
 * computeIfAbsent} precedes the dial — the exact conn that would otherwise linger), so forget's
 * eviction is observable without standing up a RelayServer. RED before the fix: {@code forget} /
 * {@code pooledHostCount} do not exist (compile failure).
 */
final class SwarmConnectionPoolTest {

  private static final long MAGIC = 2L; // Preview

  @Test
  @Timeout(20)
  void forgetEvictsADepartedHostsPooledConnection() throws IOException {
    // A definitely-closed port so the pool's dial is REFUSED fast (immediate RST, not a timeout),
    // yet the host is still registered in byHost because computeIfAbsent runs before the dial.
    int refusedPort;
    try (ServerSocket s = new ServerSocket(0)) {
      refusedPort = s.getLocalPort();
    }

    try (SwarmConnectionPool pool = new SwarmConnectionPool(refusedPort, MAGIC)) {
      assertEquals(0, pool.pooledHostCount(), "a fresh pool holds no connections");

      // A pull registers the host in the pool before dialing; the refused dial then yields no body,
      // but the pooled entry remains — precisely the connection that lingered until process close.
      Optional<byte[]> body = pool.fetch("127.0.0.1", Point.at(1L, new byte[] {1, 2, 3}));
      assertTrue(body.isEmpty(), "a refused dial yields no body");
      assertEquals(1, pool.pooledHostCount(), "the pulled host is pooled (computeIfAbsent)");

      // RELAY-14: forget evicts the departed sibling's pooled connection.
      pool.forget("127.0.0.1");
      assertEquals(0, pool.pooledHostCount(), "forget removed the departed host's pooled conn");

      // Idempotent: forgetting an already-forgotten or never-seen host is a harmless no-op.
      pool.forget("127.0.0.1");
      pool.forget("10.0.0.99");
      assertEquals(0, pool.pooledHostCount(), "forget of an unknown host is a no-op");
    }
  }
}
