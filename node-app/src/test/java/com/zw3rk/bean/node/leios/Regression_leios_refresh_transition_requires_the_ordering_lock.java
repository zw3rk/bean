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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A refresh's voting transition must be applied while its freshness ticket is still held — and the
 * guard that enforces that must itself be un-deletable without a test noticing.
 *
 * <p>Ordering the DECISION is not the same as ordering what the decision DOES. The suspend/resume a
 * refresh implies once escaped past the unlock, so a correctly ordered pair of decisions could still
 * be applied backwards, and an older refresh would announce a recovery on a node that could not cast
 * a single current-epoch vote. Moving the calls under the lock fixed the behaviour.
 *
 * <p>But the behavioural regressions cannot see WHERE the transition runs, only what it did. A
 * reviewer demonstrated the reopening: decide under the lock, unlock, then transition before
 * returning — the defect returns and all four behavioural cases stay green. Verified: with the guard
 * removed, that mutation is invisible; with it, both ordering cases fail on
 * {@link IllegalStateException}.
 *
 * <p>So the invariant is enforced in production and pinned here. This test is the guard's own
 * regression: it fails if the guard is deleted or weakened into something that cannot refuse.
 */
final class Regression_leios_refresh_transition_requires_the_ordering_lock {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n * 7 + i + 1);
    }
    return b;
  }

  private static LeiosProducerService service() {
    byte[] p0 = pool(0);
    return LeiosProducerService.build(
            0,
            LeiosTestStake.DEVNET_EPOCHS,
            LeiosTestStake.keyed(
                List.of(
                    new com.zw3rk.bean.consensus.leios.PoolStake(p0, 100),
                    new com.zw3rk.bean.consensus.leios.PoolStake(pool(1), 300))),
            LeiosTestStake.operators(List.of(p0)),
            List.of(p0),
            PARAMS,
            new Mempool(new HashMap<>(), null, -1, 1 << 20),
            new LeiosProducerStore())
        .orElseThrow();
  }

  /** (-) Applying a transition without the ordering lock must be refused, loudly. */
  @Test
  @DisplayName("(-) a voting transition outside the ordering lock is refused")
  void aTransitionOutsideTheOrderingLockIsRefused() {
    LeiosProducerService svc = service();
    IllegalStateException thrown =
        assertThrows(
            IllegalStateException.class,
            () -> svc.underRefreshOrderingLock("suspendVoting"),
            "a transition applied without the write lock must be refused, not silently accepted —"
                + " that is the shape that reopens the ordering defect");
    assertTrue(
        thrown.getMessage().contains("ordering write lock"),
        "the refusal must name the invariant it protects: " + thrown.getMessage());
    assertTrue(
        thrown.getMessage().contains("suspendVoting"),
        "and which transition escaped: " + thrown.getMessage());
  }

  /**
   * (+) Under the lock it permits the transition — the guard gates on lock ownership, not on some
   * accident that would also refuse the correct path.
   */
  @Test
  @DisplayName("(+) under the ordering lock the transition is permitted")
  void underTheOrderingLockTheTransitionIsPermitted() {
    LeiosProducerService svc = service();
    assertTrue(
        svc.withOrderingWriteLockForTest(() -> svc.underRefreshOrderingLock("resumeVoting")),
        "holding the write lock must permit the transition");
  }
}
