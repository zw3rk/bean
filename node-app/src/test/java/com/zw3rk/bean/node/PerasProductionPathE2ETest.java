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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.consensus.peras.NonPersistentWeightMode;
import com.zw3rk.bean.consensus.peras.PerasBoostedBlock;
import com.zw3rk.bean.consensus.peras.PerasCert;
import com.zw3rk.bean.consensus.peras.PerasCertStore;
import com.zw3rk.bean.consensus.peras.PerasCertVoters;
import com.zw3rk.bean.consensus.peras.PerasCommittee;
import com.zw3rk.bean.consensus.peras.PerasEpochContextResolver;
import com.zw3rk.bean.consensus.peras.PerasMetrics;
import com.zw3rk.bean.consensus.peras.PerasObjectAdmission;
import com.zw3rk.bean.consensus.peras.PerasParams;
import com.zw3rk.bean.consensus.peras.PerasPeerRateLimiter;
import com.zw3rk.bean.consensus.peras.PerasRoundNo;
import com.zw3rk.bean.consensus.peras.PerasVote;
import com.zw3rk.bean.consensus.peras.PerasVoteEligibilityProof;
import com.zw3rk.bean.consensus.peras.PerasVoteVerifier;
import com.zw3rk.bean.consensus.peras.PerasVoteStore;
import com.zw3rk.bean.consensus.peras.PerasWfa;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.PeerConnector;
import com.zw3rk.bean.network.protocols.objectdiffusion.PerasSessionRegistry;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * L-1/C-2 end-to-end production-path proof over real TCP: a {@link RelayServer} inbound listener
 * plus a {@link PeerConnector} dial, with {@code --peras} armed exactly as {@code BootConfigStage}
 * arms it. The handshake must negotiate perasSupport, protocols 16/17 must carry a cert and a
 * vote through the production starters (the {@code [7, payload]} envelope on the wire), the peer
 * gauges must return to zero on disconnect, and a default (non-Peras) dial must keep {@code
 * perasSupport=false} even while the registry is armed (H-5).
 */
final class PerasProductionPathE2ETest {

  private static final long MAGIC = 42L;

  @TempDir Path dir;

  private RelayServer relay;
  private Mux clientMux;
  private PerasDiffusionWiring.Session serverSession;
  private PerasDiffusionWiring.Session clientSession;

  @AfterEach
  void tearDown() {
    if (clientMux != null) {
      clientMux.close();
    }
    if (relay != null) {
      relay.close();
    }
    PerasSessionRegistry.clear();
    if (serverSession != null) {
      serverSession.close();
    }
    if (clientSession != null) {
      clientSession.close();
    }
  }

