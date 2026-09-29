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
package com.zw3rk.bean.diagnostics.checkpoint;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import org.junit.jupiter.api.Test;

/**
 * WS38 L2 (second half): {@link SettledLedgerCheckpointer#pulserSidecar} is written by the boot
 * thread ({@code ValidationStage}, after the monitor exists) and read by the periodic {@code
 * overlay-checkpoint} task, which {@code LocalServicesStage} has already started by then. A plain
 * field has no happens-before edge between that write and those reads, so the checkpoint thread can
 * keep observing the field's initial no-op default indefinitely and never write a sidecar — a
 * silent, unbounded miss (harmless only because the fallback is a fresh fold, but WS38 calls it
 * out).
 *
 * <p>A timing-dependent visibility race cannot be reliably provoked in a unit test (the JVM/CPU
 * memory model gives no guarantee it manifests on any given run, or any given machine). This is
 * instead the smallest characterization guardrail for the fix's actual shape: the field must be
 * declared in a way the JLS gives a happens-before edge for (volatile, or final-and-safely-
 * constructed, or otherwise ordered) so the single write from the boot thread is guaranteed visible
 * to the checkpoint thread's later reads.
 */
final class Regression_ws41_l2_pulsersidecar_safely_published {

  @Test
  void pulserSidecarFieldIsSafelyPublishedToTheCheckpointThread() throws NoSuchFieldException {
    Field field = SettledLedgerCheckpointer.class.getDeclaredField("pulserSidecar");
    assertTrue(
        Modifier.isVolatile(field.getModifiers()) || Modifier.isFinal(field.getModifiers()),
        "pulserSidecar must be volatile (or otherwise safely published) so the boot thread's"
            + " setPulserSidecar call is guaranteed visible to the checkpoint-loop thread — no"
            + " other synchronization exists between the two (WS38 L2)");
  }
}
