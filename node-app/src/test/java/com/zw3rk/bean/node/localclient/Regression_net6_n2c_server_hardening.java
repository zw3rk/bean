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

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.mux.SduHeader;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * NET-6: the N2C server runs responders only and evicts silent connections. Without the fix the mux
 * served both directions (an M=1 SDU parked in a never-read initiator channel) and a client that
 * went silent after connecting held one of the 64 slots forever.
 */
final class Regression_net6_n2c_server_hardening {

  private static Path socketPath() {
    return Path.of("/tmp", "cb-n2c-net6-" + System.nanoTime() + ".sock");
  }

  /** Read one byte with a deadline; returns -1 on EOF, -2 on deadline expiry. */
  private static int readByteBy(long deadlineMillis, SocketChannel channel) throws Exception {
    ByteBuffer one = ByteBuffer.allocate(1);
    while (System.currentTimeMillis() < deadlineMillis) {
      one.clear();
      int read = channel.read(one);
      if (read != 0) {
        return read;
      }
      Thread.sleep(25);
    }
    return -2;
  }

  @Test
  @Timeout(30)
  void initiatorDirectionSduTearsTheConnectionDown() throws Exception {
    Path socket = socketPath();
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    try (NodeToClientServer server = new NodeToClientServer(socket, 42, mempool)) {
      server.start();
      try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
        channel.connect(UnixDomainSocketAddress.of(socket));
        channel.configureBlocking(false);
        // An initiator-direction SDU for LocalTxSubmission: nothing on this side reads it. Only
        // its header goes out: the mux refuses the M-bit from the header alone, before it reads
        // or allocates the payload, so payload bytes would sit unread in the server's receive
        // queue when it closes. Linux then reports the close to this side as ECONNRESET, not EOF
        // (af_unix unix_release_sock), and a payload write can also race the close (EPIPE) —
        // the CI failure at the read below. The pre-fix server never tears down on the header
        // (it waits for the payload, then parks it), so this still tells the two apart.
        byte[] header = new SduHeader(0, 6, true, 4).encode();
        channel.write(ByteBuffer.wrap(header));
        int outcome = readByteBy(System.currentTimeMillis() + 5_000, channel);
        assertEquals(
            -1, outcome, "an M=1 SDU must tear the N2C connection down instead of buffering");
      }
    } finally {
      java.nio.file.Files.deleteIfExists(socket);
    }
  }

  @Test
  @Timeout(30)
  void silentConnectionIsEvictedAfterTheIdleTimeout() throws Exception {
    Path socket = socketPath();
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    try (NodeToClientServer server = new NodeToClientServer(socket, 42, mempool)) {
      server.idleTimeoutMillis(200);
      server.start();
      try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
        channel.connect(UnixDomainSocketAddress.of(socket));
        channel.configureBlocking(false);
        // Connect and go silent (no handshake): the old server held the slot until the 10 s
        // handshake watchdog; the idle eviction must close it far sooner.
        int outcome = readByteBy(System.currentTimeMillis() + 5_000, channel);
        assertEquals(-1, outcome, "a silent N2C connection must be evicted after the idle timeout");
      }
    } finally {
      java.nio.file.Files.deleteIfExists(socket);
    }
  }
}
