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

import com.zw3rk.bean.consensus.ledger.LiveLedger;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Acceptance test for the S4a erratum (owner decision 2026-11-30; full text on {@link
 * com.zw3rk.bean.consensus.ledger.LiveLedger}): reads the tip from inside a composite member,
 * replicating the production order (tracker applies, probe reads, publisher publishes last).
 * The probe FAILS today: the source names N-1 while the tracker sits at N, so a MEMPOOL-phase
 * revalidate would judge block N against N-1 certs/gov/treasury/epoch and N UTxO — the mixed
 * judgement the NodeBootstrap ordering comment exists to prevent.
 *
 * <p>The mempool keeps reading the tracker until LAP becomes the live ledger (L1/L2). Enable
 * this test then (or when the tip publishes right after SIGMA instead); it names the applied
 * block then. It is built on {@code TrackerLiveLedgerFixtures}, so it must be ported to the LAP
 * stack before it can be enabled. The viewAt alternative is closed: mempool-called sources must not take the
 * ordering lock (M1).
 */
final class LiveLedgerInCompositeProbeTest {

  @TempDir Path dir;

  @Test
  @Disabled("S4a erratum 2026-11-30: in-composite tip reads name N-1, not N")
  void mempoolSourcesInsideTheCompositeNameTheAppliedBlock() throws Exception {
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.openSeeded(dir, 8)) {
      LiveLedger live = stack.ledger();
      AtomicReference<LedgerPoint> sourcePoint = new AtomicReference<>();
      AtomicReference<LedgerPoint> appliedNow = new AtomicReference<>();
      BlockSink probe =
          new BlockSink() {
            private void observe(PreDecodedBlock pre) {
              var pair =
                  StatefulValidationWiring.liveCertStateAtPoint(live, Set.of(), Set.of());
              sourcePoint.set(pair.point());
              appliedNow.set(
                  stack.tracker().appliedPoint().orElseThrow(AssertionError::new));
            }

            @Override
            public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

            @Override
            public void applyDecoded(PreDecodedBlock pre) {
              observe(pre);
            }

            @Override
            public void rollbackTo(LedgerPoint point) {}
          };
      AdoptionSinkCoordinator mini =
          new AdoptionSinkCoordinator(
              new CompositeBlockSink(List.of(stack.tracker(), probe)));
      mini.applyDecoded(TrackerLiveLedgerFixtures.blockAt(stack, 1));
      assertEquals(
          appliedNow.get(),
          sourcePoint.get(),
          "in-composite mempool source must name the applied block");
    }
  }
}
