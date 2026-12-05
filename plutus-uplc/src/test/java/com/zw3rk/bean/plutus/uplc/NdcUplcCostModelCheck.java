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
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Compares the leaves of a cost model bean builds with a shorter reference vector, and says exactly
 * which leaves it did not compare.
 *
 * <p>Used for the {@code v3-pv10-conformance} model: amaru's {@code conformance_extra.rs} embeds a
 * 297-value PlutusV3 vector for protocol version 10, while bean builds all 369 leaves of the V3
 * parameter order. The first {@code reference.length} leaves are compared one by one; the rest are
 * reported, never counted as agreeing.
 */
final class NdcUplcCostModelCheck {

  private NdcUplcCostModelCheck() {}

  /**
   * The outcome of {@link #compare}.
   *
   * @param beanLeaves how many leaves bean builds
   * @param referenceValues how many values the reference vector has
   * @param compared how many leaves were compared (the reference's length)
   * @param differences one entry per compared leaf whose value differs, or that bean does not build
   * @param notCompared the names of the leaves bean builds that the reference has no value for
   */
  record Comparison(
      int beanLeaves,
      int referenceValues,
      int compared,
      List<String> differences,
      List<String> notCompared) {}

  /**
   * Compare {@code bean} (one value per name in {@code names}, in the parameter order) with the
   * prefix-ordered {@code reference} vector.
   *
   * @throws IllegalArgumentException if {@code names} and {@code bean} differ in length
   */
  static Comparison compare(List<String> names, long[] bean, long[] reference) {
    if (names.size() != bean.length) {
      throw new IllegalArgumentException(
          "bean has " + bean.length + " values for " + names.size() + " names");
    }
    List<String> differences = new ArrayList<>();
    for (int i = 0; i < reference.length; i++) {
      if (i >= bean.length) {
        differences.add("#" + (i + 1) + " (reference only): " + reference[i]);
      } else if (bean[i] != reference[i]) {
        differences.add(
            "#"
                + (i + 1)
                + " "
                + names.get(i)
                + ": bean "
                + bean[i]
                + ", reference "
                + reference[i]);
      }
    }
    List<String> notCompared =
        reference.length >= names.size()
            ? List.of()
            : List.copyOf(names.subList(reference.length, names.size()));
    return new Comparison(
        bean.length,
        reference.length,
        Math.min(bean.length, reference.length),
        differences,
        notCompared);
  }

  /** The builtin a leaf name belongs to: the text before its first {@code -}. */
  static String builtinOfLeaf(String leaf) {
    int dash = leaf.indexOf('-');
    return dash < 0 ? leaf : leaf.substring(0, dash);
  }

  /** The distinct builtin names of {@code leaves}, in order of first appearance. */
  static List<String> builtinsOf(List<String> leaves) {
    Set<String> out = new LinkedHashSet<>();
    for (String leaf : leaves) {
      out.add(builtinOfLeaf(leaf));
    }
    return List.copyOf(out);
  }

  /**
   * The names among {@code builtins} that a {@code language} script may use at {@code
   * protocolMajor} (so whose cost an evaluation there can reach), or that match no builtin of the
   * availability table (listed as {@code ?name}, so that an unmatched name is never taken for an
   * unreachable one).
   */
  static List<String> reachable(List<String> builtins, PlutusLanguage language, int protocolMajor) {
    Map<Integer, String> upstream = BuiltinAvailability.upstreamNames();
    List<String> out = new ArrayList<>();
    for (String name : builtins) {
      UplcAst.BuiltinFunction found = null;
      for (Map.Entry<Integer, String> e : upstream.entrySet()) {
        String u = e.getValue();
        if (!u.isEmpty() && (Character.toLowerCase(u.charAt(0)) + u.substring(1)).equals(name)) {
          found = UplcAst.BuiltinFunction.byIndex(e.getKey());
          break;
        }
      }
      if (found == null) {
        out.add("?" + name);
      } else if (BuiltinAvailability.isAvailable(found, language, protocolMajor)) {
        out.add(name);
      }
    }
    return out;
  }
}
