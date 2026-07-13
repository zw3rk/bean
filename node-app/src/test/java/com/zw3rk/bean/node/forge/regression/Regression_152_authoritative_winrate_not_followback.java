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
package com.zw3rk.bean.node.forge.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.forge.AdoptionStatus;
import com.zw3rk.bean.node.forge.AuthoritativeVerdictCsv;
import com.zw3rk.bean.node.forge.AuthoritativeVerdictCsv.Verdict;
import com.zw3rk.bean.node.forge.ForgeAdoptionAuthoritative;
import com.zw3rk.bean.node.forge.ForgeAdoptionOracle;
import com.zw3rk.bean.node.forge.ForgeMetricsCsv;
import com.zw3rk.bean.node.forge.ForgeMetricsCsv.ForgedBlock;
import com.zw3rk.bean.node.forge.ForgeWinRateSummary;
import com.zw3rk.bean.node.forge.ForgeWinRateSummary.Summary;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for task #152: the forge report's win rate must come from the <b>authoritative
 * on-chain oracle</b> (#150), not the proven-broken follow-back ledger. The follow-back reported
 * ~0% adoption on a stranded producer (it never received the follow-back verdict, so it folded
 * every forge into "not adopted"); the real preprod rate is ~80%. This pins the end-to-end
 * generator join + summary so a future change cannot silently reintroduce the follow-back number as
 * the headline.
 *
 * <p>The scenario mirrors preprod: 10 forged blocks parsed from a real forge-metrics row shape; the
 * (authoritative) oracle says 8 ADOPTED / 2 ORPHANED. The summary must read <b>80%</b> — and the
 * two orphans must split into one inherent (VRF) and one fixable (propagation) loss.
 */
final class Regression_152_authoritative_winrate_not_followback {

  private static final String HEADER =
      "ts_iso,slot,block_no,pool,total_ms,wake_ms,work_ms,sigma_ms,vrf_ms,kes_ms,enc_ms,"
          + "append_ms,residual_ms,hash";

  private static String h(int i) {
    return String.format("%064x", 0xBEA00000 + i);
  }

  private static String row(int i) {
    long slot = 2000 + i * 20L;
    long block = 5000 + i;
    return "2026-07-04T09:00:00Z,"
        + slot
        + ","
        + block
        + ",pool0,6,1,5,0.02,0.4,1.0,0.1,0.05,0.5,"
        + h(i);
  }

  /**
   * The authoritative oracle: 8 of 10 forged blocks settled on the real chain (preprod-like ~80%).
   */
  private static ForgeAdoptionOracle preprodLikeOracle() {
    Map<String, AdoptionStatus> byHash = new HashMap<>();
    for (int i = 0; i < 10; i++) {
      byHash.put(
          h(i).toLowerCase(Locale.ROOT), i < 8 ? AdoptionStatus.ADOPTED : AdoptionStatus.ORPHANED);
    }
    return (blockNo, hash) ->
        byHash.getOrDefault(hash.trim().toLowerCase(Locale.ROOT), AdoptionStatus.UNKNOWN);
  }

  @Test
  void authoritativeHeadlineIsEightyPercentNotZero() {
    List<String> lines = new ArrayList<>();
    lines.add(HEADER);
    for (int i = 0; i < 10; i++) {
      lines.add(row(i));
    }
    List<ForgedBlock> forged = ForgeMetricsCsv.parse(lines);
    assertEquals(10, forged.size());

    // FORGE-2 (task #196): an ORPHANED verdict is confirmed only by a SECOND empty Koios answer a
    // gap later (the first is provisional/pending, guarding against indexer lag). So the periodic
    // generator reaches the terminal orphan verdict over two runs — exactly as the deployed
    // pipeline
    // does. The two-strike guard defers the orphan verdict past lag; it does NOT change the
    // eventual
    // rate, which is still the 80% this regression pins.
    Duration gap = Duration.ofMinutes(10);
    List<Verdict> run1 =
        ForgeAdoptionAuthoritative.refresh(
            forged,
            Map.of(),
            slot -> true,
            preprodLikeOracle(),
            () -> "2026-07-06T00:00:00Z",
            () -> {},
            gap);
    // Persist + read back through the real CSV codec (the offline #152 pipeline's cache
    // round-trip).
    Map<String, Verdict> prior =
        AuthoritativeVerdictCsv.parseByHash(
            List.of(AuthoritativeVerdictCsv.render(run1).split("\n", -1)));
    List<Verdict> verdicts =
        ForgeAdoptionAuthoritative.refresh(
            forged,
            prior,
            slot -> true,
            preprodLikeOracle(),
            () -> "2026-07-06T00:11:00Z",
            () -> {},
            gap);

    // Loss classification for the two orphans: one VRF (inherent), one propagation (fixable).
    Map<String, String> loss = Map.of(h(8), "vrf", h(9), "propagation");
    Summary s = ForgeWinRateSummary.of(verdicts, loss);

    // THE acceptance: preprod ~80%, NOT the follow-back's ~0%.
    assertEquals(
        80.0, s.winRatePct(), 1e-9, "authoritative win rate must be 80%, not the broken ~0%");
    assertEquals(8, s.landed());
    assertEquals(2, s.orphaned());
    assertEquals(10, s.decided());
    assertEquals(0, s.pending());
    assertEquals(1, s.inherentLoss(), "one VRF slot-battle loss is inherent");
    assertEquals(1, s.fixableLoss(), "one propagation loss is fixable");

    String rendered = s.render("preprod");
    assertTrue(rendered.contains("80"), rendered);
  }
}
