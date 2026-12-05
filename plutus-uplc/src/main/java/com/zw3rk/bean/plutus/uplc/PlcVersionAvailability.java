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
package com.zw3rk.bean.plutus.uplc;

import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;

/**
 * Which <em>Plutus Core language versions</em> (the {@code (program M.m.p …)} triple) a script may
 * declare, per Plutus ledger language <em>and</em> major protocol version — bean's transliteration
 * of upstream {@code PlutusLedgerApi.Common.Versions.plcVersionsAvailableIn}.
 *
 * <p>This is a different axis from {@link BuiltinAvailability}: that one gates which builtin
 * <em>functions</em> a script may name, this one gates the language version the program header
 * declares. Both are keyed on the (ledger language, protocol version) pair.
 *
 * <p><b>Upstream, verbatim</b> — {@code
 * IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4}, {@code
 * plutus-ledger-api/src/PlutusLedgerApi/Common/Versions.hs:341-362}:
 *
 * <pre>
 *   plcVersionsIntroducedIn :: PlutusLedgerLanguage -&gt; Map.Map MajorProtocolVersion (Set.Set Version)
 *   plcVersionsIntroducedIn =
 *     \case
 *       PlutusV1 -&gt;
 *         Map.fromList
 *           [ (alonzoPV, Set.fromList [plcVersion100])
 *           , (vanRossemPV, Set.fromList [plcVersion110])
 *           ]
 *       PlutusV2 -&gt;
 *         Map.fromList
 *           [ (vasilPV, Set.fromList [plcVersion100])
 *           , (vanRossemPV, Set.fromList [plcVersion110])
 *           ]
 *       PlutusV3 -&gt;
 *         Map.fromList
 *           [ (changPV, Set.fromList [plcVersion100, plcVersion110])
 *           ]
 *
 *   plcVersionsAvailableIn :: PlutusLedgerLanguage -&gt; MajorProtocolVersion -&gt; Set.Set Version
 *   plcVersionsAvailableIn = collectUpTo . plcVersionsIntroducedIn
 * </pre>
 *
 * <p>with {@code alonzoPV = 5}, {@code vasilPV = 7}, {@code changPV = 9}, {@code vanRossemPV = 11}
 * ({@code PlutusLedgerApi/Common/ProtocolVersions.hs:62,68,77,86}) and {@code plcVersion100 =
 * Version 1 0 0}, {@code plcVersion110 = Version 1 1 0} ({@code PlutusCore/Version.hs:63,67}).
 * {@code collectUpTo} unions every entry whose PV is {@code <= thisPv} ({@code
 * Versions.hs:123-131}), so membership is a {@code >=} comparison against the introducing PV,
 * exactly as {@link BuiltinAvailability#isAvailable} does for builtins.
 *
 * <p><b>The table is the plutus release's ({@link PlutusRules}).</b> plutus 1.68.0.0 ({@code
 * 0768946c}, the live Leios testnet) has the same PlutusV1-V3 rows ({@code Versions.hs:362-382})
 * and knows no other version ({@code PlutusCore/Version.hs:75-76}: {@code knownVersions =
 * [plcVersion100, plcVersion110]}); so does every release the pinned and the relays' cardano-ledger
 * link. plutus 1.71.0.0 ({@code 261766ad}, rc-2026w41) adds Plutus Core 1.2.0 at {@code dijkstraPV}
 * (12) for every language ({@code Versions.hs:362-385}):
 *
 * <pre>
 *       PlutusV1 -&gt; ... , (dijkstraPV, Set.fromList [plcVersion120])
 *       PlutusV2 -&gt; ... , (dijkstraPV, Set.fromList [plcVersion120])
 *       PlutusV3 -&gt;
 *         Map.fromList
 *           [ (changPV, Set.fromList [plcVersion100, plcVersion110])
 *           , (dijkstraPV, Set.fromList [plcVersion120])
 *           ]
 * </pre>
 *
 * with {@code dijkstraPV = 12} ({@code ProtocolVersions.hs:90-91}) and {@code plcVersion120 =
 * Version 1 2 0} ({@code PlutusCore/Version.hs:71-72, 80-81}). Its PlutusV4 row is not bean's: the
 * ledger runs PlutusV4 through PlutusV3's entry points. The methods without a {@link PlutusRules}
 * read 1.68's table, the rules of every caller that names no release.
 *
 * <p><b>Enforcement point and failure class.</b> Upstream checks this in {@code mkTermToEvaluate}
 * ({@code PlutusLedgerApi/Common/Eval.hs:118-121}):
 *
 * <pre>
 *   -- check that the Plutus Core language version is available
 *   -- See Note [Checking the Plutus Core language version]
 *   unless (v `Set.member` plcVersionsAvailableIn ll pv) $
 *     throwing _ScriptDecodeError $
 *       PlutusCoreLanguageNotAvailableError v ll pv
 * </pre>
 *
 * and {@code Note [Checking the Plutus Core language version]} ({@code Eval.hs:311-316}) states
 * plainly: <i>"Since long ago this check has been in `mkTermToEvaluate`, which makes it a phase 2
 * failure."</i> So an unavailable PLC version is a <b>script evaluation failure</b>, not a phase-1
 * transaction rejection — which is exactly what raising from bean's flat decoder produces, because
 * {@code Phase2Validator.evaluateScripts} runs decode inside the per-redeemer try/catch and marks
 * the redeemer failed on any throwable.
 *
 * <p>Without this gate a script declaring {@code 2.0.0}, {@code 0.0.0} or {@code 999.0.0} — which
 * upstream fails at <em>every</em> protocol version, because the available set only ever contains
 * 1.0.0 and 1.1.0 — decoded and evaluated in bean and could return a <em>valid</em> verdict for a
 * transaction the network fails. A PlutusV1/V2 script declaring {@code 1.1.0} on a pre-vanRossem
 * chain was additionally granted Constr/Case by {@code UplcFlatDecoder}'s sums-of-products gate.
 * (BEAN-AR2-05.)
 */
