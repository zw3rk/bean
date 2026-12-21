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
package com.zw3rk.bean.network.protocols.objectdiffusion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxBearer;
import com.zw3rk.bean.network.mux.MuxException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Wave P4 production-wiring seam: with nothing installed (the flag-off default) the registry is
 * inert — no local offer, no starters — and a starter runs only when BOTH installed AND the
 * connection negotiated perasSupport. A throwing starter is swallowed (additive diffusion must
 * never break connection setup).
 */
final class PerasSessionRegistryTest {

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

  @AfterEach
  void clearRegistry() {
    PerasSessionRegistry.clear();
  }

  @Test
  void flagOffDefaultIsInert() {
    PerasSessionRegistry.clear();
    assertFalse(PerasSessionRegistry.localPerasSupport());
    Mux mux = new Mux(new IdleBearer());
    try {
      mux.acceptedPerasSupport(true);
      assertFalse(PerasSessionRegistry.startResponder(mux), "no starter installed: nothing runs");
      assertFalse(PerasSessionRegistry.startInitiator(mux));
    } finally {
      mux.close();
    }
  }

  @Test
  void startersRunOnlyWhenNegotiated() {
    AtomicInteger responderRuns = new AtomicInteger();
    AtomicInteger initiatorRuns = new AtomicInteger();
    PerasSessionRegistry.install(
        true, m -> responderRuns.incrementAndGet(), m -> initiatorRuns.incrementAndGet());
    assertTrue(PerasSessionRegistry.localPerasSupport());
    Mux mux = new Mux(new IdleBearer());
    try {
      assertFalse(PerasSessionRegistry.startResponder(mux), "unnegotiated must not spawn");
      assertFalse(PerasSessionRegistry.startInitiator(mux));
      assertEquals(0, responderRuns.get());
      assertEquals(0, initiatorRuns.get());
      mux.acceptedPerasSupport(true);
      assertTrue(PerasSessionRegistry.startResponder(mux));
      assertTrue(PerasSessionRegistry.startInitiator(mux));
      assertEquals(1, responderRuns.get());
      assertEquals(1, initiatorRuns.get());
    } finally {
      mux.close();
    }
  }

  @Test
  void throwingStarterIsSwallowed() {
    PerasSessionRegistry.install(
        true,
        m -> {
          throw new IllegalStateException("boom");
        },
        m -> {
          throw new IllegalStateException("boom");
        });
    Mux mux = new Mux(new IdleBearer());
    try {
      mux.acceptedPerasSupport(true);
      assertFalse(PerasSessionRegistry.startResponder(mux));
      assertFalse(PerasSessionRegistry.startInitiator(mux));
    } finally {
      mux.close();
    }
  }

  @Test
  void clearRestoresFlagOff() {
    PerasSessionRegistry.install(true, m -> {}, m -> {});
    assertTrue(PerasSessionRegistry.localPerasSupport());
    PerasSessionRegistry.clear();
    assertFalse(PerasSessionRegistry.localPerasSupport());
  }
}
