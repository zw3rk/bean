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

import com.zw3rk.bean.consensus.peras.PerasCertStore;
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
import com.zw3rk.bean.node.perf.MetricsSections;
import java.nio.file.Path;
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
}
