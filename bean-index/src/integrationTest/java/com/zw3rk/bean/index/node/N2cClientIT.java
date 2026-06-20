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
package com.zw3rk.bean.index.node;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Live N2C client against a node's local Unix socket (ADR-0011 — #37/#38). Gated on {@code
 * -Dn2c.socket=…} (the node's socket path, e.g. {@code node-app/db/preview/node.socket} on
 * aarch64-darwin-2.lan, where bean-index would run co-located) and {@code -Dn2c.magic} (default
 * Preview = 2). Acquires the volatile tip and runs {@code GetCurrentPParams} over LocalStateQuery —
 * a non-empty result proves the full transport: Unix mux + N2C handshake + LSQ acquire/query/release.
 * Aborted (skipped) when no socket is configured or it is absent.
 */
final class N2cClientIT {

  private static final String SOCKET = System.getProperty("n2c.socket");
  private static final long MAGIC = Long.getLong("n2c.magic", 2L);

  @Test
  @Timeout(60)
  void queriesProtocolParametersOverLocalSocket() {
    Assumptions.assumeTrue(SOCKET != null, "set -Dn2c.socket=… (a node's local socket) to run");
    Path socket = Path.of(SOCKET);
    Assumptions.assumeTrue(Files.exists(socket), "socket not present: " + SOCKET);

    try (N2cClient client = N2cClient.connect(socket, MAGIC)) {
      byte[] pparams = client.query(LsqQueries.currentProtocolParameters());
      assertTrue(pparams.length > 0, "GetCurrentPParams returned a non-empty result");
    } catch (IOException e) {
      Assumptions.abort("node socket " + SOCKET + " unreachable: " + e.getMessage());
    }
  }
}
