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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.MithrilEntityFlags.Mode;
import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Plan section 10 item 7: in SIGN mode bean compares a message it signed with the certificate that
 * sealed the same beacon. A MISMATCH disables the entity exactly like a shadow MISMATCH: a wrong
 * message answered 202 and silently dropped must not stay invisible.
 */
final class MithrilEntityRuntimePostSealTest {

  private static final SignedEntityKind CTX = SignedEntityKind.CARDANO_TRANSACTIONS;
  private static final MithrilEntityFlags CTX_SIGN =
      new MithrilEntityFlags(Mode.SIGN, Mode.OFF, Mode.OFF, Mode.SIGN);
  private static final long POLL = 31_000_000_000L;

  @TempDir Path dir;

  @Test
  void aSealedCertificateThatDiffersFromWhatBeanSignedDisablesTheEntity() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    var p = h.runtime(CTX_SIGN);
    assertEquals(MithrilSignerLoop.TickOutcome.SIGNED, p.runtime().run(true));

    h.sealedCtx(14_022_599, "sealed1", "ee".repeat(32)); // the network sealed another root
    h.nanos[0] += POLL;
    p.runtime().run(true);

    assertFalse(p.policy().isEnabled(CTX), "a post-seal MISMATCH disables the entity");
    assertEquals(1, h.metrics.shadowCount(CTX, ShadowComparator.Verdict.MISMATCH));
    assertEquals(1, h.aggregator.posts.size(), "and nothing more is posted");
  }

  @Test
  void aSealedCertificateThatMatchesLeavesTheEntityEnabledAndIsCheckedOnce() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    var p = h.runtime(CTX_SIGN);
    assertEquals(MithrilSignerLoop.TickOutcome.SIGNED, p.runtime().run(true));

    h.sealedCtx(14_022_599, "sealed1");
    h.nanos[0] += POLL;
    p.runtime().run(true);
    h.nanos[0] += POLL;
    p.runtime().run(true);

    assertTrue(p.policy().isEnabled(CTX));
    assertEquals(1, h.metrics.shadowCount(CTX, ShadowComparator.Verdict.MATCH));
    assertEquals(0, h.metrics.shadowCount(CTX, ShadowComparator.Verdict.MISMATCH));
    assertEquals(1, h.aggregator.certificatesAsked.size(), "a checked beacon is not fetched again");
  }

  @Test
  void nothingIsFetchedWhileTheBeaconIsNotSealedYet() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    var p = h.runtime(CTX_SIGN);
    assertEquals(MithrilSignerLoop.TickOutcome.SIGNED, p.runtime().run(true));

    h.nanos[0] += POLL;
    p.runtime().run(true);

    assertTrue(p.policy().isEnabled(CTX));
    assertTrue(h.aggregator.certificatesAsked.isEmpty());
  }

  @Test
  void aSealedCertificateThatDiffersOnlyInASeedPartDisablesTheEntity() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    var p = h.runtime(CTX_SIGN);
    assertEquals(MithrilSignerLoop.TickOutcome.SIGNED, p.runtime().run(true));

    // Same entity parts, but the network's next_protocol_parameters differ from what bean signed.
    h.sealedCtx(14_022_599, "sealed1", "ab".repeat(32), "{\"k\":6,\"m\":256,\"phi_f\":0.9}");
    h.nanos[0] += POLL;
    p.runtime().run(true);

    assertFalse(p.policy().isEnabled(CTX), "a seed-part divergence is a post-seal MISMATCH");
    assertEquals(1, h.metrics.shadowCount(CTX, ShadowComparator.Verdict.MISMATCH));
  }
}
