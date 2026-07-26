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

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression for <b>#147</b> (P2.1 — relay governor-driven downstream fan-out). The light relay's
 * outbound downstream set was hard-capped at the old {@code MAX_DIALLED_PEERS = 10}, so a forged
 * block fanned out to a narrow, arbitrary slice of the network (the {@code ext_pulls = 0} /
 * hot-peer-promotion gap in the relay-diffusion CSVs). This pins the fix: the cap is raised past 10
 * (tunable via {@code -Dbean.relay.maxDialledPeers}) so the relay <b>actively dials and serves</b>
 * a wider downstream set — not just the first 10 + passive inbound.
 *
 * <p>Reach, not stake-weighting: genuine stake-weighting needs the ledger's per-pool stake ({@code
 * LedgerPeerSource} → {@code PoolDistribution}), which a crypto-free {@code --relay-mode} relay
 * must not fold. So this delivers the wider active fan-out; the stake-weighted ordering is a
 * follow-up gated on a producer-written peer-snapshot (a {@code LedgerPeerSnapshot} analog) — see
 * the class Javadoc on {@link RelayBootstrapDialer}.
 */
final class Regression_147_relay_fanout {

  private static final long MAGIC = 2L; // Preview

  private static void await(BooleanSupplier cond, long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within " + timeoutMillis + " ms");
      }
      Thread.sleep(20);
    }
  }

  @Test
  void raisedCapAdmitsDownstreamPeersBeyondTheOldTenLimit() {
    // The reach cap was raised past the old hard-coded 10 (default 20, the ouroboros-network relay
    // active target). Below this default the fan-out was structurally narrow.
    assertTrue(
        RelayBootstrapDialer.DEFAULT_MAX_DIALLED_PEERS > 10,
        "the outbound fan-out cap must be raised past the old hard-coded 10");

    // Ten peers already dialled — exactly the old cap. The 11th downstream is the one the narrow
    // fan-out dropped.
    Set<RelayBootstrapDialer.Peer> tenDialled = new HashSet<>();
    for (int i = 1; i <= 10; i++) {
      tenDialled.add(new RelayBootstrapDialer.Peer("198.51.100." + i, 3001));
    }
    RelayBootstrapDialer.Peer eleventh = new RelayBootstrapDialer.Peer("203.0.113.7", 3001);

    // Under the OLD cap of 10 there is no room — the 11th downstream is dropped (the regression).
    assertTrue(
        RelayBootstrapDialer.selectNewPeers(List.of(eleventh), tenDialled, 10).isEmpty(),
        "old cap of 10 leaves no room for an 11th downstream — the narrow-fan-out regression");
    // Under the RAISED cap the relay dials the 11th (and further) downstream — wider fan-out.
    assertEquals(
        List.of(eleventh),
        RelayBootstrapDialer.selectNewPeers(List.of(eleventh), tenDialled, 20),
        "the raised cap dials downstream peers beyond the old-10 limit");
  }

  @Test
  @Timeout(40)
  void activelyDialsAndServesADownstreamBeyondTheOldCap() throws Exception {
    // A "discovered" downstream peer that we reach ONLY by learning its address via PeerSharing and
    // then actively DIALLING out to it (it flips a flag when someone connects + handshakes) — proof
    // the relay serves the wider set outbound, not just passively accepting inbound.
    WindowedChainReader discoveredWindow = new WindowedChainReader(100, 100);
    AtomicBoolean discoveredSawUsConnect = new AtomicBoolean(false);
    try (RelayServer discovered =
        new RelayServer(
            0,
            MAGIC,
            discoveredWindow,
            null,
            (base, p) -> base,
            p -> discoveredSawUsConnect.set(true),
            p -> {})) {
      discovered.start();

      // A bootstrap peer that advertises PeerSharing=1 and hands back the discovered peer's
      // address.
      WindowedChainReader bootWindow = new WindowedChainReader(100, 100);
      try (RelayServer sharer = new RelayServer(0, MAGIC, bootWindow, null)) {
        sharer.servePeerSharing(
            n -> List.of(PeerAddress.of(InetAddress.getLoopbackAddress(), discovered.port())));
        sharer.start();

        // Fill the dialled set to EXACTLY the old cap of 10: the real sharer + 9 unreachable
        // placeholders (TEST-NET-1, RFC 5737 — never dials a real host). The dialled set is seeded
        // from the bootstrap list at construction, so it starts at 10 regardless of whether the
        // placeholders ever connect.
        List<RelayBootstrapDialer.Peer> bootstrap = new ArrayList<>();
        bootstrap.add(new RelayBootstrapDialer.Peer("localhost", sharer.port()));
        for (int i = 1; i <= 9; i++) {
          bootstrap.add(new RelayBootstrapDialer.Peer("192.0.2." + i, 3001));
        }

        WindowedChainReader ourWindow = new WindowedChainReader(100, 100);
        IntFunction<List<PeerAddress>> advertise =
            n -> List.of(PeerAddress.of(InetAddress.getLoopbackAddress(), 3002));
        AtomicBoolean running = new AtomicBoolean(true);
        // The raised cap (20) — under the old cap of 10 the dialled set is already full, so the
        // discovered peer would be dropped and NEVER dialled (passive-only). The raised cap dials +
        // serves it. The discovered peer is an in-process loopback RelayServer, which the #156
        // production dial filter correctly rejects as non-public, so inject a permissive accept-all
        // filter here to isolate the fan-out-cap behaviour under test.
        RelayBootstrapDialer dialer =
            new RelayBootstrapDialer(
                bootstrap, MAGIC, ourWindow, advertise, running::get, 20, addr -> true);
        dialer.start();

        await(discoveredSawUsConnect::get, 30_000);
        assertTrue(
            discoveredSawUsConnect.get(),
            "with the raised cap the relay actively dials + serves a downstream beyond the old-10"
                + " limit");

        running.set(false); // let the dial loops drain
      }
    }
  }
}
