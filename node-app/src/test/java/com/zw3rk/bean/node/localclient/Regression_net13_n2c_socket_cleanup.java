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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Mempool;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.nio.channels.ServerSocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * NET-13: pre-bind cleanup unlinks only a stale socket. Without the fix the constructor ran an
 * unconditional delete-if-exists, silently unlinking any regular file or symlink at the socket
 * path; now a non-socket path fails closed and the file is preserved.
 */
final class Regression_net13_n2c_socket_cleanup {

  @Test
  @Timeout(30)
  void regularFileAtSocketPathIsPreservedAndRefused() throws Exception {
    Path dir = Files.createTempDirectory("cb-n2c-net13-");
    Path socket = dir.resolve("node.sock");
    Files.writeString(socket, "operator data");
    try {
      IOException refused =
          assertThrows(
              IOException.class,
              () -> new NodeToClientServer(socket, 42, Mempool.witnessesValid(1 << 20)),
              "a regular file at the socket path must fail closed");
      assertTrue(
          refused.getMessage().contains("non-socket"),
          "refusal names the cause, got: " + refused.getMessage());
      assertEquals(
          "operator data", Files.readString(socket), "the operator's file must be preserved");
    } finally {
      Files.deleteIfExists(socket);
      Files.deleteIfExists(dir);
    }
  }

  @Test
  @Timeout(30)
  void staleSocketAtSocketPathIsReplaced() throws Exception {
    Path dir = Files.createTempDirectory("cb-n2c-net13-stale-");
    Path socket = dir.resolve("node.sock");
    // A stale socket inode left by a previous run: bound, then closed without unlinking.
    try (ServerSocketChannel stale = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
      stale.bind(java.net.UnixDomainSocketAddress.of(socket));
    }
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    try (NodeToClientServer server = new NodeToClientServer(socket, 42, mempool)) {
      server.start();
      assertTrue(Files.exists(socket), "the server binds the stale socket path");
    } finally {
      Files.deleteIfExists(socket);
      Files.deleteIfExists(dir);
    }
  }
}
