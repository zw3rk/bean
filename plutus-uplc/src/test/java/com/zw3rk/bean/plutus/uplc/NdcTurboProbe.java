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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Pure aggregation of sampled allocation events for the {@code uplc-turbo} probe ({@link
 * NdcTurboProbeTest}): which allocated classes and which bean source lines account for the bytes a
 * script's evaluation allocates. Test scope; nothing here touches the evaluator.
 */
final class NdcTurboProbe {

  private NdcTurboProbe() {}

  /**
   * One sampled allocation: the allocated class, the allocating bean frame, its weight in bytes.
   */
  record Sample(String objectClass, String beanSite, long weight) {}

  /** A group's share of the sampled bytes. */
  record Share(String key, long weight, double fraction) {}

  /**
   * The {@code top} heaviest groups of {@code samples} by {@code keyOf}, heaviest first (ties by
   * key), each with its fraction of the total sampled weight. A sample whose key is {@code null} is
   * grouped under {@code "(none)"}.
   */
  static List<Share> topShares(
      List<Sample> samples, java.util.function.Function<Sample, String> keyOf, int top) {
    long total = 0;
    Map<String, Long> byKey = new TreeMap<>();
    for (Sample s : samples) {
      String k = keyOf.apply(s);
      byKey.merge(k == null ? "(none)" : k, s.weight(), Long::sum);
      total += s.weight();
    }
    final long all = total;
    List<Share> out = new ArrayList<>();
    for (var e : byKey.entrySet()) {
      out.add(new Share(e.getKey(), e.getValue(), all == 0 ? 0.0 : (double) e.getValue() / all));
    }
    out.sort(Comparator.comparingLong(Share::weight).reversed().thenComparing(Share::key));
    return out.size() > top ? out.subList(0, top) : out;
  }

  /**
   * The first frame (innermost first) that belongs to bean's own packages, as {@code
   * Class.method:line}; {@code null} when the stack holds none. {@code frames} are {@code
   * "Class.method:line"} strings, innermost first.
   */
  static String firstBeanFrame(List<String> frames) {
    for (String f : frames) {
      if (f.startsWith("com.zw3rk.bean.")) {
        return f;
      }
    }
    return null;
  }
}
