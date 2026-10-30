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
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.forge.ForgeEbAdaptive;
import com.zw3rk.bean.node.leios.LeiosEbAdaptiveTracker.Child;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The E35 input tracker: timing of the read, the direct-child verdict, orphans, vote offsets. */
class LeiosEbAdaptiveTrackerTest {

  private static final long CAP = 2000;
  private static final long ANNOUNCE = 1000;
  private static final long DEADLINE = ANNOUNCE + 7;
  private static final long GAP = 10;
  private static final long EVAL = DEADLINE + GAP;
  private static final long ONSET_MS = ANNOUNCE * 1000;
  /** A child slot that may certify (gap 12 >= 10) and whose fold has run by EVAL. */
  private static final long CHILD = ANNOUNCE + 12;

  private final AtomicReference<LeiosEbAdaptiveTracker.Tally> tally =
      new AtomicReference<>(new LeiosEbAdaptiveTracker.Tally(60, 0.85, 0.75));
  private final AtomicBoolean chain = new AtomicBoolean(true);
  private final AtomicBoolean tallyRead = new AtomicBoolean();
  private final AtomicBoolean epochOk = new AtomicBoolean(true);

  /** A real chain walk: each block's direct child, keyed by hash. */
  private final Map<String, Child> children = new HashMap<>();

  private static String hex(byte[] h) {
    return HexFormat.of().formatHex(h);
  }

  private void child(byte[] parent, long slot, byte[] hash) {
    children.put(hex(parent), new Child(slot, hash));
  }

  private ForgeEbAdaptive controller(Path state) {
    Map<String, String> props = new HashMap<>();
    props.put(ForgeEbAdaptive.MODE_PROPERTY, "shadow");
    return new ForgeEbAdaptive(
        ForgeEbAdaptive.Config.fromProperties(props::get, CAP, 0), state, () -> CAP);
  }

  private LeiosEbAdaptiveTracker tracker(ForgeEbAdaptive c) {
    return tracker(c, rb -> Optional.ofNullable(children.get(hex(rb))));
  }

