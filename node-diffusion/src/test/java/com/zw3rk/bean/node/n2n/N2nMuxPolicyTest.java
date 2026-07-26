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
package com.zw3rk.bean.node.n2n;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxBearer;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.SduHeader;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Minimal mux protocol policies for the two outbound N2N surfaces. */
final class N2nMuxPolicyTest {

  @Test
  void followAllowsOnlyItsNegotiatedMiniProtocols() {
    assertEquals(
        Set.of(
            MiniProtocolId.HANDSHAKE.number(),
            MiniProtocolId.CHAIN_SYNC.number(),
            MiniProtocolId.BLOCK_FETCH.number(),
            MiniProtocolId.KEEP_ALIVE.number()),
        N2nFollowSessions.ALLOWED_PROTOCOLS);
  }

  @Test
  void peerDiscoveryAllowsOnlyHandshakeAndPeerSharing() {
    assertEquals(
        Set.of(MiniProtocolId.HANDSHAKE.number(), MiniProtocolId.PEER_SHARING.number()),
        PeerDiscovery.ALLOWED_PROTOCOLS);
  }

  @Test
  @Timeout(10)
  void followRejectsWrongDirectionAndUnusedN2nProtocols() {
    assertProtocolRejected(N2nFollowSessions.ALLOWED_PROTOCOLS, 5);
    assertProtocolRejected(
        N2nFollowSessions.ALLOWED_PROTOCOLS, MiniProtocolId.PEER_SHARING.number());
  }

  @Test
  @Timeout(10)
  void peerDiscoveryRejectsWrongDirectionAndUnusedN2nProtocols() {
    assertProtocolRejected(PeerDiscovery.ALLOWED_PROTOCOLS, 5);
    assertProtocolRejected(PeerDiscovery.ALLOWED_PROTOCOLS, MiniProtocolId.CHAIN_SYNC.number());
  }

  private static void assertProtocolRejected(Set<Integer> allowed, int rejectedProtocol) {
    OneFrameBearer bearer =
        new OneFrameBearer(new SduHeader(0, rejectedProtocol, false, 0).encode());
    Mux mux = new Mux(bearer, 0, allowed);
    mux.start();

    assertThrows(
        MuxException.class,
        () -> mux.channel(MiniProtocolId.HANDSHAKE).receive(reader -> reader.readUInt()));
  }

  private static final class OneFrameBearer implements MuxBearer {
    private final byte[] frame;
    private final CountDownLatch closed = new CountDownLatch(1);
    private int offset;

    OneFrameBearer(byte[] frame) {
      this.frame = frame;
    }

    @Override
    public void readFully(byte[] destination, int destinationOffset, int length) {
      if (offset + length > frame.length) {
        try {
          closed.await();
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
        throw new MuxException("bearer drained");
      }
      System.arraycopy(frame, offset, destination, destinationOffset, length);
      offset += length;
    }

    @Override
    public void writeFully(byte[] source, int sourceOffset, int length) {}

    @Override
    public void close() {
      closed.countDown();
    }
  }
}
