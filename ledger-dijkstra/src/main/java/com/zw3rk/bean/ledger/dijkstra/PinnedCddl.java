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
   * {@code input-output-hk/cardano-ledger} commit (2026-07-05) — the exact ledger revision the
   * <b>deployed Musashi</b> (magic-164) network is pinned to (its {@code cabal.project} pin; see
   * {@code lode/research/leios/respin-wire-2026-07.md}). Wire artifact: {@code
   * eras/dijkstra/impl/cddl/data/dijkstra.cddl}; semantics: {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/}.
   *
   * <p><b>Reconciled from {@code 29c7e30…} (2026-06-20) — M9.2 P0.</b> The fragile
   * <em>transaction-level</em> grammar is <b>byte-stable</b> across the bump: the {@code git diff}
   * of {@code dijkstra.cddl} touches only the consensus-level header/block-body/certificate region
   * ({@code header_body} gained {@code leios_certified}/{@code leios_announcement}; {@code
   * block_body} went 3-tuple→4-tuple with {@code leios_certificate}; a real {@code leios_certificate}
   * definition landed), all already decoded by the {@code consensus} module (the deployed prototype
   * wire — {@code NonSegregatedBlockBody}, {@code Regression_167_dijkstra_header_body_12field},
   * {@code Regression_125_dijkstra_leios_cert_definite_list}). The {@code transaction_body} keys this
   * validator decodes — <b>14</b> guards, <b>23</b> sub_transactions, <b>25</b> direct_deposits,
   * <b>26</b> account_balance_intervals, and the sub-body's <b>24</b> required_top_level_guards — are
   * <b>identical</b> at both pins, and the golden {@code tx.cbor} is byte-identical too (same
   * sha-256). The bump is therefore a re-verification, not a decode change (the payoff of the seam;
   * {@code lode/plan/m9.2-authoritative-leios-eb-validation.md} §3.1).
   */
  public static final String COMMIT = "9edd1c664054803348e5f9edfa13529e4e844284";
}