  private LeiosEbAdaptiveTracker tracker(ForgeEbAdaptive c, LeiosEbAdaptiveTracker.ChainProbe probe) {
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

          @Override
          public boolean mayCertify(long announceSlot, long childSlot) {
            return childSlot - announceSlot >= GAP && epochOk.get();
          }
        },
        slot -> slot * 1000,
        rb -> chain.get(),
        probe,
        () -> CAP);
  }

  private static byte[] h(int b) {
    byte[] x = new byte[32];
    x[0] = (byte) b;
    return x;
  }

  /** Follow an own EB of 2000 txs announced by rb h(i), its direct child at {@code CHILD}. */
  private void ownEb(LeiosEbAdaptiveTracker t, int i, long arrivalOffsetMs, int votes) {
    t.noteOwnEb(h(100 + i), (int) CAP, CAP * 800);
    t.noteAnnounced(h(i), ANNOUNCE, h(100 + i));
    for (int v = 0; v < votes; v++) {
      t.noteVote(h(i), ONSET_MS + arrivalOffsetMs);
    }
    child(h(i), CHILD, h(200 + i));
  }

  @Test
  void noReadBeforeTheWindowAndGapHavePassed() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    ownEb(t, 1, 4000, 60);
    t.noteCertified(h(1), CHILD, h(200 + 1));
    t.tick(DEADLINE); // the deadline slot itself is still in the window
    assertTrue(!tallyRead.get(), "no tally read inside the window");
    t.tick(DEADLINE + 1); // snapshot only
    assertEquals(0, c.evaluated(), "not evaluated before deadline + certification gap");
    t.tick(EVAL - 1);
    assertEquals(0, c.evaluated());
    t.tick(EVAL);
    assertEquals(1, c.evaluated());
    t.tick(EVAL + 5);
    assertEquals(1, c.evaluated(), "evaluated once");
  }

  @Test
  void anOrphanedAnnouncingRbIsIgnored() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    ownEb(t, 1, 4000, 60);
    t.noteCertified(h(1), CHILD, h(200 + 1));
    chain.set(false);
    t.tick(EVAL);
    assertEquals(0, c.evaluated());
    assertEquals(1, t.orphanedCount());
    assertEquals(0, t.pendingCount());
  }

  /** A small own EB (300 txs, 900 kB) announced at ANNOUNCE with 60 timely votes, certified. */
  private void smallEb(LeiosEbAdaptiveTracker t, long bytesCapAtAnnounce) {
    t.setAppliedBytesAtSlot(slot -> slot == ANNOUNCE ? bytesCapAtAnnounce : 0L);
    t.noteOwnEb(h(101), 300, 900_000, ANNOUNCE);
    t.noteAnnounced(h(1), ANNOUNCE, h(101));
    for (int v = 0; v < 60; v++) {
      t.noteVote(h(1), ONSET_MS + 4000);
    }
    child(h(1), CHILD, h(201));
    t.noteCertified(h(1), CHILD, h(201));
    t.tick(EVAL);
  }

  @Test
  void anEbThatFilledItsDrawnByteCapIsInformativeEvenFarUnderTheTxCap() {
    ForgeEbAdaptive c = controller(null);
    smallEb(tracker(c), 1_000_000L); // 900 kB >= fill * 1 MB
    assertEquals(1, c.evaluated());
    assertEquals(1, c.run(), "counted as a good, informative EB");
  }

  @Test
  void withoutADrawnByteCapASmallEbIsUninformative() {
    ForgeEbAdaptive c = controller(null);
    smallEb(tracker(c), 0L);
    assertEquals(1, c.evaluated());
    assertEquals(0, c.run(), "small-eb: neither raises nor counts");
  }

  @Test
  void goodOutcomesFromTheTrackerRaiseTheWouldCap() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    for (int i = 1; i <= 5; i++) {
      ownEb(t, i, 4000, 60);
      t.noteCertified(h(i), CHILD, h(200 + i));
    }
    t.tick(EVAL);
    assertEquals(5, c.evaluated());
    assertEquals(CAP + 250, c.wouldTxs());
  }

  @Test
  void lateVotesCutTheWouldCap() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    ownEb(t, 1, 4000, 50);
    t.noteCertified(h(1), CHILD, h(200 + 1));
    for (int v = 0; v < 10; v++) { // 10 of the 60 timed votes after onset+7 s
      t.noteVote(h(1), ONSET_MS + 7500);
    }
    t.tick(EVAL);
    assertEquals(1000, c.wouldTxs());
    assertTrue(c.lastOutcomes().get(0).endsWith("/7.5s"), c.lastOutcomes().toString());
  }

  @Test
  void theLateFractionIsOfTheVotesBeanTimedNotOfTheTallysSigners() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c); // the tally says 60 signers
    ownEb(t, 1, 4000, 8);
    t.noteCertified(h(1), CHILD, h(200 + 1));
    t.noteVote(h(1), ONSET_MS + 7500); // 1 late of 9 timed = 11% > 10%
    t.tick(EVAL);
    assertEquals(1000, c.wouldTxs(), "1/9 is over 10%; 1/60 would not have been");
  }

  @Test
  void aCertificateInTheChildCountsAsGoodEvenWhenBeanTallyWas070() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    tally.set(new LeiosEbAdaptiveTracker.Tally(20, 0.70, 0.75));
    for (int i = 1; i <= 5; i++) {
      ownEb(t, i, 4000, 20);
      t.noteCertified(h(i), CHILD, h(200 + i));
    }
    t.tick(EVAL);
    assertEquals(5, c.evaluated());
    assertEquals(CAP + 250, c.wouldTxs(), "bean under-counts: the network certified");
  }

  @Test
  void uncertifiedWithAnEligibleDirectChildIsAMiss() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    tally.set(new LeiosEbAdaptiveTracker.Tally(5, 0.10, 0.75));
    ownEb(t, 1, 4000, 5);
    t.tick(CHILD + 1); // before the evaluation slot
    assertEquals(0, c.evaluated());
    t.tick(EVAL);
    assertEquals(1, c.evaluated());
    assertEquals(1000, c.wouldTxs());
    assertTrue(c.lastOutcomes().get(0).startsWith("N"), c.lastOutcomes().toString());
  }

  @Test
  void anEarlyChildWithALateGrandchildIsUnknownNotAMiss() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    tally.set(new LeiosEbAdaptiveTracker.Tally(5, 0.10, 0.75));
    t.noteOwnEb(h(101), (int) CAP, CAP * 800);
    t.noteAnnounced(h(1), ANNOUNCE, h(101));
    child(h(1), ANNOUNCE + 4, h(201)); // gap 4 < 10: cannot certify
    child(h(201), ANNOUNCE + 20, h(202)); // a later block that could, but is not the child
    t.tick(EVAL + 10);
    assertEquals(0, c.evaluated(), "the grandchild is not looked at");
    assertEquals(CAP, c.wouldTxs());
    assertEquals(1, t.unknownCount());
    assertEquals(0, t.pendingCount());
  }

  @Test
  void aChildInAnotherEpochIsUnknown() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    tally.set(new LeiosEbAdaptiveTracker.Tally(5, 0.10, 0.75));
    ownEb(t, 1, 4000, 5);
    epochOk.set(false);
    t.tick(EVAL);
    assertEquals(0, c.evaluated());
    assertEquals(1, t.unknownCount());
  }

  @Test
  void aChildWeForgedWithoutACertIsUnknown() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    tally.set(new LeiosEbAdaptiveTracker.Tally(5, 0.10, 0.75));
    ownEb(t, 1, 4000, 5);
    t.noteForged(h(201), CHILD);
    t.tick(EVAL);
    assertEquals(0, c.evaluated());
    assertEquals(1, t.unknownCount());
    assertEquals(CAP, c.wouldTxs());
  }

  @Test
  void aCertificateSeenInABlockThatIsNoLongerTheChildDoesNotCount() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    tally.set(new LeiosEbAdaptiveTracker.Tally(5, 0.10, 0.75));
    ownEb(t, 1, 4000, 5);
    t.noteCertified(h(1), CHILD, h(299)); // a block that is not the current child
    t.tick(EVAL);
    assertEquals(1, c.evaluated());
    assertTrue(c.lastOutcomes().get(0).startsWith("N"), c.lastOutcomes().toString());
  }

  @Test
  void aReorgToASiblingChildWithItsOwnCertificateIsStillCertified() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    tally.set(new LeiosEbAdaptiveTracker.Tally(5, 0.10, 0.75));
    ownEb(t, 1, 4000, 5);
    t.noteCertified(h(1), CHILD, h(201)); // child A carried a certificate, first
    child(h(1), CHILD + 1, h(301)); // reorg: child B, a different slot and hash
    t.noteCertified(h(1), CHILD + 1, h(301)); // B carries one too
    t.tick(EVAL);
    assertEquals(1, c.evaluated());
    assertTrue(c.lastOutcomes().get(0).startsWith("C"), c.lastOutcomes().toString());
  }

  @Test
  void aSlotBattleSiblingWithoutACertificateIsNotCertified() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    tally.set(new LeiosEbAdaptiveTracker.Tally(5, 0.10, 0.75));
    ownEb(t, 1, 4000, 5);
    t.noteCertified(h(1), CHILD, h(201)); // A, at the same slot as B, certified
    child(h(1), CHILD, h(301)); // we switched to B: same slot, no certificate
    t.tick(EVAL);
    assertEquals(1, c.evaluated());
    assertTrue(c.lastOutcomes().get(0).startsWith("N"), c.lastOutcomes().toString());
  }

  @Test
  void replacingAnAnnouncedEbOrDroppingAnUnannouncedOneLeaksNoRbIndex() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    ownEb(t, 1, 4000, 1);
    assertTrue(t.follows(h(1)));
    t.noteOwnEb(h(101), (int) CAP, CAP * 800); // replaces the announced Pending for EB 101
    assertTrue(!t.follows(h(1)), "the replaced entry's RB index is removed");
    // An unannounced entry that tick drops, then a late announcement: no stale index entry.
    t.noteOwnEb(h(105), (int) CAP, CAP * 800);
    t.tick(5000);
    t.tick(5000 + LeiosEbAdaptiveTracker.EXPIRE_SLOTS + 1); // expires 105 (and 101)
    t.noteAnnounced(h(5), ANNOUNCE, h(105));
    assertTrue(!t.follows(h(5)), "an announcement for a dropped EB indexes nothing");
    assertEquals(0, t.pendingCount());
  }

  @Test
  void noChildYetIsPendingAndDecidedOnceItArrives() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    tally.set(new LeiosEbAdaptiveTracker.Tally(5, 0.10, 0.75));
    ownEb(t, 1, 4000, 5);
    children.clear();
    t.tick(EVAL + 50);
    assertEquals(0, c.evaluated());
    assertEquals(1, t.pendingCount(), "no child: not counted either way");
    child(h(1), CHILD, h(201));
    t.tick(EVAL + 60);
    assertEquals(1, c.evaluated());
  }

  @Test
  void beanReachingTauWithoutAnyCertificateIsAmbiguousAndIgnored() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    tally.set(new LeiosEbAdaptiveTracker.Tally(60, 0.80, 0.75));
    ownEb(t, 1, 4000, 60);
    t.tick(EVAL);
    assertEquals(0, c.evaluated());
    assertEquals(0, t.pendingCount());
    assertEquals(CAP, c.wouldTxs());
  }

  @Test
  void aLaterTallyThatReachesTauAlsoMakesAnUncertifiedEbAmbiguous() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    tally.set(new LeiosEbAdaptiveTracker.Tally(10, 0.30, 0.75));
    ownEb(t, 1, 4000, 10);
    t.tick(DEADLINE + 1);
    tally.set(new LeiosEbAdaptiveTracker.Tally(60, 0.95, 0.75));
    t.tick(EVAL);
    assertEquals(0, c.evaluated());
    assertEquals(CAP, c.wouldTxs());
  }

  @Test
  void anEbWhoseRbWasNeverAnnouncedExpires() {
    ForgeEbAdaptive c = controller(null);
    LeiosEbAdaptiveTracker t = tracker(c);
    t.noteOwnEb(h(101), (int) CAP, CAP * 800);
    t.tick(5000);
    assertEquals(1, t.pendingCount());
    t.tick(5000 + LeiosEbAdaptiveTracker.EXPIRE_SLOTS + 1);
    assertEquals(0, t.pendingCount());
    assertEquals(0, c.evaluated());
  }

  @Test
  void aSlotIsTickedAtMostOnce() {
    ForgeEbAdaptive c = controller(null);
    java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
    LeiosEbAdaptiveTracker t =
        tracker(
            c,
            rb -> {
              calls.incrementAndGet();
              return Optional.empty();
            });
    ownEb(t, 1, 4000, 5);
    t.tick(EVAL);
    t.tick(EVAL);
    t.tick(EVAL - 1);
    assertEquals(1, calls.get());
  }

  @Test
  void theNoteMethodsNeverWaitOnATickThatIsInsideAProbe() {
    ForgeEbAdaptive c = controller(null);
    CountDownLatch inProbe = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    LeiosEbAdaptiveTracker t =
        tracker(
            c,
            rb -> {
              inProbe.countDown();
              try {
                release.await();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return Optional.empty();
            });
    ownEb(t, 1, 4000, 5);
    Thread ticker = new Thread(() -> t.tick(EVAL));
    ticker.start();
    try {
      assertTimeoutPreemptively(
          Duration.ofSeconds(10),
          () -> {
            inProbe.await();
            // The forge commit callback and the vote and certificate paths, mid-tick.
            t.noteOwnEb(h(150), (int) CAP, CAP * 800);
            t.noteAnnounced(h(50), ANNOUNCE, h(150));
            t.noteVote(h(1), ONSET_MS + 4000);
            t.noteCertified(h(1), CHILD, h(200 + 1));
            t.noteForged(h(250), CHILD);
            t.follows(h(1));
          });
    } finally {
      release.countDown();
    }
  }

  @Test
  void theControllerStateSurvivesATrackerRestart(@TempDir Path dir) {
    Path state = dir.resolve("s.properties");
    ForgeEbAdaptive c = controller(state);
    LeiosEbAdaptiveTracker t = tracker(c);
    for (int i = 1; i <= 5; i++) {
      ownEb(t, i, 4000, 60);
      t.noteCertified(h(i), CHILD, h(200 + i));
    }
    t.tick(EVAL);
    assertEquals(CAP + 250, c.wouldTxs());
    c.flush();
    ForgeEbAdaptive reloaded = controller(state);
    assertEquals(CAP + 250, reloaded.wouldTxs());
  }
}
