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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxBearer;
import com.zw3rk.bean.network.mux.MuxException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Wave P4 flag-off safety at the responder bundle: {@link N2nResponders#startPeras} spawns
 * nothing unless the handshake negotiated perasSupport on the connection (the default with
 * {@code --peras} off), so a flag-off node is byte-identical to before Peras existed.
 */
final class PerasResponderGateTest {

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
  void perasStarterRunsOnlyWhenNegotiated() {
    Mux mux = new Mux(new IdleBearer()); // ingress never started; gate state only
    AtomicInteger runs = new AtomicInteger();
    assertFalse(mux.acceptedPerasSupport(), "default must be unnegotiated (flag-off)");
    assertFalse(N2nResponders.startPeras(mux, runs::incrementAndGet));
    assertEquals0(runs);

    mux.acceptedPerasSupport(true);
    assertTrue(N2nResponders.startPeras(mux, runs::incrementAndGet));
    assertEquals1(runs);
    mux.close();
  }

  private static void assertEquals0(AtomicInteger runs) {
    org.junit.jupiter.api.Assertions.assertEquals(0, runs.get(), "starter must not run flag-off");
  }

  private static void assertEquals1(AtomicInteger runs) {
    org.junit.jupiter.api.Assertions.assertEquals(1, runs.get(), "starter must run when negotiated");
  }
}
