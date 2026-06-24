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
package com.zw3rk.bean.ledger.dijkstra;

/**
 * The upstream Dijkstra CDDL revision this module's codec is verified against. Pinning the exact
 * commit makes the wire-format provenance auditable and drives the periodic re-sync ritual (bump
 * this constant when the decoders are re-verified against a newer revision). See {@code
 * lode/plan/ledger-dijkstra-plan.md} §3c.
 */
public final class PinnedCddl {

  private PinnedCddl() {}

  /**
   * {@code input-output-hk/cardano-ledger} master commit (2026-06-20). Wire artifact: {@code
   * eras/dijkstra/impl/cddl/data/dijkstra.cddl}; semantics: {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/}.
   */
  public static final String COMMIT = "29c7e3040621f323f3af27fd4e89a223ba429021";
}
