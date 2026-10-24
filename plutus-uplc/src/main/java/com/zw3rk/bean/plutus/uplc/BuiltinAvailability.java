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
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Which builtin functions a script may reference, per Plutus ledger language <em>and</em> major
 * protocol version — bean's transliteration of upstream {@code
 * PlutusLedgerApi.Common.Versions.builtinsAvailableIn}.
 *
 * <p>Adding a builtin to Plutus is backwards compatible, so upstream keeps <b>one</b> {@code
 * DefaultFun} enumeration and one flat tag assignment shared by every language; what differs per
 * language is only <em>when</em> a tag became usable on-chain. The gate is applied at <b>script
 * deserialisation</b> (upstream {@code Common/SerialisedScript.hs scriptCBORDecoder}'s {@code
 * checkBuiltin}), which makes an unavailable builtin a <b>phase-1</b> error for cardano-node — the
 * transaction is rejected outright, not merely marked phase-2-invalid.
 *
 * <p>Availability is keyed on the <b>pair</b> (language, protocol version), never on the language
 * alone: {@code serialiseData} enters PlutusV2 at Vasil (PV7) but PlutusV1 only at van Rossem
 * (PV11); the secp256k1 pair enters PlutusV2 at Valentine (PV8); {@code integerToByteString} enters
 * PlutusV2 at Plomin (PV10) while the BLS batch it was released alongside in PlutusV3 (Chang, PV9)
 * does not reach PlutusV2 until PV11. A language-only predicate cannot express that, which is why
 * {@link #isAvailable} takes both.
 *
 * <p>The data lives in the classpath resource {@code
 * /builtin-availability/builtins-introduced-in.txt}, whose header records the exact upstream commit
 * it was derived from and the cross-checks performed — the same provenance discipline as {@code
 * /cost-model/param-order/plutus-V*.txt}. Nothing here is inferred from bean's own cost-model
 * parameter order: that order deliberately <em>over-includes</em> (the PlutusV1 order carries
 * {@code serialiseData}, a batch-2 builtin PlutusV1 does not get until PV11), so it is not an
 * availability oracle.
 *
 * <p>Note that at van Rossem (PV11) upstream enables every released builtin through batch 6 (tags
 * 0..100, the whole of this table) in <b>every</b> language, so this gate is a no-op at PV≥11 and
 * only constrains earlier protocol versions — including PV10, the currently deployed mainnet one.
 * Later upstream batches (batch 7: tags 101+ such as MultiIndexArray and Policies) are not
 * canonical at this pin and stay ungated here only because {@code UplcAst} rejects those tags
 * outright before this gate is ever consulted. That mirrors upstream exactly.
 */
public final class BuiltinAvailability {

  private BuiltinAvailability() {}

  /** The classpath resource carrying the vendored availability table. */
  private static final String RESOURCE = "/builtin-availability/builtins-introduced-in.txt";

  /**
   * The sentinel "not available at any released protocol version" — upstream {@code futurePV =
   * MajorProtocolVersion maxBound}. Written {@code -} in the resource.
   */
  public static final int NEVER = Integer.MAX_VALUE;

  /** The parsed table: per-language introducing PV by flat tag, plus its provenance columns. */
  private record Table(
      Map<PlutusLanguage, int[]> introducedIn, int[] tags, Map<Integer, String> upstreamNames) {}

  private static final Table TABLE = load();

  /**
   * The major protocol version in which {@code builtin} first becomes usable in {@code language},
   * or {@link #NEVER} if no released protocol version enables it there.
   */
  public static int introducedIn(UplcAst.BuiltinFunction builtin, PlutusLanguage language) {
    int[] byTag = TABLE.introducedIn().get(language);
    int tag = builtin.index();
    return (tag >= 0 && tag < byTag.length) ? byTag[tag] : NEVER;
  }

  /**
   * Whether {@code builtin} may appear in a {@code language} script at major protocol version
   * {@code protocolMajor} — upstream {@code f `Set.member` builtinsAvailableIn ll pv}.
   *
   * <p>Upstream assumes monotonicity <em>within</em> a language (once introduced, never withdrawn),
   * so this is a single {@code <=} comparison, exactly like upstream's {@code collectUpTo}. {@link
   * #NEVER} is treated as unreachable rather than as an ordinary bound, so a builtin with no
   * availability row cannot become available by passing an absurd protocol version.
   */
  public static boolean isAvailable(
      UplcAst.BuiltinFunction builtin, PlutusLanguage language, int protocolMajor) {
    int introduced = introducedIn(builtin, language);
    return introduced != NEVER && protocolMajor >= introduced;
  }

  /**
   * The full set of builtins available in {@code language} at {@code protocolMajor} — bean's {@code
   * builtinsAvailableIn}. Used by tests and diagnostics; the decode gate calls {@link #isAvailable}
   * per builtin instead.
   */
  public static Set<UplcAst.BuiltinFunction> availableIn(
      PlutusLanguage language, int protocolMajor) {
    var out = EnumSet.noneOf(UplcAst.BuiltinFunction.class);
    for (UplcAst.BuiltinFunction b : UplcAst.BuiltinFunction.values()) {
      if (isAvailable(b, language, protocolMajor)) {
        out.add(b);
      }
    }
    return out;
  }

  /**
   * The flat tags the availability table covers, ascending — pinned by {@code
   * BuiltinAvailabilityTest}.
   */
  static int[] coveredTags() {
    return TABLE.tags().clone();
  }

  /** The upstream {@code DefaultFun} constructor name recorded for each covered tag. */
  static Map<Integer, String> upstreamNames() {
    return TABLE.upstreamNames();
  }

  // ── resource loading ────────────────────────────────────────────────────────

  private static Table load() {
    PlutusLanguage[] languages = PlutusLanguage.values();
    var rows = new TreeMap<Integer, int[]>();
    var names = new TreeMap<Integer, String>();

    try (InputStream in = BuiltinAvailability.class.getResourceAsStream(RESOURCE)) {
      if (in == null) {
        throw new IllegalStateException("builtin-availability resource not found: " + RESOURCE);
      }
      try (var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
        String line;
        while ((line = reader.readLine()) != null) {
          String trimmed = line.strip();
          if (trimmed.isEmpty() || trimmed.startsWith("#")) {
            continue; // provenance header / batch grouping comments / blank lines
          }
          // <flat tag> <upstream DefaultFun ctor> <introducing PV, one per Plutus language>
          String[] f = trimmed.split("\\s+");
          if (f.length != 2 + languages.length) {
            throw new IllegalStateException(
                "builtin-availability: expected "
                    + (2 + languages.length)
                    + " fields (tag, name, one PV per Plutus language), got "
                    + f.length
                    + ": "
                    + trimmed);
          }
          int tag = Integer.parseInt(f[0]);
          int[] perLanguage = new int[languages.length];
          for (int i = 0; i < languages.length; i++) {
            perLanguage[i] = "-".equals(f[2 + i]) ? NEVER : Integer.parseInt(f[2 + i]);
          }
          if (rows.put(tag, perLanguage) != null) {
            throw new IllegalStateException("builtin-availability: duplicate tag " + tag);
          }
          names.put(tag, f[1]);
        }
      }
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + RESOURCE, e);
    }

    if (rows.isEmpty()) {
      throw new IllegalStateException("builtin-availability: table is empty");
    }
    int maxTag = rows.lastKey();
    var introducedIn = new EnumMap<PlutusLanguage, int[]>(PlutusLanguage.class);
    for (PlutusLanguage language : languages) {
      int[] byTag = new int[maxTag + 1];
      // A tag absent from the table is unknown to the gate and therefore never available; the
      // decoder rejects such tags before consulting this class anyway (UplcAst.byIndex), so NEVER
      // is the fail-closed default rather than a reachable verdict.
      Arrays.fill(byTag, NEVER);
      introducedIn.put(language, byTag);
    }
    for (var e : rows.entrySet()) {
      for (int i = 0; i < languages.length; i++) {
        introducedIn.get(languages[i])[e.getKey()] = e.getValue()[i];
      }
    }
    return new Table(
        Map.copyOf(introducedIn),
        rows.keySet().stream().mapToInt(Integer::intValue).toArray(),
        Map.copyOf(names));
  }
}
