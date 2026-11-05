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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/** Ordered roles of a transaction hierarchy, resolved against one original UTxO view. */
public final class TxInputPlan {
  private final List<TxLevelProjection.TxLevel> levels;
  private final List<Transaction.Input> collateral;
  private final Transaction.Output collateralReturn;

  public TxInputPlan(List<TxLevelProjection.TxLevel> levels, Transaction.Collateral collateral) {
    this.levels = List.copyOf(levels);
    this.collateral = List.copyOf(collateral.inputs());
    this.collateralReturn = collateral.returnOutput();
  }

  public List<TxLevelProjection.TxLevel> levels() {
    return levels;
  }

  public List<Transaction.Input> collateral() {
    return collateral;
  }

  public Transaction.Output collateralReturn() {
    return collateralReturn;
  }

  /** Deduplicate only lookups, never the roles and their order. */
  public Resolved resolve(Function<Transaction.Input, Optional<UtxoEntry>> lookup) {
    Map<Transaction.Input, Optional<UtxoEntry>> fetched = new LinkedHashMap<>();
    for (var level : levels) {
      for (var input : level.inputs()) fetched.computeIfAbsent(input, lookup);
      for (var input : level.referenceInputs()) fetched.computeIfAbsent(input, lookup);
    }
    for (var input : collateral) fetched.computeIfAbsent(input, lookup);
    Map<Transaction.Input, UtxoEntry> scriptInputs = new LinkedHashMap<>();
    for (var level : levels) {
      for (var input : level.inputs())
        fetched.get(input).ifPresent(v -> scriptInputs.put(input, v));
      for (var input : level.referenceInputs())
        fetched.get(input).ifPresent(v -> scriptInputs.put(input, v));
    }
    List<Transaction.Input> missing = new ArrayList<>();
    fetched.forEach(
        (input, entry) -> {
          if (entry.isEmpty()) missing.add(input);
        });
    return new Resolved(Map.copyOf(fetched), Map.copyOf(scriptInputs), List.copyOf(missing));
  }

  /** Missing entries remain distinct from a successfully resolved empty script set. */
  public record Resolved(
      Map<Transaction.Input, Optional<UtxoEntry>> entries,
      Map<Transaction.Input, UtxoEntry> scriptInputs,
      List<Transaction.Input> missing) {
    public void requireComplete() {
      if (!missing.isEmpty()) throw new ValidationException("transaction input not found in UTxO");
    }
  }
}
