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

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * The upstream Dijkstra CDDL revision this module's codec is verified against. Pinning the exact
 * commit makes the wire-format provenance auditable and drives the periodic re-sync ritual (bump
 * this constant when the decoders are re-verified against a newer revision). See {@code
 * lode/plan/ledger-dijkstra-plan.md} §3c.
 *
 * <p>Beyond the commit, the exact sha-256 of the vendored {@code dijkstra.cddl} and golden {@code
 * tx.cbor} are pinned here so a <b>stale pin</b> — a re-vendored artifact whose sha no longer
 * matches the constant, or a bumped sha with no re-vendor — fails closed at unit-test speed
 * ({@code PinnedCddlDriftTest}) instead of diverging silently on the wire. This is the unit-level
 * half of the M9.2 drift detector ({@code lode/plan/m9.2-authoritative-leios-eb-validation.md}
 * §3.4); the integration half is {@code SyntheticLeiosEbDivergenceIT}.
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

  /**
   * Lower-case hex sha-256 of {@code eras/dijkstra/impl/cddl/data/dijkstra.cddl} at {@link #COMMIT}
   * (905 lines, 26,899 bytes). Vendored verbatim at {@code
   * ledger-dijkstra/src/test/resources/golden/dijkstra.cddl}; {@code PinnedCddlDriftTest} asserts
   * the two agree, so a re-pin that changes the CDDL must bump this constant in lock-step.
   */
  public static final String CDDL_SHA256 =
      "0b74bfffc8f21cb317f82d0edb015f2ad6afcbf701a035f7ddabd31132676d47";

  /**
   * Lower-case hex sha-256 of the golden {@code eras/dijkstra/impl/golden/tx.cbor} at {@link
   * #COMMIT} — the authoritative positive vector exercising every Dijkstra body key (see {@code
   * DijkstraTxTest#decodesUpstreamGoldenTransaction}). Byte-identical across the {@code
   * 29c7e30…}→{@link #COMMIT} bump (the transaction grammar is stable), so the port did not change
   * the bytes. Vendored at {@code ledger-dijkstra/src/test/resources/golden/dijkstra-tx.cbor}.
   */
  public static final String GOLDEN_TX_SHA256 =
      "d2f265f09476d132d1ca8253b5f54dc74a1a6722ebf0a57481f12dd93207d5ed";

  /**
   * The unit-level drift-detector primitive: {@code true} iff {@code cddlBytes} is exactly the
   * pinned Dijkstra CDDL (its sha-256 equals {@link #CDDL_SHA256}). A caller replaying against a
   * fresh checkout can hand its {@code dijkstra.cddl} bytes here and fail closed on any drift,
   * mirroring the receiver-re-encodes-and-hard-errors discipline the wire uses for EB hashes.
   */
  public static boolean matchesCddl(byte[] cddlBytes) {
    return CDDL_SHA256.equals(sha256Hex(cddlBytes));
  }

  private static String sha256Hex(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }
}
