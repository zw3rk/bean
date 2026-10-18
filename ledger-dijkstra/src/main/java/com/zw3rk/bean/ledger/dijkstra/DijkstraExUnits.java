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
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * {@code getTotalExUnits} (cardano-ledger {@code 9df9f98c}, {@code Dijkstra/Tx.hs:417-422}): the
 * redeemers whose declared units the minimum fee, {@code ExUnitsTooBigUTxO} and the block ex-units
 * sum all read. Below W42 that is the top transaction's own redeemers. At W42 it is the top plus
 * every sub-transaction.
 */
public final class DijkstraExUnits {

  private DijkstraExUnits() {}

  /**
   * The redeemers {@code generation} sums. Below W42, and when {@code subs} is empty, the top's own
   * redeemers. At W42, those plus each sub-transaction's, in sub-transaction order.
   */
  public static List<WitnessSet.Redeemer> total(
      LeiosPrototype generation, WitnessSet top, List<WitnessSet> subs) {
    List<WitnessSet.Redeemer> topRedeemers = top == null ? List.of() : top.redeemers();
    if (generation == null
        || !generation.atLeast(LeiosPrototype.W42)
        || subs == null
        || subs.isEmpty()) {
      return topRedeemers;
    }
    List<WitnessSet.Redeemer> out = new ArrayList<>(topRedeemers);
    for (WitnessSet sub : subs) {
      if (sub != null) {
        out.addAll(sub.redeemers());
      }
    }
    return List.copyOf(out);
  }

  /**
   * {@link #total(LeiosPrototype, WitnessSet, List)} of a decoded transaction. A witness set the
   * Conway decoder left empty is typed by {@link DijkstraPhase2.Witnesses#of}, which refuses a
   * generation below W42; callers that already catch that refusal keep catching it.
   */
  public static List<WitnessSet.Redeemer> total(DijkstraTx.DecodedTransaction tx) {
    Objects.requireNonNull(tx, "tx");
    LeiosPrototype generation = tx.body().prototype();
    WitnessSet top =
        tx.witnessSet()
            .orElseGet(() -> DijkstraPhase2.Witnesses.of(tx.rawWitnessSet(), generation).typed());
    if (generation == null || !generation.atLeast(LeiosPrototype.W42)) {
      return top.redeemers();
    }
    List<WitnessSet> subs = new ArrayList<>();
    for (SubTransaction sub : tx.body().subTransactionsDecoded().orElse(List.of())) {
      subs.add(
          sub.witnessSet()
              .orElseGet(
                  () -> DijkstraPhase2.Witnesses.of(sub.rawWitnessSet(), generation).typed()));
    }
    return total(generation, top, subs);
  }
}
