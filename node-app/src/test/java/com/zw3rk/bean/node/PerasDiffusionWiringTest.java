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

import com.zw3rk.bean.consensus.peras.PerasBoostedBlock;
import com.zw3rk.bean.consensus.peras.PerasCert;
import com.zw3rk.bean.consensus.peras.PerasCertStore;
import com.zw3rk.bean.consensus.peras.PerasCertVoters;
import com.zw3rk.bean.consensus.peras.PerasVoteEligibilityProof;
import com.zw3rk.bean.consensus.peras.PerasEpochContextResolver;
import com.zw3rk.bean.consensus.peras.PerasMetrics;
import com.zw3rk.bean.consensus.peras.PerasObjectAdmission;
import com.zw3rk.bean.consensus.peras.PerasParams;
import com.zw3rk.bean.consensus.peras.PerasPeerRateLimiter;
import com.zw3rk.bean.consensus.peras.PerasRoundNo;
import com.zw3rk.bean.consensus.peras.PerasVoteStore;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxBearer;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.objectdiffusion.PerasSessionRegistry;
import com.zw3rk.bean.node.perf.MetricsSections;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Wave P4 flag-off safety at the node-app wiring: with perasSupport unnegotiated (the {@code
 * --peras}-off default) {@link PerasDiffusionWiring} spawns zero drivers and registers zero
 * peers; the metrics section renders the {@code bean_peras_*} exposition only when registered.
 */
final class PerasDiffusionWiringTest {

  @TempDir Path dir;

  private static final class IdleBearer implements MuxBearer {
    @Override
    public void readFully(byte[] dst, int off, int len) {
      throw new MuxException("idle test bearer");
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {}

    @Override
    public void close() {}
  }

  @Test
  void flagOffSpawnsNothing() throws Exception {
    PerasCertStore certs = PerasCertStore.open(dir.resolve("certs"), PerasParams.DEFAULT_CONSENSUS);
    try {
      PerasVoteStore votes =
          new PerasVoteStore(r -> java.util.Optional.empty(), 10, 10, 10, new PerasRoundNo(0));
      PerasMetrics metrics = new PerasMetrics();
      PerasObjectAdmission admission =
          new PerasObjectAdmission(
              certs,
              votes,
              new PerasEpochContextResolver(),
              (ctx, cert) -> true,
              (ctx, vote) -> true,
              metrics,
              () -> new PerasRoundNo(0),
              () -> new PerasRoundNo(0),
              () -> 0L,
              new PerasPeerRateLimiter(1, 0, () -> 0L),
              null);
      PerasDiffusionWiring.Session session = new PerasDiffusionWiring.Session(certs, votes, admission);
      Mux mux = new Mux(new IdleBearer()); // never negotiated: perasSupport stays false
      try {
        assertFalse(mux.acceptedPerasSupport());
        assertFalse(PerasDiffusionWiring.startResponder(mux, session));
        assertFalse(PerasDiffusionWiring.startInitiator(mux, session, null));
        assertEquals(0, metrics.activePeers(), "flag-off must not register any Peras peer");
      } finally {
        mux.close();
      }

      try (MetricsSections.Registration registration = PerasDiffusionWiring.registerMetrics(metrics)) {
        String rendered = MetricsSections.shared().render();
        assertTrue(rendered.contains("bean_peras_certs_received_total"), rendered);
        assertTrue(rendered.contains("bean_peras_active_peers 0"), rendered);
      }
      assertFalse(
          MetricsSections.shared().render().contains("bean_peras_"),
          "closing the registration must remove the section");
    } finally {
      certs.close();
    }
  }

