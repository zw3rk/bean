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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Item 4: {@link Mempool#setProtocolParamsAndMajor} must compare the incoming pair semantically
 * ({@link Object#equals} plus null presence, never reference identity) before arming a rebuild. A
 * re-enactment that changes nothing skips {@link Mempool#revalidate()} and preserves an
 * already-owed rebuild; a major-only, field, or cost-model change rebuilds and revalidates.
 */
final class MempoolUnchangedParamsGuardTest {

  @Test
  void dijkstraPinRetainsEnactedMajorWithoutRebuilding() {
    Mempool mempool = new Mempool(new HashMap<>(), new ProtocolParams(0, 0), 0, 1 << 20);
    mempool.setProtocolMajor(10);
    mempool.setDijkstraTip(() -> true);
    long passesBefore = mempool.revalidationPasses();
    long epochBefore = mempool.forgeViewEpoch();

    mempool.setProtocolParamsAndMajor(new ProtocolParams(0, 0), 11);

    assertEquals(11, mempool.enactedProtocolMajor());
    assertEquals(12, mempool.protocolMajor());
    assertEquals(passesBefore, mempool.revalidationPasses());
    assertEquals(epochBefore, mempool.forgeViewEpoch());

    // Removing the tip pin must reveal the retained enactment, not the old major.
    mempool.setDijkstraTip(() -> false);
    assertEquals(11, mempool.protocolMajor());
    assertEquals(11, mempool.forgeValidationState().protocolMajor());
  }

  @Test
  @DisplayName(
      "equal freshly constructed params skip revalidate() and preserve an already-pending rebuild")
  void equalFreshParamsSkipRevalidateAndPreservePendingRebuild() {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), 0, 1 << 20);
    mempool.setProtocolMajor(10);

    // Leave a rebuild owed: the next rebuild throws before publishing, so the forge stays
    // withheld and the full-rebuild flag stays set.
    mempool.failNextRebuild(new RuntimeException("held for guard test"));
    assertThrows(
        RuntimeException.class,
        () -> mempool.setProtocolParamsAndMajor(new ProtocolParams(5, 5), 11));
    assertTrue(
        mempool.forgeRebuildPending(), "precondition: a rebuild is owed and the forge is withheld");

    long passesAfterFailure = mempool.revalidationPasses();
    long epochAfterFailure = mempool.forgeViewEpoch();

    // Freshly constructed but semantically equal: a different instance, same record state.
    mempool.setProtocolParamsAndMajor(new ProtocolParams(5, 5), 11);

    assertEquals(
        passesAfterFailure,
        mempool.revalidationPasses(),
        "semantically equal params+major must not trigger a redundant revalidate()");
    assertEquals(
        epochAfterFailure,
        mempool.forgeViewEpoch(),
        "skipping the rebuild must not arm the withhold again");
    assertTrue(
        mempool.forgeRebuildPending(),
        "the no-op must not clear the already-owed rebuild");
  }

  @Test
  @DisplayName("major-only change triggers a rebuild and publishes the new major")
  void majorOnlyChangeTriggersRebuild() {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), 0, 1 << 20);
    mempool.setProtocolMajor(10);
    long passesBefore = mempool.revalidationPasses();

    // Fresh instance, semantically equal params — only the major moves.
    mempool.setProtocolParamsAndMajor(new ProtocolParams(0, 0), 11);

    assertEquals(
        passesBefore + 1,
        mempool.revalidationPasses(),
        "a major-only change must rebuild and revalidate");
    Mempool.ForgeValidationState state = mempool.forgeValidationState();
    assertNotNull(state, "the released forge view names a parent state");
    assertEquals(11, state.protocolMajor(), "the new major must be published");
    assertEquals(
        new ProtocolParams(0, 0), state.pparams(), "the unchanged params must be published");
  }

  @Test
  @DisplayName("field change triggers a rebuild and publishes the new params")
  void fieldChangeTriggersRebuild() {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), 0, 1 << 20);
    mempool.setProtocolMajor(10);
    long passesBefore = mempool.revalidationPasses();

    ProtocolParams updated = new ProtocolParams(5, 5);
    mempool.setProtocolParamsAndMajor(updated, 10);

    assertEquals(
        passesBefore + 1,
        mempool.revalidationPasses(),
        "a field change must rebuild and revalidate");
    Mempool.ForgeValidationState state = mempool.forgeValidationState();
    assertNotNull(state, "the released forge view names a parent state");
    assertEquals(updated, state.pparams(), "the new params must be published");
    assertEquals(10, state.protocolMajor(), "the unchanged major must be published");
  }

  @Test
  @DisplayName("cost-model change triggers a rebuild")
  void costModelChangeTriggersRebuild() {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    ProtocolParams base =
        new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, CostModels.EMPTY);
    Mempool mempool = new Mempool(tip, base, 0, 1 << 20);
    mempool.setProtocolMajor(10);
    long passesBefore = mempool.revalidationPasses();

    ProtocolParams withModel =
        new ProtocolParams(
            0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0,
            new CostModels(Map.of(1, new long[] {1, 2, 3})));
    mempool.setProtocolParamsAndMajor(withModel, 10);

    assertEquals(
        passesBefore + 1,
        mempool.revalidationPasses(),
        "a cost-model change must rebuild and revalidate");
    Mempool.ForgeValidationState state = mempool.forgeValidationState();
    assertNotNull(state, "the released forge view names a parent state");
    assertEquals(withModel, state.pparams(), "the new cost model must be published");
  }
}
