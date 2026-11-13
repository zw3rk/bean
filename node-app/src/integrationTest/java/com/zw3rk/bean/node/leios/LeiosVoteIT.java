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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.sodium.Bls12381;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.util.List;
import com.zw3rk.bean.node.LiveNetwork;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Live characterisation of the Leios testnet's <b>committee votes</b>. Drains {@code LeiosNotify}
 * (mux 18), and for each vote asserts the signature is a <b>48-byte BLS12-381 G1 point</b> that
 * {@link Bls12381#g1Uncompress} accepts (on-curve + in the prime-order subgroup) — proving the
 * testnet signs votes with <b>real BLS</b> (min-sig: signatures in G1), not the 64-byte Ed25519 an
 * older source snapshot suggested. bean already has the blst-backed BLS stack to verify them; full
 * verification additionally needs the committee key registry (per {@code voterId}), which the
 * mocked prototype does not expose. Opt-in; skipped if unreachable.
 *
 * <p>Live-network test. Opt-in: set {@code BEAN_IT_LIVE=1} (or {@code -Dcardano.bean.it.live=true},
 * or run {@code make integration-check-live}); otherwise it is skipped. With live mode on it is
 * skipped only if the endpoint is unreachable.
 */
@ExtendWith(LiveNetwork.class)
final class LeiosVoteIT {

  private static final String HOST =
      System.getProperty("leios.relay.host", "leios-node.play.dev.cardano.org");
  private static final int PORT = Integer.getInteger("leios.relay.port", 3001);
  private static final long MAGIC = Long.getLong("leios.relay.magic", 164L);

  @Test
  @Timeout(120)
  void testnetVotesAreRealBls12381G1Signatures() {
    Mux mux;
    try {
      mux = Mux.connectTcp(HOST, PORT, 10_000);
    } catch (RuntimeException unreachable) {
      Assumptions.abort("Leios testnet relay unreachable: " + unreachable.getMessage());
      return;
    }
    java.util.concurrent.atomic.AtomicBoolean live =
        new java.util.concurrent.atomic.AtomicBoolean(true);
    int verified = 0;
    try {
      HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC);
      KeepAliveClient keepAlive = new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));
      keepAlive.probe(0x1234);
      Thread.ofVirtual()
          .start(
              () -> {
                try {
                  while (live.get()) {
                    Thread.sleep(10_000);
                    if (live.get()) {
                      keepAlive.probe(0x1234);
                    }
                  }
                } catch (InterruptedException | RuntimeException ignored) {
                  // connection closed / shutting down
                }
              });
      // The relay gates LeiosNotify behind an established chain-sync.
      ChainSyncClient cs = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
      Tip tip = ((ChainSyncMessage.IntersectFound) cs.findIntersect(List.of(Point.ORIGIN))).tip();
      cs.findIntersect(List.of(tip.point()));
      cs.requestNext();

      MuxChannel notify = mux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
      try {
        for (int i = 0; i < 60 && verified < 1; i++) {
          notify.send(new DemoLeiosNotify.RequestNext().encode());
          if (DemoLeiosNotify.decode(notify.receiveItem()) instanceof DemoLeiosNotify.Votes vs) {
            for (DemoLeiosNotify.Vote v : vs.votes()) {
              assertEquals(48, v.signature().length, "Leios vote sig is 48-byte BLS12-381 G1");
              // Throws if not a valid G1 point in the prime-order subgroup — i.e. a real BLS sig.
              Bls12381.g1Uncompress(v.signature());
              try {
                java.nio.file.Files.write(
                    java.nio.file.Path.of("/tmp/leios-vote-sig.bin"), v.signature());
              } catch (Exception ignore) {
              }
              verified++;
              System.out.printf(
                  "[LeiosVoteIT] vote rb=%s voterId=%d sig is a valid BLS12-381 G1 point%n",
                  java.util.HexFormat.of().formatHex(v.rbHash()).substring(0, 12), v.voterId());
            }
          }
        }
      } catch (RuntimeException relayDropped) {
        // The prototype relay drops connections aggressively; one verified vote is proof enough.
        if (verified == 0) {
          throw relayDropped;
        }
        System.out.println("[LeiosVoteIT] relay dropped after " + verified + " verified vote(s)");
      }
      assertTrue(
          verified > 0, "expected at least one committee vote with a valid BLS G1 signature");
      System.out.println("[LeiosVoteIT] verified " + verified + " votes as real BLS12-381 G1 sigs");
    } finally {
      live.set(false);
      mux.close();
    }
  }
}
