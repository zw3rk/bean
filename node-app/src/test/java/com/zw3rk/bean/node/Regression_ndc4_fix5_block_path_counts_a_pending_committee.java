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

import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Optional;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * NDC fix5 (R9): the block path counts a {@code BOUNDARY_PENDING} committee answer for a leg's
 * parent point ({@link BlockValidator#committeePending}). Count-only: the answer is returned
 * unchanged (the leg still abstains because a pending view is not {@code known()}), and the miss
 * count of an unretained point is not touched.
 */
final class Regression_ndc4_fix5_block_path_counts_a_pending_committee {

  private static LedgerPoint point(long slot) {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) slot);
    return new LedgerPoint(slot, hash);
  }

  private static BlockValidator validator(
      Function<LedgerPoint, Optional<ConstitutionalCommitteeState>> atPoint) {
    BlockValidator v = new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), 0);
    v.setCommitteeSource(() -> ConstitutionalCommitteeState.EMPTY);
    v.setCommitteeAtPoint(atPoint);
    return v;
  }

  /** (-) A pending answer is counted, returned unchanged, and is not a miss. */
  @Test
  void aPendingAnswerIsCountedAndReturnedUnchanged() {
    BlockValidator v = validator(p -> Optional.of(ConstitutionalCommitteeState.BOUNDARY_PENDING));

    ConstitutionalCommitteeState first = v.committeeAt(point(10));
    ConstitutionalCommitteeState second = v.committeeAt(point(11));

    assertEquals(ConstitutionalCommitteeState.BOUNDARY_PENDING, first);
    assertEquals(ConstitutionalCommitteeState.BOUNDARY_PENDING, second);
    assertEquals(2, v.committeePending());
    assertEquals(0, v.committeeMisses());
  }

  /** (+) A known answer, an unwired view and a miss are not pending. */
  @Test
  void otherAnswersAreNotCountedAsPending() {
    BlockValidator known = validator(p -> Optional.of(ConstitutionalCommitteeState.EMPTY));
    known.committeeAt(point(10));
    assertEquals(0, known.committeePending());

    BlockValidator unwired = validator(p -> Optional.of(ConstitutionalCommitteeState.UNKNOWN));
    unwired.committeeAt(point(10));
    assertEquals(0, unwired.committeePending());

    BlockValidator missing = validator(p -> Optional.empty());
    missing.committeeAt(point(10));
    assertEquals(0, missing.committeePending());
    assertEquals(1, missing.committeeMisses());
  }
}
