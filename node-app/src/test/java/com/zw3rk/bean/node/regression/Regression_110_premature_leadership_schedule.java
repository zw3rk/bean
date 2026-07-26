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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.HeaderMonitor;
import com.zw3rk.bean.node.LeadershipScheduleEmitter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for #110: {@code --leadership-ical} wrote {@code leadership-1337.ics} (the
 * <em>next</em> epoch) very early in epoch 1336 — long before η for epoch 1337 froze at the
 * randomness-stabilisation window — so the file was computed from a still-evolving candidate nonce
 * and was unreliable (it would change as more blocks came in). bean's <em>current</em>-epoch
 * schedule was always correct; only the prematurely-emitted next-epoch one was wrong.
 *
 * <p>The fix gates the next-epoch emit on {@link LeadershipScheduleEmitter#nextEpochNonceStable},
 * which mirrors the candidate-freeze rule in {@code PraosNonces}: η for {@code cur+1} is final only
 * once {@code liveSlot + stabilityWindow >= firstSlotOf(cur+1)}. This pins that, on Preview, an
 * early-epoch emit is withheld and a from-freeze-point emit is allowed — using bean's real Preview
 * epoch schedule and stabilisation window (k=432 ⇒ 80k = 34560 slots), not hand-picked constants.
 */
final class Regression_110_premature_leadership_schedule {

  @Test
  void theNextEpochScheduleIsWithheldUntilItsNonceFreezes() {
    EpochSchedule preview = EpochSchedule.forNetwork("preview");
    long stab =
        HeaderMonitor.randomnessStabilisationWindow(HeaderMonitor.securityParam(2)); // 34560
    long firstSlot1337 = preview.firstSlotOf(1337);
    long freeze = firstSlot1337 - stab;

    // bean emitted leadership-1337.ics ~early in epoch 1336 — well before the freeze point.
    long earlyInEpoch1336 = preview.firstSlotOf(1336) + 1_000L;
    assertFalse(
        LeadershipScheduleEmitter.epochNonceStable(earlyInEpoch1336, firstSlot1337, stab),
        "early in epoch 1336 η_1337 is still evolving — the next-epoch schedule must be withheld");

    // Right up to the freeze point a late block can still change η_1337.
    assertFalse(
        LeadershipScheduleEmitter.epochNonceStable(freeze - 1, firstSlot1337, stab),
        "one slot before the randomness-stabilisation point η_1337 is not yet final");

    // From the freeze point on η_1337 is frozen — the schedule is now authoritative.
    assertTrue(
        LeadershipScheduleEmitter.epochNonceStable(freeze, firstSlot1337, stab),
        "at the randomness-stabilisation point η_1337 is frozen — safe to emit");
    assertTrue(
        LeadershipScheduleEmitter.epochNonceStable(firstSlot1337, firstSlot1337, stab),
        "by the epoch boundary η_1337 is certainly final");
  }

  /** The generator itself refuses (#111): the premature 1337 emit writes no file. */
  @Test
  void emitRefusesToGenerateTheUnfrozen1337Schedule(@TempDir Path dir) throws Exception {
    EpochSchedule preview = EpochSchedule.forNetwork("preview");
    long stab = HeaderMonitor.randomnessStabilisationWindow(HeaderMonitor.securityParam(2));
    long firstSlot1337 = preview.firstSlotOf(1337);
    long earlyInEpoch1336 = preview.firstSlotOf(1336) + 1_000L;
    Path out = dir.resolve("leadership-1337.ics");
    PoolDistributionSource noStake = e -> Optional.empty();

    LeadershipScheduleEmitter.Result r =
        LeadershipScheduleEmitter.emit(
            out,
            1337,
            new byte[32],
            List.of(),
            noStake,
            preview,
            Instant.parse("2022-10-25T00:00:00Z"),
            Ratio.of(1, 20),
            earlyInEpoch1336,
            stab);

    assertEquals(
        LeadershipScheduleEmitter.Result.WITHHELD_UNSTABLE,
        r,
        "early in epoch 1336 the generator refuses to produce the 1337 schedule");
    assertFalse(Files.exists(out), "no leadership-1337.ics is written from a still-evolving η");
  }
}
