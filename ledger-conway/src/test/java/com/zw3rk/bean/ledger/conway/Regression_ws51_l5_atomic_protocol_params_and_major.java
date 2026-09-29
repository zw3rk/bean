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

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * WS51 L5: both {@code GovernanceBoot} enact sinks call {@link Mempool#setProtocolParams} then
 * {@link Mempool#setProtocolMajor} at a hard-fork enact boundary. Each setter arms the forge
 * withhold, rebuilds and republishes independently, so {@code setProtocolParams}'s rebuild opens
 * the forge with the NEW pparams paired with the OLD major, before {@code setProtocolMajor} even
 * runs — a window a concurrent forge read can observe ({@link Mempool#forgeValidationState()}) —
 * and the boundary pays two full O(pool) rebuilds instead of one.
 *
 * <p>{@link Mempool#setProtocolParamsAndMajor} arms once, publishes both values together under one
 * monitor section, and rebuilds once — so no intermediate (new pparams, old major) pair is ever
 * published, and {@link Mempool#revalidationPasses()} advances by exactly one.
 */
final class Regression_ws51_l5_atomic_protocol_params_and_major {

  @Test
  @DisplayName("(-) a hard-fork enact boundary pays ONE rebuild and publishes both values together")
  void setProtocolParamsAndMajorPublishesBothTogetherInOneRebuild() {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), 0, 1 << 20);
    mempool.setProtocolMajor(10);
    long passesBefore = mempool.revalidationPasses();

    ProtocolParams updated = new ProtocolParams(5, 5);
    mempool.setProtocolParamsAndMajor(updated, 11);

    assertEquals(
        passesBefore + 1,
        mempool.revalidationPasses(),
        "a hard-fork enact boundary must pay ONE rebuild, not the two separate setters cost today");
    Mempool.ForgeValidationState state = mempool.forgeValidationState();
    assertNotNull(state, "the released forge view names a parent state");
    assertEquals(updated, state.pparams(), "the new pparams must be published");
    assertEquals(11, state.protocolMajor(), "the new major must be published in the SAME pass");
  }
}
