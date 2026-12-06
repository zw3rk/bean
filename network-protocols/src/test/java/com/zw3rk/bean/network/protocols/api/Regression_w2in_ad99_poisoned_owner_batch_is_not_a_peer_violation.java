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

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.net.Socket;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * AD99: raw bytes come from the OWNER's vote source, not from the peer. An undecodable owner
 * message must be skipped as an owner fault; it used to throw out of {@code next()} into serve()'s
 * violation handler and end every subscriber peer's leios-notify responder.
 */
final class Regression_w2in_ad99_poisoned_owner_batch_is_not_a_peer_violation {

  private static final byte[] POISON = {(byte) 0x81, 0x18, 0x63}; // [99]: unknown key

  private static InboundN2nListener.ChainView emptyChain() {
    return new InboundN2nListener.ChainView() {
      @Override
      public N2nResponderSession.Tip tip() {
        return new N2nResponderSession.Tip(N2nResponderSession.Point.origin(), -1);
      }

      @Override
      public Optional<N2nResponderSession.Point> findIntersect(
          List<N2nResponderSession.Point> points) {
        return Optional.of(N2nResponderSession.Point.origin());
      }

      @Override
      public Optional<N2nResponderSession.Header> nextHeader(N2nResponderSession.Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(N2nResponderSession.Point point) {
        return Optional.empty();
      }
    };
  }

  /** Each subscription yields the poison first, then one real vote, then parks. */
  private record PoisonedThenGood(byte[] good) implements InboundN2nListener.LeiosVoteSource {
    @Override
    public RawSource newSubscription() {
      Deque<byte[]> queue = new ArrayDeque<>(List.of(POISON, good));
      Object park = new Object();
      return () -> {
        byte[] next = queue.pollFirst();
        if (next != null) {
          return next;
        }
        synchronized (park) {
          park.wait();
        }
        throw new IllegalStateException("unreachable");
      };
    }
  }

  private static byte[] flaggedSig() {
    byte[] sig = new byte[48];
    sig[0] = (byte) 0x80;
    return sig;
  }

  @Test
  void poisonIsRefusedByTheCodecItself() {
    // (-) the trigger: this really is undecodable (so the test below discriminates).
    assertThrows(RuntimeException.class, () -> DemoLeiosNotify.decode(POISON));
  }

  @Test
  @Timeout(30)
  void twoSubscribersStillGetTheGoodVoteAfterThePoison() throws Exception {
    // (+) and AD99 regression: the well-formed vote behind the poison is still served to each.
    DemoLeiosNotify.Vote vote = new DemoLeiosNotify.Vote(new byte[32], 7, flaggedSig());
    byte[] good = new DemoLeiosNotify.Votes(List.of(vote)).encode();
    InboundN2nListener.Settings settings =
        new InboundN2nListener.Settings(
                0, 2, 4, false, false, false, true, 32, false, List.of(), false,
                Optional.empty(), Optional.of(new PoisonedThenGood(good)))
            .withBindAddress(java.net.InetAddress.getLoopbackAddress());
    try (N2nResponderSession listener = InboundN2nListener.open(settings, emptyChain())) {
      listener.start();
      for (int peer = 0; peer < 2; peer++) {
        try (Socket socket =
            new Socket(java.net.InetAddress.getLoopbackAddress(), listener.port())) {
          Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
          try {
            mux.start();
            assertInstanceOf(
                HandshakeResult.Accepted.class,
                HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), 2));
            var notify = mux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
            notify.send(new DemoLeiosNotify.RequestNext().encode());
            DemoLeiosNotify reply = DemoLeiosNotify.decode(notify.receiveItem());
            assertInstanceOf(DemoLeiosNotify.Votes.class, reply);
            assertTrue(((DemoLeiosNotify.Votes) reply).votes().contains(vote));
          } finally {
            mux.close();
          }
        }
      }
    }
  }
}
