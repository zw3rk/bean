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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.node.mithril.MithrilEntityFlags.Mode;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Plan section 10 item 6: an Error in opt-in entity code. A {@code VirtualMachineError} other than
 * {@link StackOverflowError} follows the node-wide policy (WS78: halt, exit 70). Any other {@link
 * Throwable} disables the non-MSD entities, persisted, and never reaches MSD or forging.
 */
final class MithrilEntityRuntimeThrowablePolicyTest {

  private static final SignedEntityKind CTX = SignedEntityKind.CARDANO_TRANSACTIONS;
  private static final SignedEntityKind CSD = SignedEntityKind.CARDANO_STAKE_DISTRIBUTION;
  private static final MithrilEntityFlags BOTH_SIGN =
      new MithrilEntityFlags(Mode.SIGN, Mode.SIGN, Mode.OFF, Mode.SIGN);

  @TempDir Path dir;

  private final List<Integer> halts = new CopyOnWriteArrayList<>();
  private NodeFatal.Halter previous;

  @BeforeEach
  void armRecordingHalter() {
    previous = NodeFatal.arm(halts::add);
  }

  @AfterEach
  void restoreHalter() {
    NodeFatal.arm(previous);
  }

  private AtomicInteger throwing(EntityRuntimeHarness h, Throwable t) {
    AtomicInteger calls = new AtomicInteger();
    var ctx = h.ctx(14_022_599);
    ctx.beacon =
        () -> {
          calls.incrementAndGet();
          sneaky(t);
          return java.util.Optional.empty();
        };
    h.csd();
    return calls;
  }

  @SuppressWarnings("unchecked")
  private static <T extends Throwable> void sneaky(Throwable t) throws T {
    throw (T) t;
  }

  @Test
  void aStackOverflowDisablesTheNonMsdEntitiesPersistedAndNeverHalts() {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    AtomicInteger calls = throwing(h, new StackOverflowError("deep"));
    var p = h.runtime(BOTH_SIGN);

    p.runtime().kick(); // must not throw

    assertFalse(p.policy().isEnabled(CTX), "the faulting entity is disabled");
    assertFalse(p.policy().isEnabled(CSD), "every non-MSD entity is disabled");
    assertTrue(halts.isEmpty(), "a non-fatal Throwable never halts the node");
    EntityPolicy reloaded =
        new EntityPolicy(p.ledger(), h.policyClock, attempt -> 5, 3, dir.resolve("policy"));
    assertFalse(reloaded.isEnabled(CTX), "the disable is persisted");
    assertFalse(reloaded.isEnabled(CSD), "the disable is persisted");

    int before = calls.get();
    int postsBefore = h.aggregator.posts.size(); // CSD, earlier in enum order, may have signed
    p.runtime().kick();
    assertEquals(before, calls.get(), "a faulted entity code path is not entered again");
    assertEquals(postsBefore, h.aggregator.posts.size(), "nothing is posted after the fault");
  }

  @Test
  void anAssertionErrorDisablesTheNonMsdEntities() {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    throwing(h, new AssertionError("bug"));
    var p = h.runtime(BOTH_SIGN);

    p.runtime().kick();

    assertFalse(p.policy().isEnabled(CTX));
    assertFalse(p.policy().isEnabled(CSD));
    assertTrue(halts.isEmpty());
  }

  @Test
  void anOutOfMemoryErrorFollowsTheNodeWidePolicy() {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    throwing(h, new OutOfMemoryError("heap"));
    var p = h.runtime(BOTH_SIGN);

    assertThrows(OutOfMemoryError.class, () -> p.runtime().kick());

    assertEquals(List.of(NodeFatal.EXIT_CODE), halts, "WS78: halt with the node's exit code");
  }
}
