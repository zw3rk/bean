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
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** The outcome of running one era: a {@link RuleResult} per rule, sorted by rule name. */
public final class EraResult {

  private final EraContext context;
  private final Map<String, RuleResult> rules = new TreeMap<>();

  EraResult(EraContext context) {
    this.context = context;
  }

  void put(String rule, RuleResult result) {
    rules.put(rule, result);
  }

  public EraContext context() {
    return context;
  }

  public Map<String, RuleResult> rules() {
    return rules;
  }

  /** Every divergence of every rule. */
  public List<Divergence> divergences() {
    List<Divergence> all = new ArrayList<>();
    rules.values().forEach(r -> all.addAll(r.divergences()));
    return all;
  }
}
