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

/**
 * Dijkstra-era ledger codec (phase-1). The Dijkstra transaction is the 3-element {@code [body,
 * wits, auxiliary_data/nil]} (the top-level {@code is_valid} bool moved to block level). Its {@code
 * transaction_body} keys 0-22 are byte-identical to Conway, so this module <em>depends on</em>
 * {@code ledger-conway} and reuses {@link com.zw3rk.bean.ledger.conway.ConwayTx} for the
 * shared decode rather than copying it. The Dijkstra phase-1 delta this module owns:
 *
 * <ul>
 *   <li>reject certificate tags <b>0</b> ({@code stake_registration}) and <b>1</b> ({@code
 *       stake_deregistration}) — the deposit-free reg/dereg removed in Dijkstra (Conway still
 *       accepts them);
 *   <li>decode-and-preserve the new body keys <b>14</b> {@code guards}, <b>23</b> {@code
 *       sub_transactions}, <b>24</b> {@code required_top_level_guards}, <b>25</b> {@code
 *       direct_deposits}, <b>26</b> {@code account_balance_intervals} and <b>27</b> {@code
 *       starting_account_balance_intervals} (key 27 top-level only; full sub-tx / guard validation
 *       is a later increment).
 * </ul>
 *
 * <p><b>CDDL pinned:</b> {@value PinnedCddl#COMMIT} — {@code input-output-hk/cardano-ledger
 * eras/dijkstra/impl/cddl/data/dijkstra.cddl} (2026-06-20). Re-sync ritual: {@code
 * lode/plan/ledger-dijkstra-plan.md} §3c.
 */
package com.zw3rk.bean.ledger.dijkstra;
