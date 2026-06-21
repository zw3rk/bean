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
package com.zw3rk.bean.sentry.forktracker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.sentry.forktracker.LostTxFateClassifier.Fate;
import com.zw3rk.bean.sentry.forktracker.LostTxFateClassifier.TxFate;
import com.zw3rk.bean.sentry.forktracker.LostTxFateClassifier.WinningBlock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class LostTxFateClassifierTest {

  // Convenience: a winning-chain block with tx-ids and (optionally) the inputs each spends.
  private static WinningBlock win(String hash, Set<String> txs) {
    return new WinningBlock(hash, txs, Map.of());
  }

  private static WinningBlock win(String hash, Set<String> txs, Map<String, Set<String>> spends) {
    return new WinningBlock(hash, txs, spends);
  }

  @Test
  void reincludedWhenTheSameTxIdReappearsInTheWinningChain() {
    // Lost block held {ta, tb}. The winning chain later re-includes tb in block "wb".
    List<TxFate> fates =
        LostTxFateClassifier.classify(
            "preview",
            "anchor00",
            "loser01",
            List.of("ta", "tb"),
            Map.of(), // no inputs known for the lost txs
            List.of(win("wa", Set.of("tx9")), win("wb", Set.of("tb", "tx7"))));

    Map<String, TxFate> byTx = byTx(fates);
    assertEquals(Fate.REINCLUDED, byTx.get("tb").fate());
    assertEquals("wb", byTx.get("tb").winningBlockHash());
    // ta never reappears and nothing spends its inputs (none known) → orphaned.
    assertEquals(Fate.ORPHANED, byTx.get("ta").fate());
    assertEquals("", byTx.get("ta").winningBlockHash());
  }

  @Test
  void conflictingWhenADifferentWinningTxSpendsTheLostTxsInput() {
    // Lost tx "ta" spent outref "u1#0". A DIFFERENT winning tx "tw" spends the same outref →
    // ta can never be re-included (double-spend the loser lost).
    List<TxFate> fates =
        LostTxFateClassifier.classify(
            "preview",
            "anchor00",
            "loser01",
            List.of("ta"),
            Map.of("ta", Set.of("u1#0")),
            List.of(win("wc", Set.of("tw"), Map.of("tw", Set.of("u1#0")))));

    TxFate ta = byTx(fates).get("ta");
    assertEquals(Fate.CONFLICTING, ta.fate());
    assertEquals("wc", ta.winningBlockHash());
  }

  @Test
  void reincludedBeatsConflicting() {
    // If the SAME tx-id reappears, that is reinclusion even if some input also looks contended:
    // reinclusion is the strongest, unambiguous evidence (same id, accepted on the winning chain).
    List<TxFate> fates =
        LostTxFateClassifier.classify(
            "preview",
            "anchor00",
            "loser01",
            List.of("ta"),
            Map.of("ta", Set.of("u1#0")),
            List.of(win("wd", Set.of("ta"), Map.of("ta", Set.of("u1#0")))));
    assertEquals(Fate.REINCLUDED, byTx(fates).get("ta").fate());
  }

  @Test
  void selfSpendByTheSameTxIdIsNotConflicting() {
    // A winning tx with the SAME id spending the SAME input is the lost tx itself making the
    // winning chain — reinclusion, never a conflict.
    List<TxFate> fates =
        LostTxFateClassifier.classify(
            "preview",
            "anchor00",
            "loser01",
            List.of("ta"),
            Map.of("ta", Set.of("u1#0")),
            List.of(win("we", Set.of("ta"), Map.of("ta", Set.of("u1#0", "u2#1")))));
    assertEquals(Fate.REINCLUDED, byTx(fates).get("ta").fate());
  }

  @Test
  void orphanedWhenNeitherTxIdNorInputsAppear() {
    List<TxFate> fates =
        LostTxFateClassifier.classify(
            "preview",
            "anchor00",
            "loser01",
            List.of("ta", "tb"),
            Map.of("ta", Set.of("u1#0"), "tb", Set.of("u2#0")),
            List.of(win("wf", Set.of("zz"), Map.of("zz", Set.of("u9#9")))));
    assertEquals(Fate.ORPHANED, byTx(fates).get("ta").fate());
    assertEquals(Fate.ORPHANED, byTx(fates).get("tb").fate());
  }

  @Test
  void everyLostTxGetsExactlyOneFateRow() {
    List<TxFate> fates =
        LostTxFateClassifier.classify(
            "preview", "anchor00", "loser01", List.of("ta", "tb", "tc"), Map.of(), List.of());
    assertEquals(3, fates.size());
    assertTrue(fates.stream().allMatch(f -> f.fate() == Fate.ORPHANED));
    assertTrue(fates.stream().allMatch(f -> f.network().equals("preview")));
    assertTrue(fates.stream().allMatch(f -> f.losingBlockHash().equals("loser01")));
  }

  private static Map<String, TxFate> byTx(List<TxFate> fates) {
    return fates.stream().collect(java.util.stream.Collectors.toMap(TxFate::txId, f -> f));
  }
}
