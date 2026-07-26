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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The single-peer (snapshot) η view the leadership-schedule emitter reads off a live {@link
 * HeaderMonitor} — the monitor maintains the network-matching epoch nonce η across boundaries from
 * every followed header, so the emitter computes leader slots with that same η. The view delegates
 * the current epoch + η to the monitor and reads the chain-tip slot from a supplier.
 */
final class HeaderMonitorEpochNonceViewTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static HeaderMonitor monitorAtEpoch(long epoch, byte[] epochEta) {
    PraosNonces nonces =
        new PraosNonces(
            new Nonce(epochEta), // epoch η (what forEpoch must return)
            Nonce.NEUTRAL, // evolving
            new Nonce(filled(32, 0x0C)), // candidate
            Nonce.NEUTRAL, // lab
            new Nonce(filled(32, 0x0B))); // lastEpochBlock → nextEpochNonce = candidate ⭒ lab
    return new HeaderMonitor(
        nonces,
        epoch,
        EpochSchedule.forNetwork("preview"),
        new PoolDistribution(List.of(), 0),
        Map.of(),
        Ratio.of(1, 20),
        HeaderMonitor.randomnessStabilisationWindow(432),
        129_600,
        62);
  }

  @Test
  void delegatesEpochAndNonceToTheMonitor() {
    byte[] eta = filled(32, 0x0E);
    HeaderMonitor m = monitorAtEpoch(42, eta);
    HeaderMonitorEpochNonceView view = new HeaderMonitorEpochNonceView(m, () -> 3_628_800L);

    assertEquals(42L, view.currentEpoch(), "the monitor's current epoch");
    assertArrayEquals(eta, view.forEpoch(42L), "η for the monitor's current epoch");
    assertNull(view.forEpoch(41L), "no η for an epoch the monitor is not at");
    assertEquals(3_628_800L, view.networkTipSlot(), "the tip slot comes from the supplier");
  }

  @Test
  void nextEpochNonceIsTheProjectedBoundaryNonce() {
    HeaderMonitor m = monitorAtEpoch(42, filled(32, 0x0E));
    HeaderMonitorEpochNonceView view = new HeaderMonitorEpochNonceView(m, () -> 0L);
    // PraosNonces.nextEpochNonce() = candidate ⭒ lastEpochBlock.
    byte[] expected = new Nonce(filled(32, 0x0C)).combine(new Nonce(filled(32, 0x0B))).value();
    assertArrayEquals(expected, view.nextEpochNonce(), "candidate ⭒ lastEpochBlock");
  }

  @Test
  void originTipMeansUnknownTipSlot() {
    HeaderMonitor m = monitorAtEpoch(42, filled(32, 0x0E));
    HeaderMonitorEpochNonceView view = new HeaderMonitorEpochNonceView(m, () -> -1L);
    assertEquals(Long.MIN_VALUE, view.networkTipSlot(), "an origin tip ⇒ unknown");
  }
}
