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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

/** Plan item 3, gate 3: the speculative key compares field by field, not as {@code equals}. */
final class ForgeBodyKeySpeculativeTest {

  private static final String H = "ab".repeat(32);
  private static final String T = "cd".repeat(32);

  private final Object token = new Object();
  private final ForgeBodyKey built = key(T, "490:" + T, 5, 5, token);

  private static ForgeBodyKey key(
      String tip, String reconciled, long publish, long sources, Object reservation) {
    return new ForgeBodyKey(
        500,
        tip,
        reconciled,
        publish,
        2,
        sources,
        7,
        7,
        10,
        "pp",
        "limits",
        0,
        100,
        new ForgeBodyKey.Ident(reservation),
        0);
  }

  /** {@code ok} with one component replaced: slot, viewEpoch, ledgerEpoch, pparams, ... */
  private static ForgeBodyKey with(ForgeBodyKey ok, String field) {
    return new ForgeBodyKey(
        field.equals("slot") ? 501 : ok.slot(),
        ok.tip(),
        ok.reconciled(),
        ok.publishGeneration(),
        field.equals("viewEpoch") ? 3 : ok.viewEpoch(),
        ok.sourcesGeneration(),
        field.equals("epoch") ? 8 : ok.ledgerEpoch(),
        ok.ratifyEntered(),
        ok.major(),
        field.equals("rules") ? "pp2" : ok.pparams(),
        field.equals("limits") ? "limits2" : ok.limits(),
        field.equals("certBytes") ? 9 : ok.extraBodyBytes(),
        field.equals("ebCap") ? 101 : ok.ebRefScriptCap(),
        ok.reservation(),
        field.equals("bench") ? 1 : ok.benchGeneration());
  }

  @Test
  void adoptingHBumpsGenerationsAndTheReservationViewAndThatIsAccepted() {
    ForgeBodyKey atH = key(H, "499:" + H, 6, 9, new Object());
    assertEquals("tip", built.firstDifference(atH), "the plain key refuses what the gate replaces");
    assertNull(built.speculativeFirstDifference(atH, H));
    assertEquals("mempool", built.firstDifference(key(T, built.reconciled(), 6, 5, token)));
  }

  @Test
  void theTipAndTheReconciledPointMustBeH() {
    assertEquals("tip", built.speculativeFirstDifference(key(T, "499:" + H, 6, 6, token), H));
    assertEquals(
        "reconciled", built.speculativeFirstDifference(key(H, "490:" + T, 6, 6, token), H));
    assertEquals("reconciled", built.speculativeFirstDifference(key(H, null, 6, 6, token), H));
  }

  @Test
  void everyOtherFieldMustBeEqual() {
    ForgeBodyKey ok = key(H, "499:" + H, 6, 6, token);
    assertNull(built.speculativeFirstDifference(ok, H));
    assertEquals("slot", built.speculativeFirstDifference(with(ok, "slot"), H));
    assertEquals("view-epoch", built.speculativeFirstDifference(with(ok, "viewEpoch"), H));
    assertEquals("epoch", built.speculativeFirstDifference(with(ok, "epoch"), H));
    assertEquals("rules", built.speculativeFirstDifference(with(ok, "rules"), H));
    assertEquals("limits", built.speculativeFirstDifference(with(ok, "limits"), H));
    assertEquals("cert-bytes", built.speculativeFirstDifference(with(ok, "certBytes"), H));
    assertEquals("eb-cap", built.speculativeFirstDifference(with(ok, "ebCap"), H));
    assertEquals("bench", built.speculativeFirstDifference(with(ok, "bench"), H));
  }
}
