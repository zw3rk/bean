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

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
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
 * matches the constant, or a bumped sha with no re-vendor — fails closed at unit-test speed ({@code
 * PinnedCddlDriftTest}) instead of diverging silently on the wire. This is the unit-level half of
 * the M9.2 drift detector ({@code lode/plan/m9.2-authoritative-leios-eb-validation.md} §3.4); the
 * integration half is {@code SyntheticLeiosEbDivergenceIT}.
 *
 * <p><b>One pin per generation.</b> {@link #COMMIT} and its two shas are the pin of {@link
 * LeiosPrototype#NONE}, unchanged. {@link LeiosPrototype#W42} ({@code rc-2026w41}) has its own:
 * {@link #W41_COMMIT}, {@link #W41_CDDL_SHA256} and {@link #W41_GOLDEN_TX_SHA256}, over a second
 * vendored CDDL and golden transaction; {@link LeiosPrototype#W49} ({@code rc-2026w49}, leios-main)
 * a third: {@link #W49_COMMIT}, {@link #W49_CDDL_SHA256} and {@link #W49_GOLDEN_TX_SHA256}. The
 * {@code LeiosPrototype} forms select the pin of a generation.
 */
public final class PinnedCddl {

  private PinnedCddl() {}

  /**
   * {@code input-output-hk/cardano-ledger} commit (2026-07-05) — the exact ledger revision the
   * <b>deployed magic-164</b> Leios prototype network is pinned to (its {@code cabal.project} pin).
   * Wire artifact: {@code eras/dijkstra/impl/cddl/data/dijkstra.cddl}; semantics: {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/}.
   *
   * <p><b>Reconciled from {@code 29c7e30…} (2026-06-20) — M9.2 P0.</b> The fragile
   * <em>transaction-level</em> grammar is <b>byte-stable</b> across the bump: the {@code git diff}
   * of {@code dijkstra.cddl} touches only the consensus-level header/block-body/certificate region
   * ({@code header_body} gained {@code leios_certified}/{@code leios_announcement}; {@code
   * block_body} went 3-tuple→4-tuple with {@code leios_certificate}; a real {@code
   * leios_certificate} definition landed), all already decoded by the {@code consensus} module (the
   * deployed prototype wire — {@code NonSegregatedBlockBody}, {@code
   * Regression_167_dijkstra_header_body_12field}, {@code
   * Regression_125_dijkstra_leios_cert_definite_list}). The {@code transaction_body} keys this
   * validator decodes — <b>14</b> guards, <b>23</b> sub_transactions, <b>25</b> direct_deposits,
   * <b>26</b> account_balance_intervals, and the sub-body's <b>24</b> required_top_level_guards —
   * are <b>identical</b> at both pins, and the golden {@code tx.cbor} is byte-identical too (same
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

  /**
   * {@code IntersectMBO/cardano-ledger} commit of the {@code rc-2026w41} Leios release
   * (cardano-node {@code 715b8d2a}, {@code cabal.project}; {@code reports/leios-w41-delta.md},
   * "Pins read"). Wire artifact {@code eras/dijkstra/impl/cddl/data/dijkstra.cddl}. The {@link
   * LeiosPrototype#W42} generation is read against it; {@link LeiosPrototype#NONE} keeps {@link
   * #COMMIT}.
   *
   * <p>Against the CDDL of {@code d93c6546}, the ledger the w36 line runs, it changes the header
   * ({@code header_version_info}, {@code eb_references_announcement}) and adds the parameter-update
   * keys 49 to 56 and witness-set key 8, {@code ? 8 : nonempty_set<plutus_v4_script>} ({@code
   * dijkstra.cddl:871}). The file vendored for {@link #COMMIT} stays as it is.
   */
  public static final String W41_COMMIT = "505fa72260632fca6df33e18e18719730bf9a460";

  /**
   * Lower-case hex sha-256 of {@code eras/dijkstra/impl/cddl/data/dijkstra.cddl} at {@link
   * #W41_COMMIT} (945 lines, 29,284 bytes). Vendored verbatim beside the w36 file, at {@code
   * ledger-dijkstra/src/test/resources/golden/dijkstra-w41.cddl}; {@code PinnedCddlW41DriftTest}
   * asserts the two agree.
   */
  public static final String W41_CDDL_SHA256 =
      "a34ac77a567eb41054e8ca756a66449e95919e4dbf339b5750b0d8a87807b3d1";

  /**
   * Lower-case hex sha-256 of {@code eras/dijkstra/impl/golden/tx.cbor} at {@link #W41_COMMIT},
   * vendored at {@code ledger-dijkstra/src/test/resources/golden/dijkstra-tx-w41.cbor}. Unlike the
   * w36 golden it carries witness-set key 8, in the top-level witness set and in its
   * sub-transaction's.
   */
  public static final String W41_GOLDEN_TX_SHA256 =
      "0d0161f67a79e7270ef41bd3f0f7c28f33ba604238d083dc8e67e322f58df595";

  /**
   * {@code IntersectMBO/cardano-ledger} commit of the {@code rc-2026w49} leios-main line ({@code
   * 7e72138b4}, "Follow #6226 in POOLUPDATE and its tests", the pin of cardano-node {@code
   * 2d43d1c55} that the re-tagged rc-2026w49, ouroboros-leios {@code f29ddfb0e}, builds; it
   * replaced {@code cf400247}, whose {@code dijkstra.cddl} and golden {@code tx.cbor} it leaves
   * byte for byte unchanged). The {@link LeiosPrototype#W49} generation is read against it. {@link
   * LeiosPrototype#W42} keeps {@link #W41_COMMIT}.
   *
   * <p>Against the W42 CDDL it uncompresses the BLS key material ({@code dijkstra.cddl:488} {@code
   * bls_key = [bls_pubkey : bytes .size 192, bls_possession_proof : bytes .size 96]},
   * cardano-ledger #6290) and resolves the type-level proof of possession (#6226). The W42 vendored
   * files stay as they are.
   */
  public static final String W49_COMMIT = "7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f";

  /**
   * Lower-case hex sha-256 of {@code eras/dijkstra/impl/cddl/data/dijkstra.cddl} at {@link
   * #W49_COMMIT} (954 lines, 29,721 bytes). Vendored verbatim beside the W42 file, at {@code
   * ledger-dijkstra/src/test/resources/golden/dijkstra-w49.cddl}; {@code PinnedCddlW49DriftTest}
   * asserts the two agree.
   */
  public static final String W49_CDDL_SHA256 =
      "2d143bcb6763aa6d7512e9102df769ab3fc1f11549e553f568bab31741867c78";

  /**
   * Lower-case hex sha-256 of the golden {@code eras/dijkstra/impl/golden/tx.cbor} at {@link
   * #W49_COMMIT} (15,666 bytes). Vendored at {@code
   * ledger-dijkstra/src/test/resources/golden/dijkstra-tx-w49.cbor}.
   */
  public static final String W49_GOLDEN_TX_SHA256 =
      "1c3b62fdcaa22f0d19f49773d26b9861a44a51b80bbd6c6b646323b79767d98f";

  /**
   * The ledger commit {@code prototype} is read against: {@link #COMMIT}, {@link #W41_COMMIT} or
   * {@link #W49_COMMIT}.
   */
  public static String commit(LeiosPrototype prototype) {
    return switch (prototype) {
      case NONE -> COMMIT;
      // W42's base is the rc-2026w41 pin.
      case W42 -> W41_COMMIT;
      case W49, W51, W51A, V12_0 -> W49_COMMIT;
    };
  }

  /**
   * The pinned CDDL sha-256 of {@code prototype}: {@link #CDDL_SHA256}, {@link #W41_CDDL_SHA256} or
   * {@link #W49_CDDL_SHA256}.
   */
  public static String cddlSha256(LeiosPrototype prototype) {
    return switch (prototype) {
      case NONE -> CDDL_SHA256;
      case W42 -> W41_CDDL_SHA256;
      case W49, W51, W51A, V12_0 -> W49_CDDL_SHA256;
    };
  }

  /** The pinned golden-transaction sha-256 of {@code prototype}. */
  public static String goldenTxSha256(LeiosPrototype prototype) {
    return switch (prototype) {
      case NONE -> GOLDEN_TX_SHA256;
      case W42 -> W41_GOLDEN_TX_SHA256;
      case W49, W51, W51A, V12_0 -> W49_GOLDEN_TX_SHA256;
    };
  }

  /**
   * {@link #matchesCddl(byte[])} for the CDDL of {@code prototype}: {@code true} iff the sha-256 of
   * {@code cddlBytes} is {@link #cddlSha256(LeiosPrototype)}. Each generation refuses the other's
   * file.
   */
  public static boolean matchesCddl(byte[] cddlBytes, LeiosPrototype prototype) {
    return cddlSha256(prototype).equals(sha256Hex(cddlBytes));
  }

  private static String sha256Hex(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }
}
