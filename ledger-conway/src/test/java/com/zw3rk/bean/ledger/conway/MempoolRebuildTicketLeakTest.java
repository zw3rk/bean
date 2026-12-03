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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** A capture failure must retire its ticket without opening an unrebuilt forge view. */
final class MempoolRebuildTicketLeakTest {
  private static final ProtocolParams PARAMS = new ProtocolParams(0, 0);

  @Test
  void noArgRevalidationRetiresFailedCaptureTicket() {
    assertCaptureRecovery(Mempool::revalidate);
  }

  @Test
  void explicitTipRevalidationRetiresFailedCaptureTicket() {
    assertCaptureRecovery(pool -> pool.revalidate(Map.of()));
  }

  @Test
  void fullValidationUpgradeRetiresFailedCaptureTicket() {
    assertCaptureRecovery(pool -> pool.setFullValidation(Map.of(), PARAMS, 0));
  }

  private static void assertCaptureRecovery(java.util.function.Consumer<Mempool> rebuild) {
    Mempool pool = new Mempool(Map.of(), PARAMS, 0, 1 << 20);
    pool.setPhase2Enforce(true);
    pool.setProtocolMajor(9);
    AtomicBoolean failCapture = new AtomicBoolean();
    pool.setDijkstraTip(
        () -> {
          if (failCapture.getAndSet(false)) {
            throw new IllegalStateException("one-shot capture failure");
          }
          return false;
        });

    // Leave a real protocol-major rebuild owed, so even the no-arg entry takes its full path.
    pool.failNextRebuild(new IllegalStateException("arm rebuild retry"));
    assertThrows(IllegalStateException.class, () -> pool.setProtocolMajor(10));
    assertTrue(pool.forgeRebuildPending());
    long withheldEpoch = pool.forgeViewEpoch();

    failCapture.set(true);
    IllegalStateException failure =
        assertThrows(IllegalStateException.class, () -> rebuild.accept(pool));
    assertEquals("one-shot capture failure", failure.getMessage());
    assertTrue(
        Arrays.stream(failure.getStackTrace())
            .anyMatch(frame -> frame.getMethodName().equals("capturePass")),
        "the injected failure must happen during capture, after acquiring the rebuild ticket");
    assertTrue(pool.forgeRebuildPending(), "failed capture cannot publish a new forge view");
    assertEquals(withheldEpoch, pool.forgeViewEpoch());

    rebuild.accept(pool);
    assertFalse(pool.forgeRebuildPending(), "a leaked capture ticket keeps this gate shut forever");
    assertEquals(0L, pool.forgeViewEpoch() & 1L);
    assertNotNull(pool.forgeValidationState());
    assertEquals(10, pool.forgeValidationState().protocolMajor());
  }
}
