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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * mithril-boot-stall diagnostics: the 📶 sync line names why nothing was adopted, the one-shot
 * alarm fires once after five minutes without an adoption, and the stall watchdog no longer calls
 * an empty candidate registry "caught up".
 */
final class Regression_mithril_boot_stall_sync_status_names_why {

  private static final long T0 = 1_800_000_000_000L;
  private static final long SNAPSHOT_SLOT = 128_286_699L;

  /** Six hours behind wall-clock, as a fresh Mithril snapshot is. */
  private static final long SIX_HOURS_AGO = T0 - 6 * 3_600_000L;

  private static SyncStatus.Sample sample(
      long now, OptionalLong tip, long positionMillis, SyncStatus.Peers peers, long m3, long held) {
    return new SyncStatus.Sample(
        now,
        tip,
        OptionalLong.of(SNAPSHOT_SLOT),
        OptionalLong.of(positionMillis),
        OptionalLong.empty(),
        peers,
        new SyncStatus.Counters(m3, held, 0));
  }

  private static SyncStatus.Sample freshBoot(long now, long m3, long held) {
    return sample(
        now, OptionalLong.empty(), SIX_HOURS_AGO, new SyncStatus.Peers(20, 0, 0), m3, held);
  }

  @Test
  void aFreshBootRefusedAtTheAnchorSaysSo() {
    SyncStatus.Sample prev = freshBoot(T0, 0, 0);
    SyncStatus.Sample now = freshBoot(T0 + 30_000, 14, 0);
    SyncStatus.Reason r = SyncStatus.reason(prev, now);
    assertEquals(SyncStatus.Reason.HASH_ONLY_ANCHOR, r);
    String line = SyncStatus.line(prev, now, r);
    assertTrue(
        line.startsWith("📶 sync: tip none (empty store, at snapshot slot 128286699)"), line);
    assertTrue(line.contains("behind wall-clock 21630s"), line);
    assertTrue(line.contains("not-adopted m3=14 held=0 invalid=0"), line);
    assertTrue(line.contains("NOT ADVANCING: peers refused"), line);
  }

  @Test
  void aBranchHeldByTheGateSaysSo() {
    assertEquals(
        SyncStatus.Reason.LEDGER_GATE_HELD,
        SyncStatus.reason(freshBoot(T0, 0, 0), freshBoot(T0 + 30_000, 0, 7)));
  }

  @Test
  void noPeersAndAllPeersBannedAreTold() {
    SyncStatus.Sample a =
        sample(T0, OptionalLong.of(5), SIX_HOURS_AGO, new SyncStatus.Peers(0, 0, 0), 0, 0);
    SyncStatus.Sample b =
        sample(T0 + 30_000, OptionalLong.of(5), SIX_HOURS_AGO, new SyncStatus.Peers(0, 0, 3), 0, 0);
    assertEquals(SyncStatus.Reason.NO_PEERS, SyncStatus.reason(a, a));
    assertEquals(SyncStatus.Reason.ALL_PEERS_BANNED, SyncStatus.reason(a, b));
  }

  @Test
  void advancingAndQuietAtTheTipAreHealthy() {
    SyncStatus.Peers peers = new SyncStatus.Peers(20, 18, 0);
    SyncStatus.Sample a = sample(T0, OptionalLong.of(5), T0 - 40_000, peers, 0, 0);
    SyncStatus.Sample b = sample(T0 + 30_000, OptionalLong.of(7), T0 - 5_000, peers, 0, 0);
    SyncStatus.Sample c = sample(T0 + 60_000, OptionalLong.of(7), T0 - 5_000, peers, 0, 0);
    assertEquals(SyncStatus.Reason.ADVANCING, SyncStatus.reason(a, b));
    assertTrue(SyncStatus.line(a, b, SyncStatus.Reason.ADVANCING).contains("+2 blk/30s"));
    assertEquals(
        SyncStatus.Reason.AT_TIP, SyncStatus.reason(b, c), "65 s behind: quiet, not stuck");
    assertTrue(SyncStatus.Reason.AT_TIP.healthy());
  }

  @Test
  void theSinglePeerPathHasItsOwnShape() {
    SyncStatus.Sample a =
        sample(T0, OptionalLong.of(5), SIX_HOURS_AGO, SyncStatus.Peers.SINGLE_PEER, 0, 0);
    SyncStatus.Sample b =
        sample(T0 + 30_000, OptionalLong.of(5), SIX_HOURS_AGO, SyncStatus.Peers.SINGLE_PEER, 0, 0);
    assertEquals(SyncStatus.Reason.SINGLE_PEER_QUIET, SyncStatus.reason(a, b));
    assertTrue(SyncStatus.line(a, b, SyncStatus.reason(a, b)).contains("peers single-peer"));
  }

  @Test
  void theNoAdoptionAlarmFiresOnceAfterFiveMinutes() {
    Deque<SyncStatus.Sample> samples = new ArrayDeque<>();
    SyncStatusReporter reporter = new SyncStatusReporter(samples::removeFirst);
    samples.add(freshBoot(T0, 0, 0));
    reporter.tick(); // baseline
    assertNull(reporter.alarm(freshBoot(T0 + 240_000, 50, 0)), "not before five minutes");
    String alarm = reporter.alarm(freshBoot(T0 + 300_000, 60, 0));
    assertNotNull(alarm);
    assertTrue(alarm.startsWith("⛔ sync: NO BLOCK ADOPTED in the 5 min since boot"), alarm);
    assertTrue(alarm.contains("hash-only anchor"), alarm);
    assertNull(reporter.alarm(freshBoot(T0 + 600_000, 90, 0)), "once per process");
  }

  @Test
  void theAlarmStaysQuietOnceABlockWasAdopted() {
    Deque<SyncStatus.Sample> samples = new ArrayDeque<>();
    SyncStatusReporter reporter = new SyncStatusReporter(samples::removeFirst);
    samples.add(freshBoot(T0, 0, 0));
    reporter.tick();
    SyncStatus.Sample adopted =
        sample(
            T0 + 300_000,
            OptionalLong.of(4_866_830),
            SIX_HOURS_AGO,
            new SyncStatus.Peers(20, 18, 0),
            0,
            0);
    assertNull(reporter.alarm(adopted));
  }

  @Test
  void theStallWatchdogNoLongerCallsAnEmptyRegistryCaughtUp() {
    String empty = MultiPeerFollower.preserveDiffusionStallLine(150, 13, 0);
    assertFalse(empty.contains("caught up to us"), empty);
    assertTrue(empty.contains("none of the 13 peer(s) offers a candidate chain"), empty);
    assertTrue(empty.contains("NOT caught up"), empty);
    String quiet = MultiPeerFollower.preserveDiffusionStallLine(150, 13, 11);
    assertTrue(quiet.contains("all 11 peer(s) with a candidate chain (of 13) caught up"), quiet);
  }
}
