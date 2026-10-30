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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.forge.ForgeEbAdaptive;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The E35 input tracker: timing of the read, orphans, vote offsets. */
class LeiosEbAdaptiveTrackerTest {

  private static final long CAP = 2000;
  private static final long ANNOUNCE = 1000;
  private static final long DEADLINE = ANNOUNCE + 7;
  private static final long GAP = 10;
  private static final long ONSET_MS = ANNOUNCE * 1000;

  private final AtomicReference<LeiosEbAdaptiveTracker.Tally> tally =
      new AtomicReference<>(new LeiosEbAdaptiveTracker.Tally(60, 0.85, 0.75));
  private final AtomicBoolean chain = new AtomicBoolean(true);
  private final AtomicBoolean tallyRead = new AtomicBoolean();

  private ForgeEbAdaptive controller(Path state) {
    Map<String, String> props = new HashMap<>();
    props.put(ForgeEbAdaptive.MODE_PROPERTY, "shadow");
    return new ForgeEbAdaptive(
        ForgeEbAdaptive.Config.fromProperties(props::get, CAP, 0), state, () -> CAP);
  }

  private LeiosEbAdaptiveTracker tracker(ForgeEbAdaptive c) {
    return new LeiosEbAdaptiveTracker(
        c,
        rb -> {
          tallyRead.set(true);
          return Optional.of(tally.get());
        },
        new LeiosEbAdaptiveTracker.Window() {
          @Override
          public long deadlineSlot(long announceSlot) {
            return announceSlot + 7;
          }

          @Override
          public long certificationGap(long announceSlot) {
            return GAP;
          }
        },
        slot -> slot * 1000,
        rb -> chain.get(),
        () -> CAP);
  }

  private static byte[] h(int b) {
    byte[] x = new byte[32];
    x[0] = (byte) b;
    return x;
  }

  /** Follow an own EB of 2000 txs announced by rb h(i) with 60 votes at +4 s. */
  private void ownEb(LeiosEbAdaptiveTracker t, int i, long arrivalOffsetMs, int votes) {
    t.noteOwnEb(h(100 + i), (int) CAP, CAP * 800);
    t.noteAnnounced(h(i), ANNOUNCE, h(100 + i));
    for (int v = 0; v < votes; v++) {
      t.noteVote(h(i), ONSET_MS + arrivalOffsetMs);
    }
  }

  @Test
  void noReadBeforeTheWindowAndGapHavePassed() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    ownEb(t, 1, 4000, 60);
    t.tick(DEADLINE); // the deadline slot itself is still in the window
    assertTrue(!tallyRead.get(), "no tally read inside the window");
    t.tick(DEADLINE + 1); // snapshot only
    assertEquals(0, c.evaluated(), "not evaluated before deadline + certification gap");
    t.tick(DEADLINE + GAP - 1);
    assertEquals(0, c.evaluated());
    t.tick(DEADLINE + GAP);
    assertEquals(1, c.evaluated());
    t.tick(DEADLINE + GAP + 5);
    assertEquals(1, c.evaluated(), "evaluated once");
  }

  @Test
  void anOrphanedAnnouncingRbIsIgnored() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    ownEb(t, 1, 4000, 60);
    chain.set(false);
    t.tick(DEADLINE + GAP);
    assertEquals(0, c.evaluated());
    assertEquals(1, t.orphanedCount());
    assertEquals(0, t.pendingCount());
  }

  @Test
  void goodOutcomesFromTheTrackerRaiseTheWouldCap() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    for (int i = 1; i <= 5; i++) {
      ownEb(t, i, 4000, 60);
    }
    t.tick(DEADLINE + GAP);
    assertEquals(5, c.evaluated());
    assertEquals(CAP + 250, c.wouldTxs());
  }

  @Test
  void lateVotesCutTheWouldCap() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    t.noteOwnEb(h(101), (int) CAP, CAP * 800);
    t.noteAnnounced(h(1), ANNOUNCE, h(101));
    for (int v = 0; v < 50; v++) {
      t.noteVote(h(1), ONSET_MS + 4000);
    }
    for (int v = 0; v < 10; v++) { // 10 of 60 signers after onset+7 s
      t.noteVote(h(1), ONSET_MS + 7500);
    }
    t.tick(DEADLINE + GAP);
    assertEquals(1000, c.wouldTxs());
    assertTrue(c.lastOutcomes().get(0).endsWith("/7.5s"), c.lastOutcomes().toString());
  }

  @Test
  void aMissedTauCutsTheWouldCap() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    tally.set(new LeiosEbAdaptiveTracker.Tally(5, 0.10, 0.75));
    ownEb(t, 1, 4000, 5);
    t.tick(DEADLINE + GAP);
    assertEquals(1000, c.wouldTxs());
  }

  @Test
  void theTallyIsTheOneAtTheDeadlineNotALaterOne() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    tally.set(new LeiosEbAdaptiveTracker.Tally(10, 0.30, 0.75));
    ownEb(t, 1, 4000, 10);
    t.tick(DEADLINE + 1);
    tally.set(new LeiosEbAdaptiveTracker.Tally(60, 0.95, 0.75)); // late votes pile on afterwards
    t.tick(DEADLINE + GAP);
    assertEquals(1000, c.wouldTxs(), "judged on what was in by the deadline");
  }

  @Test
  void anEbWhoseRbWasNeverAnnouncedIsNotEvaluated() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    t.noteOwnEb(h(101), (int) CAP, CAP * 800);
    t.tick(DEADLINE + GAP + 10_000);
    assertEquals(0, c.evaluated());
    assertEquals(1, t.pendingCount(), "nothing to read yet; bounded by MAX_PENDING");
  }

  @Test
  void votesOnOtherRbsAreNotFollowed() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    ownEb(t, 1, 4000, 1);
    assertTrue(t.follows(h(1)));
    assertTrue(!t.follows(h(2)));
  }

  @Test
  void theControllerStateSurvivesATrackerRestart(@TempDir Path dir) {
    Path state = dir.resolve("s.properties");
    ForgeEbAdaptive c = controller(state);
    LeiosEbAdaptiveTracker t = tracker(c);
    for (int i = 1; i <= 5; i++) {
      ownEb(t, i, 4000, 60);
    }
    t.tick(DEADLINE + GAP);
    assertEquals(CAP + 250, c.wouldTxs());
    ForgeEbAdaptive reloaded = controller(state);
    assertEquals(CAP + 250, reloaded.wouldTxs());
  }
}