public final class PlcVersionAvailability {

  private PlcVersionAvailability() {}

  /** Upstream {@code alonzoPV}. */
  private static final int ALONZO_PV = 5;

  /** Upstream {@code vasilPV}. */
  private static final int VASIL_PV = 7;

  /** Upstream {@code changPV}. */
  private static final int CHANG_PV = 9;

  /** Upstream {@code vanRossemPV}. */
  private static final int VAN_ROSSEM_PV = 11;

  /** Upstream {@code dijkstraPV} (plutus 1.71.0.0 {@code ProtocolVersions.hs:90-91}). */
  private static final int DIJKSTRA_PV = 12;

  /**
   * The sentinel "not available at any released protocol version" — upstream {@code futurePV =
   * MajorProtocolVersion maxBound}. Returned for every version outside the release's {@code
   * knownVersions} (1.68 {@code PlutusCore/Version.hs:76}: {@code [plcVersion100, plcVersion110]};
   * 1.71 {@code :81} adds {@code plcVersion120}).
   */
  public static final int NEVER = Integer.MAX_VALUE;

  /**
   * The major protocol version at which {@code version} first becomes declarable by a {@code
   * language} script under plutus 1.68's table, or {@link #NEVER} if no released protocol version
   * admits it.
   */
  public static int introducedIn(UplcAst.Version version, PlutusLanguage language) {
    return introducedIn(version, language, PlutusRules.LEGACY_1_68);
  }

  /**
   * The major protocol version at which {@code version} first becomes declarable by a {@code
   * language} script under {@code rules}' table, or {@link #NEVER} if no protocol version of that
   * release admits it.
   */
  public static int introducedIn(
      UplcAst.Version version, PlutusLanguage language, PlutusRules rules) {
    java.util.Objects.requireNonNull(rules, "rules");
    if (version.equals(UplcAst.Version.V1_2_0)) {
      return switch (rules) {
        case LEGACY_1_68 -> NEVER; // not in 1.68's knownVersions
        // 1.71 admits it in V1/V2/V3 at Dijkstra; 1.73 keeps that and adds V4 (which rides V3).
        case DIJKSTRA_1_71, DIJKSTRA_1_73 -> DIJKSTRA_PV;
      };
    }
    boolean v100 = version.major() == 1 && version.minor() == 0 && version.patch() == 0;
    boolean v110 = version.major() == 1 && version.minor() == 1 && version.patch() == 0;
    if (!v100 && !v110) {
      return NEVER; // outside upstream's knownVersions: in no plcVersionsIntroducedIn entry
    }
    return switch (language) {
      case PLUTUS_V1 -> v100 ? ALONZO_PV : VAN_ROSSEM_PV;
      case PLUTUS_V2 -> v100 ? VASIL_PV : VAN_ROSSEM_PV;
      case PLUTUS_V3 -> CHANG_PV; // both 1.0.0 and 1.1.0 land together at Chang
    };
  }

  /**
   * Whether a {@code language} script may declare {@code version} at major protocol version {@code
   * protocolMajor} under plutus 1.68's table — upstream {@code v `Set.member`
   * plcVersionsAvailableIn ll pv}.
   *
   * <p>{@link #NEVER} is treated as unreachable rather than as an ordinary bound, so an unknown
   * version cannot become available by passing an absurd protocol version.
   */
  public static boolean isAvailable(
      UplcAst.Version version, PlutusLanguage language, int protocolMajor) {
    return isAvailable(version, language, protocolMajor, PlutusRules.LEGACY_1_68);
  }

  /**
   * Whether a {@code language} script may declare {@code version} at major protocol version {@code
   * protocolMajor} under {@code rules}' table, {@code protocolMajor} being the version that release
   * reads its tables at ({@link PlutusRules#protocolVersion}).
   */
  public static boolean isAvailable(
      UplcAst.Version version, PlutusLanguage language, int protocolMajor, PlutusRules rules) {
    int introduced = introducedIn(version, language, rules);
    return introduced != NEVER && protocolMajor >= introduced;
  }
}
