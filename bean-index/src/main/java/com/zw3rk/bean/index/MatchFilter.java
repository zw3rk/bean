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
package com.zw3rk.bean.index;

import java.util.OptionalLong;

/**
 * The non-pattern filters Kupo's {@code /matches} accepts (ADR-0011, Tier&nbsp;1): spentness
 * (all / spent-only / unspent-only), inclusive created/spent slot ranges, and the result order.
 * Immutable; build with the {@code ALL} base and the {@code with*} refiners.
 */
public record MatchFilter(
    Spentness spentness,
    OptionalLong createdAfter,
    OptionalLong createdBefore,
    OptionalLong spentAfter,
    OptionalLong spentBefore,
    Order order) {

  public enum Spentness {
    ALL,
    SPENT,
    UNSPENT
  }

  public enum Order {
    OLDEST_FIRST,
    MOST_RECENT_FIRST
  }

  /** Everything, oldest-first, no range bounds. */
  public static final MatchFilter ALL =
      new MatchFilter(
          Spentness.ALL,
          OptionalLong.empty(),
          OptionalLong.empty(),
          OptionalLong.empty(),
          OptionalLong.empty(),
          Order.OLDEST_FIRST);

  public static MatchFilter unspent() {
    return ALL.withSpentness(Spentness.UNSPENT);
  }

  public static MatchFilter spent() {
    return ALL.withSpentness(Spentness.SPENT);
  }

  public MatchFilter withSpentness(Spentness s) {
    return new MatchFilter(s, createdAfter, createdBefore, spentAfter, spentBefore, order);
  }

  public MatchFilter withOrder(Order o) {
    return new MatchFilter(spentness, createdAfter, createdBefore, spentAfter, spentBefore, o);
  }

  public MatchFilter withCreatedAfter(long slot) {
    return new MatchFilter(
        spentness, OptionalLong.of(slot), createdBefore, spentAfter, spentBefore, order);
  }

  public MatchFilter withCreatedBefore(long slot) {
    return new MatchFilter(
        spentness, createdAfter, OptionalLong.of(slot), spentAfter, spentBefore, order);
  }

  public MatchFilter withSpentAfter(long slot) {
    return new MatchFilter(
        spentness, createdAfter, createdBefore, OptionalLong.of(slot), spentBefore, order);
  }

  public MatchFilter withSpentBefore(long slot) {
    return new MatchFilter(
        spentness, createdAfter, createdBefore, spentAfter, OptionalLong.of(slot), order);
  }

  /** Does {@code m} satisfy the spentness + range filters? (Pattern selection happens earlier.) */
  public boolean accepts(Match m) {
    boolean unspent = m.isUnspent();
    if (spentness == Spentness.UNSPENT && !unspent) {
      return false;
    }
    if (spentness == Spentness.SPENT && unspent) {
      return false;
    }
    long created = m.createdAt().slot();
    if (createdAfter.isPresent() && created < createdAfter.getAsLong()) {
      return false;
    }
    if (createdBefore.isPresent() && created > createdBefore.getAsLong()) {
      return false;
    }
    if (spentAfter.isPresent() || spentBefore.isPresent()) {
      if (unspent) {
        return false; // a spent-range bound excludes still-unspent outputs
      }
      long spentSlot = m.spent().orElseThrow().point().slot();
      if (spentAfter.isPresent() && spentSlot < spentAfter.getAsLong()) {
        return false;
      }
      if (spentBefore.isPresent() && spentSlot > spentBefore.getAsLong()) {
        return false;
      }
    }
    return true;
  }
}
