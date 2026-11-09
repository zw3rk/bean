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
package com.zw3rk.bean.node.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * ZD170: {@code BoundarySink.rollbackTo} left the shared epoch/freeze state untouched, so after a
 * rollback the re-applied span never retook its freeze digest and reported a spurious earlier-epoch
 * boundary. (+) without a rollback each crossing is reported once. (-) after a rollback the same
 * crossings are reported again, in order, with no spurious boundary.
 */
final class Regression_zd170_boundary_sink_rollback_retakes_digests {

  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");
  private static final long WINDOW = 1_000L;

  private static final class Noop implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  private static LedgerPoint at(long slot) {
    return new LedgerPoint(slot, new byte[32]);
  }

  private static List<String> labels(List<BoundarySink.Crossing> seen) {
    return seen.stream().map(c -> c.label()).toList();
  }

  @Test
  void eachCrossingIsReportedOnceWithoutARollback() {
    List<BoundarySink.Crossing> seen = new ArrayList<>();
    BoundarySink sink =
        new BoundarySink(
            new Noop(), PREVIEW, WINDOW, new BoundarySink.State(PREVIEW, 0), seen::add);
    sink.applyBlock(at(85_500), new byte[0]);
    sink.applyBlock(at(85_600), new byte[0]);
    sink.applyBlock(at(86_500), new byte[0]);
    assertEquals(List.of("freeze.e0@85500", "boundary.e1@86500"), labels(seen));
  }

  @Test
  void aRollbackMakesTheReappliedSpanRetakeItsDigests() {
    List<BoundarySink.Crossing> seen = new ArrayList<>();
    BoundarySink sink =
        new BoundarySink(
            new Noop(), PREVIEW, WINDOW, new BoundarySink.State(PREVIEW, 0), seen::add);
    sink.applyBlock(at(85_500), new byte[0]);
    sink.applyBlock(at(86_500), new byte[0]);
    seen.clear();
    sink.rollbackTo(at(85_000));
    sink.applyBlock(at(85_500), new byte[0]);
    sink.applyBlock(at(86_500), new byte[0]);
    assertEquals(List.of("freeze.e0@85500", "boundary.e1@86500"), labels(seen));
  }
}