  /**
   * Boot-session end-to-end through the registry: two {@link PerasDiffusionWiring#openSession}
   * sessions (server store, client admission) started ONLY via {@link PerasSessionRegistry}
   * starters on a negotiated paired mux. The cert is transferred by the drivers and counted by
   * the client's admission (deferred: the boot resolver has no epoch contexts until P5, which
   * is the documented current posture — the plumbing itself must demonstrably move objects).
   */
  @Test
  void bootSessionStartersTransferCertsOverPairedMux() throws Exception {
    PerasDiffusionWiring.Session serverSession =
        PerasDiffusionWiring.openSession(dir.resolve("server-peras"));
    PerasDiffusionWiring.Session clientSession =
        PerasDiffusionWiring.openSession(dir.resolve("client-peras"));
    Mux clientMux = null;
    Mux serverMux = null;
    MetricsSections.Registration registration = null;
    try {
      byte[] hash = new byte[32];
      java.util.Arrays.fill(hash, (byte) 0xBB);
      byte[] sig = new byte[48];
      java.util.Arrays.fill(sig, (byte) 0x11);
      PerasCert cert =
          new PerasCert(
              new PerasRoundNo(1),
              PerasBoostedBlock.ofPoint(0, hash),
              new PerasCertVoters(Map.of(0, PerasVoteEligibilityProof.persistent())),
              sig);
      serverSession.certStore().addCert(cert, 1L);

      PipedInputStream aIn = new PipedInputStream(1 << 16);
      PipedInputStream bIn = new PipedInputStream(1 << 16);
      PipedOutputStream aOut = new PipedOutputStream(bIn);
      PipedOutputStream bOut = new PipedOutputStream(aIn);
      clientMux = new Mux(new StreamBearer(aIn, aOut));
      serverMux = new Mux(new StreamBearer(bIn, bOut));
      clientMux.acceptedPerasSupport(true);
      serverMux.acceptedPerasSupport(true);
      clientMux.start();
      serverMux.start();

      // The production shape: one install() with both starters, used by the connection paths.
      PerasSessionRegistry.install(
          true,
          mux -> PerasDiffusionWiring.startResponder(mux, serverSession),
          mux -> PerasDiffusionWiring.startInitiator(mux, clientSession, null));
      registration = PerasDiffusionWiring.registerMetrics(clientSession.metrics());
      assertTrue(PerasSessionRegistry.localPerasSupport());
      assertTrue(PerasSessionRegistry.startResponder(serverMux));
      assertTrue(PerasSessionRegistry.startInitiator(clientMux));

      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (clientSession.metrics().certsReceived() == 0 && System.nanoTime() < deadline) {
        Thread.sleep(10);
      }
      assertTrue(
          clientSession.metrics().certsReceived() >= 1,
          "the cert must reach the client's admission pipeline");
      assertTrue(
          clientSession.metrics().rejectedCount(PerasMetrics.Kind.CERT, PerasMetrics.RejectReason.NO_CONTEXT) >= 1,
          "no epoch contexts at boot yet: admission defers cleanly (P5 provisions contexts)");
      assertTrue(MetricsSections.shared().render().contains("bean_peras_certs_received_total"));
    } finally {
      PerasSessionRegistry.clear();
      if (registration != null) {
        registration.close();
      }
      if (clientMux != null) {
        clientMux.close();
      }
      if (serverMux != null) {
        serverMux.close();
      }
      serverSession.certStore().close();
      clientSession.certStore().close();
    }
    assertFalse(PerasSessionRegistry.localPerasSupport(), "registry cleared after the test");
  }

  // ---- H-1 canonical rate-limit key ----

  @Test
  void canonicalPeerKeyStripsEphemeralPortAndIsUniqueWhenUnknown() {
    Mux a = new Mux(new IdleBearer());
    Mux b = new Mux(new IdleBearer());
    try {
      assertEquals("1.2.3.4", PerasDiffusionWiring.canonicalPeerKey("in 1.2.3.4:55555", a));
      assertEquals("1.2.3.4", PerasDiffusionWiring.canonicalPeerKey("inbound:/1.2.3.4:55556", a));
      assertEquals("relay.example", PerasDiffusionWiring.canonicalPeerKey("out relay.example:3001", a));
      assertEquals("relay.example", PerasDiffusionWiring.canonicalPeerKey("outbound:relay.example:3001", a));
      String unknownA = PerasDiffusionWiring.canonicalPeerKey("?", a);
      String unknownB = PerasDiffusionWiring.canonicalPeerKey("?", b);
      assertFalse(unknownA.equals("?"), "unknown label must not collapse peers");
      assertFalse(unknownA.equals(unknownB), "distinct unknown peers need distinct keys");
      assertEquals(unknownA, PerasDiffusionWiring.canonicalPeerKey("?", a), "same mux, same key");
    } finally {
      a.close();
      b.close();
    }
  }
}