  private static PerasBoostedBlock boostedAt(long slot) {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) 0xBB);
    return PerasBoostedBlock.ofPoint(slot, hash);
  }

  private static ChainReader emptyReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  private static PerasCommittee committee() {
    byte[] nonce = new byte[32];
    Arrays.fill(nonce, (byte) 0x5A);
    List<PerasWfa.Entry> entries = new ArrayList<>();
    long[] stakes = {1000, 900, 800, 700, 600, 500, 400, 300, 200, 100};
    for (int i = 0; i < stakes.length; i++) {
      byte[] poolId = new byte[28];
      Arrays.fill(poolId, (byte) (i + 1));
      entries.add(
          new PerasWfa.Entry(
              poolId,
              BigInteger.valueOf(stakes[i]),
              BlsVote.publicKey(
                  BlsVote.secretKeyFromSeed(
                      ("peras-p1-test-key-" + i).getBytes(StandardCharsets.US_ASCII)))));
    }
    return PerasCommittee.of(
        10, new Nonce(nonce), entries, 5, NonPersistentWeightMode.SPEC_MODEL);
  }

  private static PerasDiffusionWiring.Session session(
      Path storeDir,
      PerasEpochContextResolver resolver,
      PerasVoteStore.ContextResolver voteContexts)
      throws Exception {
    PerasCertStore certs = PerasCertStore.open(storeDir, PerasParams.DEFAULT_CONSENSUS);
    PerasVoteStore votes =
        new PerasVoteStore(voteContexts, 10_000, 10_000, 1_000_000, new PerasRoundNo(10));
    PerasObjectAdmission admission =
        new PerasObjectAdmission(
            certs,
            votes,
            resolver,
            (ctx, cert) -> true,
            (ctx, vote) -> true,
            new PerasMetrics(),
            () -> new PerasRoundNo(10),
            () -> new PerasRoundNo(0),
            () -> 9_000L,
            new PerasPeerRateLimiter(10_000, 0, () -> 0L),
            null);
    return new PerasDiffusionWiring.Session(certs, votes, admission);
  }

  private static void awaitUntil(String what, BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        fail("timed out waiting for: " + what);
      }
      Thread.sleep(10);
    }
  }

  @Test
  @Timeout(60)
  void certAndVoteExchangeOverRelayServerAndPeerConnector() throws Exception {
    PerasCommittee committee = committee();
    PerasEpochContextResolver.BoundedContext context =
        new PerasEpochContextResolver.BoundedContext(
            10, new PerasRoundNo(1), new PerasRoundNo(1_000_000), committee, 0L, 90L);
    PerasEpochContextResolver resolver = new PerasEpochContextResolver(context);
    PerasVoteStore.ContextResolver voteContexts =
        round -> resolver.resolve(round).resolvedContext().filter(ctx -> ctx.contains(round));

    serverSession = session(dir.resolve("server"), resolver, voteContexts);
    clientSession = session(dir.resolve("client"), resolver, voteContexts);

    byte[] sig = new byte[48];
    Arrays.fill(sig, (byte) 0xA1);
    PerasCert cert =
        new PerasCert(
            new PerasRoundNo(5),
            boostedAt(0),
            new PerasCertVoters(Map.of(0, PerasVoteEligibilityProof.persistent())),
            sig);
    serverSession.certStore().addCert(cert, 1L);
    PerasVote vote =
        PerasVoteVerifier.forgeVoteIfEligible(
                committee,
                0,
                BlsVote.secretKeyFromSeed("peras-p1-test-key-0".getBytes(StandardCharsets.US_ASCII)),
                new PerasRoundNo(5),
                boostedAt(0))
            .orElseThrow();
    assertEquals(PerasVoteStore.Admission.ADMITTED, serverSession.voteStore().admit(vote));

    // BootConfigStage's --peras arming, verbatim shape (registry starters only).
    PerasSessionRegistry.install(
        true,
        mux -> PerasDiffusionWiring.startResponder(mux, serverSession),
        mux -> PerasDiffusionWiring.startInitiator(mux, clientSession, null));

    relay = new RelayServer(0, MAGIC, emptyReader());
    relay.start();

    // C-2 path 4 + path 1: explicit peras offer from PeerConnector, responder from RelayServer.
    PeerConnector.Connected connected =
        PeerConnector.connect("127.0.0.1", relay.port(), 5_000, MAGIC, true, 0, true);
    clientMux = connected.mux();
    assertTrue(
        connected.accepted().acceptedPerasSupport(), "handshake must negotiate perasSupport");
    // NodeFollower's production line:
    PerasSessionRegistry.startInitiator(clientMux);

    awaitUntil(
        "cert and vote diffused over RelayServer/PeerConnector",
        () -> clientSession.certStore().size() == 1 && clientSession.voteStore().size() == 1);
    assertEquals(1, clientSession.metrics().certsAdmitted());
    assertEquals(1, clientSession.metrics().votesAdmitted());

    // C-3/M-4: disconnect must unwind both sides' peer gauges (outbound threads exit via the
    // channel close-hook; the initiator exits on the channel close signal).
    clientMux.close();
    clientMux = null;
    awaitUntil(
        "peer gauges drain after disconnect",
        () ->
            clientSession.metrics().activePeers() == 0
                && serverSession.metrics().activePeers() == 0);
  }

  @Test
  @Timeout(60)
  void defaultDialKeepsPerasSupportFalseWhileRegistryArmed() throws Exception {
    PerasEpochContextResolver resolver = new PerasEpochContextResolver();
    serverSession =
        session(dir.resolve("h5-server"), resolver, round -> Optional.empty());
    clientSession =
        session(dir.resolve("h5-client"), resolver, round -> Optional.empty());
    PerasSessionRegistry.install(
        true,
        mux -> PerasDiffusionWiring.startResponder(mux, serverSession),
        mux -> PerasDiffusionWiring.startInitiator(mux, clientSession, null));
    relay = new RelayServer(0, MAGIC, emptyReader());
    relay.start();

    // H-5: the default PeerConnector dial (used by Leios/discovery/health paths) must NOT offer
    // perasSupport just because the registry is armed.
    PeerConnector.Connected connected =
        PeerConnector.connect("127.0.0.1", relay.port(), 5_000, MAGIC, true, 0);
    clientMux = connected.mux();
    assertFalse(
        connected.accepted().acceptedPerasSupport(),
        "default negotiate must keep perasSupport=false (no global registry leak)");
    assertFalse(clientMux.acceptedPerasSupport());
  }
}
