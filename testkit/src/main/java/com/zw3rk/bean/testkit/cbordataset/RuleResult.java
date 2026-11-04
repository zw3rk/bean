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
package com.zw3rk.bean.testkit.cbordataset;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** What one rule produced: its state, per-category counts, outcome counts and divergences. */
public final class RuleResult {

  /** Samples in one category and how many of them agreed with the reference. */
  public static final class Counts {
    private int total;
    private int agree;

    public int total() {
      return total;
    }

    public int agree() {
      return agree;
    }
  }

  private final RuleMapping mapping;
  private final List<Sample> samples = new ArrayList<>();
  private final Map<String, Counts> byCategory = new TreeMap<>();
  private final Map<Outcome, Integer> outcomes = new EnumMap<>(Outcome.class);
  private final List<Divergence> divergences = new ArrayList<>();
  private int notRun;

  RuleResult(RuleMapping mapping) {
    this.mapping = mapping;
    for (Outcome o : Outcome.values()) {
      outcomes.put(o, 0);
    }
  }

  void record(Sample s, Outcome outcome, Divergence divergence) {
    samples.add(s);
    Counts c = byCategory.computeIfAbsent(s.category(), k -> new Counts());
    c.total++;
    outcomes.merge(outcome, 1, Integer::sum);
    if (divergence == null) {
      c.agree++;
    } else {
      divergences.add(divergence);
    }
  }

  void recordNotRun(Sample s) {
    samples.add(s);
    byCategory.computeIfAbsent(s.category(), k -> new Counts()).total++;
    notRun++;
  }

  public RuleMapping mapping() {
    return mapping;
  }

  /** Every sample of this rule, in corpus order. */
  public List<Sample> samples() {
    return samples;
  }

  /** Counts per category ({@code valid}, {@code invalid-zap-0}, ...). */
  public Map<String, Counts> byCategory() {
    return byCategory;
  }

  /** How many samples ended in each outcome class. */
  public Map<Outcome, Integer> outcomes() {
    return outcomes;
  }

  /** Samples of an UNMAPPED rule: counted, but not run. */
  public int notRun() {
    return notRun;
  }

  public List<Divergence> divergences() {
    return divergences;
  }

  /** Samples in categories whose name starts with {@code prefix}, summed. */
  int total(String prefix, boolean exact) {
    return sum(prefix, exact, true);
  }

  int agree(String prefix, boolean exact) {
    return sum(prefix, exact, false);
  }

  private int sum(String prefix, boolean exact, boolean total) {
    int n = 0;
    for (Map.Entry<String, Counts> e : byCategory.entrySet()) {
      boolean match = exact ? e.getKey().equals(prefix) : e.getKey().startsWith(prefix);
      if (match) {
        n += total ? e.getValue().total : e.getValue().agree;
      }
    }
    return n;
  }
}
