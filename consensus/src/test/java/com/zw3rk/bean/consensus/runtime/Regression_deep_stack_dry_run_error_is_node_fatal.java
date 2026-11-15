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
package com.zw3rk.bean.consensus.runtime;

import static com.zw3rk.bean.consensus.runtime.Regression_fs_j2_ticked_view_is_the_folds_own_transition.checkpoint;
import static com.zw3rk.bean.consensus.runtime.Regression_fs_j2_ticked_view_is_the_folds_own_transition.request;
import static com.zw3rk.bean.consensus.runtime.Regression_fs_j2_ticked_view_is_the_folds_own_transition.state;
import static com.zw3rk.bean.consensus.runtime.Regression_fs_j2_ticked_view_is_the_folds_own_transition.tracker;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.NodeFatal;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * DEEP-STACK review F1: {@link LedgerStateTracker#tickedView} runs the real epoch transition on the
 * LIVE ledger state and undoes it. An {@link Error} there skipped the epoch-restored check, escaped
 * to the branch gate, which now turns a {@link StackOverflowError} into an INVALID verdict, and the
 * node carried on — on a state whose undo the Error may have cut short. Now the epoch check always
 * runs and the Error is node-wide (NodeFatal), then rethrown. An exception keeps its handling: no
 * view, the node goes on.
 */
final class Regression_deep_stack_dry_run_error_is_node_fatal {

  private final List<Integer> halts = new CopyOnWriteArrayList<>();
  private NodeFatal.Halter previous;

  @BeforeEach
  void arm() {
    previous = NodeFatal.arm(halts::add);
  }

  @AfterEach
  void restore() {
    NodeFatal.arm(previous);
  }

  /** (-) An Error inside the dry run is reported node-wide and rethrown, after the undo. */
  @Test
  void anErrorInTheDryRunIsNodeFatal() {
    LedgerStateTracker t = tracker(state());
    byte[] before = checkpoint(t);
    t.dryRunFaultForTest =
        () -> {
          throw new StackOverflowError("injected after the transition, before its undo");
        };

    assertThrows(StackOverflowError.class, () -> t.tickedView(request(400)));

    assertEquals(List.of(NodeFatal.EXIT_CODE), halts, "a dry-run Error is node-wide");
    assertEquals(3, t.currentEpoch(), "the epoch check ran: the undo put the epoch back");
    assertArrayEquals(before, checkpoint(t), "the undo in LedgerState.dryRun still ran");
  }

  /** (+) An exception inside the dry run is still no view, and the node goes on. */
  @Test
  void anExceptionInTheDryRunIsNoViewAndNotFatal() {
    LedgerStateTracker t = tracker(state());
    byte[] before = checkpoint(t);
    t.dryRunFaultForTest =
        () -> {
          throw new IllegalStateException("injected");
        };

    assertTrue(t.tickedView(request(400)).isEmpty());
    assertEquals(List.of(), halts);
    assertArrayEquals(before, checkpoint(t));

    // The hooks were put back: the next view is taken as usual.
    t.dryRunFaultForTest = null;
    assertTrue(t.tickedView(request(400)).isPresent());
    assertEquals(3, t.currentEpoch());
  }
}
