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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * #130: a peer whose handshake is refused for a wrong-network / version-data mismatch must be
 * <b>banned on the first refusal</b> and never re-dialed — not treated as a routine reconnectable
 * disconnect. Live RCA (lode/research/consensus/forge-on-fork-stall.md): a Preview-registered DNS
 * relay actually serving preprod ({@code 195.90.214.121:3001}) refused our magic=2 handshake 16× in
 * a 59-min run because ledger-peer churn kept re-selecting it; that adoption-error/reconnect churn
 * is the dominant trigger of the residual forge-loop freeze (#129).
 *
 * <p>Drives {@link MultiPeerFollower#runPeer} with a factory that throws {@link
 * WrongNetworkPeerException} on every connect. The {@code running} supplier stays true (capped only
 * as a test safety net at 50), so the <em>old</em> behaviour — treating the refusal as a routine
 * reconnectable disconnect — would re-dial up to the cap; the ban must stop it after exactly one
 * connect. In-package (like {@link MultiPeerFollowerTest}) to drive {@code runPeer}/{@code
 * registry()} directly.
 */
final class Regression_130_wrong_network_peer_banned {

  @Test
  @Timeout(10)
  void wrongNetworkPeerIsBannedAfterOneRefusalAndNeverReconnected(@TempDir Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    String reason =
        "Refused(v11): version data mismatch: NodeToNodeVersionData {networkMagic = NetworkMagic"
            + " {unNetworkMagic = 1}, ...} /= NodeToNodeVersionData {networkMagic = ... = 2}";

    AtomicInteger connects = new AtomicInteger();
    MultiPeerFollower.PeerSessionFactory wrongNetwork =
        address -> {
          connects.incrementAndGet();
          throw new WrongNetworkPeerException(address, reason);
        };

    MultiPeerFollower follower =
        new MultiPeerFollower(
            db,
            new ReorgCoordinator(db, new NoopSink()),
            new MultiPeerSelection(ChainOrder.conway()),
            validatorFactory(),
            8,
            wrongNetwork,
            Point.ORIGIN,
            0L);

    // running stays "true" up to a generous safety cap: only the BAN should stop the reconnect loop.
    follower.runPeer("badpeer", () -> connects.get() < 50);

    assertEquals(
        1, connects.get(), "a wrong-network peer is banned on first refusal and never reconnected");
    assertTrue(follower.registry().isBanned("badpeer"), "the peer is recorded as banned");
  }

  private static Supplier<PeerHeaderValidator> validatorFactory() {
    return () ->
        new PeerHeaderValidator(
            new PraosNonces(
                new Nonce(filled(0x01)),
                new Nonce(filled(0x02)),
                new Nonce(filled(0x03)),
                new Nonce(filled(0x04)),
                new Nonce(filled(0x05))),
            0L,
            new HashMap<>(),
            -1L,
            Map.of(),
            EpochSchedule.forNetwork("preview"),
            100L,
            (raw, nonce, sigma, lead, vrfHash) -> true,
            2160);
  }

  private static byte[] filled(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A ledger sink that does nothing — the ban fires before any block is applied. */
  private static final class NoopSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }
}
