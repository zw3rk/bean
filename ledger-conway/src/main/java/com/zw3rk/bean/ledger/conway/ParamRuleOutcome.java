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
package com.zw3rk.bean.ledger.conway;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * The outcome of judging one {@link ParamShadow.Sample} under two parameter sets.
 *
 * @param gFail the rules that fail under G (the parameters the mempool used)
 * @param b1Fail the rules that fail under B1
 * @param b1Detail the failure text under B1, per rule (for the example log)
 * @param gDetail the failure text under G, per rule
 * @param skipped {@code null} when judged, else why not ("seam", "state", "error")
 */
public record ParamRuleOutcome(
    Set<ParamRule> gFail,
    Set<ParamRule> b1Fail,
    Map<ParamRule, String> b1Detail,
    Map<ParamRule, String> gDetail,
    String skipped) {

  /** Judged, nothing fails under either set. */
  public static ParamRuleOutcome clean() {
    return new ParamRuleOutcome(
        EnumSet.noneOf(ParamRule.class),
        EnumSet.noneOf(ParamRule.class),
        new EnumMap<>(ParamRule.class),
        new EnumMap<>(ParamRule.class),
        null);
  }

  /** Not judged. */
  public static ParamRuleOutcome skipped(String reason) {
    return new ParamRuleOutcome(
        EnumSet.noneOf(ParamRule.class),
        EnumSet.noneOf(ParamRule.class),
        new EnumMap<>(ParamRule.class),
        new EnumMap<>(ParamRule.class),
        reason);
  }
}
