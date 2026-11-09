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
import static org.junit.jupiter.api.Assertions.assertThrows;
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
 * ZD161: {@code OutboundPeerSessions.connect} split the dial address with no guard, so a
 * malformed entry threw a raw StringIndexOutOfBounds/NumberFormat and was re-dialled forever as
 * an ordinary drop. It is now a named {@code MalformedPeerAddressException} and the multi-peer
 * follower bans the entry after one attempt.
 */
final class Regression_zd161_malformed_peer_address_is_banned {

  @Test
  void wellFormedAddressesParseAsBefore() {
    assertEquals(
        new OutboundPeerSessions.HostPort("relay.example.org", 3001),
        OutboundPeerSessions.parseHostPort("relay.example.org:3001"));
    assertEquals(
        new OutboundPeerSessions.HostPort("[::1]", 3001),
        OutboundPeerSessions.parseHostPort("[::1]:3001"));
  }

  @Test
  void malformedAddressesAreNamedNotRawIndexErrors() {
    String[] malformed = {"nohostport", ":3001", "host:", "host:abc", "host:0", "h:70000"};
    for (String bad : malformed) {
      assertThrows(
          OutboundPeerSessions.MalformedPeerAddressException.class,
          () -> OutboundPeerSessions.parseHostPort(bad),
          bad);
    }
  }

  @Test
  @Timeout(10)
  void aMalformedPeerIsBannedAfterOneAttempt(@TempDir Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    AtomicInteger connects = new AtomicInteger();
    MultiPeerFollower.PeerSessionFactory malformed =
        address -> {
          connects.incrementAndGet();
          OutboundPeerSessions.parseHostPort(address); // what connect() does first
          throw new AssertionError("unreachable");
        };
    MultiPeerFollower follower =
        new MultiPeerFollower(
            db,
            new ReorgCoordinator(db, new NoopSink()),
            new MultiPeerSelection(ChainOrder.conway()),
            validatorFactory(),
            8,
            malformed,
            Point.ORIGIN,
            0L);

    follower.runPeer("no-port-here", () -> connects.get() < 50);

    assertEquals(1, connects.get(), "a malformed address is never re-dialled");
    assertTrue(follower.registry().isBanned("no-port-here"));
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
