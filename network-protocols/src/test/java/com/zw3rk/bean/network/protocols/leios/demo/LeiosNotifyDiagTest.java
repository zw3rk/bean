// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// Licensed under the Apache License, Version 2.0 — see LICENSE.
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The single notify-diagnostics flag ({@link LeiosNotifyDiag}): default off, KIND naming, the
 * standing/intake fetch notes, the strict-majority rule (one wedged upstream never fires), the
 * episode lifecycle on the periodic status line, and the bounded in-process thread dump that sees
 * virtual threads.
 */
final class LeiosNotifyDiagTest {

  @AfterEach
  void clearDiagFlag() {
    System.clearProperty(LeiosNotifyDiag.DIAG_PROPERTY);
  }

  private static DemoLeiosNotify.Vote vote(int seat) {
    byte[] rbHash = new byte[32];
    java.util.Arrays.fill(rbHash, (byte) 7);
    byte[] sig = new byte[48];
    java.util.Arrays.fill(sig, (byte) seat);
    sig[0] |= (byte) 0x80; // the vote decoder requires the compressed-G1 flag
    return new DemoLeiosNotify.Vote(rbHash, seat, sig);
  }

  private static DemoPoint point() {
    return new DemoPoint(0, new byte[32]);
  }

  @Test
  @Timeout(30)
  @DisplayName("flag: off by default, armed by exactly \"true\"")
  void flagDefaultsOff() {
    System.clearProperty(LeiosNotifyDiag.DIAG_PROPERTY);
    assertFalse(LeiosNotifyDiag.enabled());
    System.setProperty(LeiosNotifyDiag.DIAG_PROPERTY, "yes");
    assertFalse(LeiosNotifyDiag.enabled());
    System.setProperty(LeiosNotifyDiag.DIAG_PROPERTY, "true");
    assertTrue(LeiosNotifyDiag.enabled());
  }

  @Test
  @Timeout(30)
  @DisplayName("kindOf names announcement, votes(n), offers and the framings")
  void kindOfNamesEveryKind() {
    DemoLeiosNotify announced =
        new DemoLeiosNotify.BlockAnnouncement(
            new DemoLeiosNotify.Announcement(new byte[] {1}, 9));
    assertEquals("announcement", LeiosNotifyDiag.kindOf(announced));
    assertEquals(
        "votes(n=2)",
        LeiosNotifyDiag.kindOf(new DemoLeiosNotify.Votes(List.of(vote(1), vote(2)))));
    assertEquals(
        "offers(body)", LeiosNotifyDiag.kindOf(new DemoLeiosNotify.BlockOffer(point(), 8)));
    assertEquals(
        "offers(closure)", LeiosNotifyDiag.kindOf(new DemoLeiosNotify.BlockTxsOffer(point())));
    assertEquals("done", LeiosNotifyDiag.kindOf(new DemoLeiosNotify.Done()));
    assertEquals("other", LeiosNotifyDiag.kindOf(new DemoLeiosNotify.Quit()));
    assertEquals("other", LeiosNotifyDiag.kindOf(new DemoLeiosNotify.Canceled()));
  }

  @Test
  @Timeout(30)
  @DisplayName("first line: legacy text when off, kind+fetch when armed")
  void firstNotificationLine() {
    DemoLeiosNotify votes = new DemoLeiosNotify.Votes(List.of(vote(3)));
    System.clearProperty(LeiosNotifyDiag.DIAG_PROPERTY);
    assertEquals(
        "🌿 LeiosNotify: standing EB connection to h:1 delivered its first notification",
        LeiosNotifyDiag.firstNotificationLine("standing", "h:1", votes, "fetch-n/a"));
    assertEquals(
        "🌿 offer-intake: h:2 delivered its first notification",
        LeiosNotifyDiag.firstNotificationLine("intake", "h:2", votes, "fetch-n/a"));
    System.setProperty(LeiosNotifyDiag.DIAG_PROPERTY, "true");
    assertEquals(
        "🌿 LeiosNotify: standing EB connection to h:1 delivered its first notification:"
            + " kind=votes(n=1) fetch=fetch-n/a",
        LeiosNotifyDiag.firstNotificationLine("standing", "h:1", votes, "fetch-n/a"));
    assertEquals(
        "🌿 offer-intake: h:2 delivered its first notification: kind=votes(n=1) fetch=fetch-n/a",
        LeiosNotifyDiag.firstNotificationLine("intake", "h:2", votes, "fetch-n/a"));
  }

  @Test
  @Timeout(30)
  @DisplayName("standing fetch note: offers fetch, announcements never do, W41 needs a bound")
  void standingFetchNote() {
    DemoLeiosNotify offer = new DemoLeiosNotify.BlockOffer(point(), 8);
    assertEquals(
        "fetch-started(inline)", LeiosNotifyDiag.standingFetchNote(offer, false, false, false));
    assertEquals(
        "fetch-started(offer-worker)",
        LeiosNotifyDiag.standingFetchNote(offer, false, false, true));
    assertEquals(
        "fetch-skipped(no-closure-bound)",
        LeiosNotifyDiag.standingFetchNote(offer, true, false, false));
    assertEquals(
        "fetch-started(inline)", LeiosNotifyDiag.standingFetchNote(offer, true, true, false));
    DemoLeiosNotify full =
        new DemoLeiosNotify.BlockAnnouncement(
            new DemoLeiosNotify.Announcement(new byte[] {1}, 9));
    assertEquals(
        "fetch-skipped(announcement-stored-no-body-to-fetch)",
        LeiosNotifyDiag.standingFetchNote(full, true, true, false));
    assertEquals(
        "fetch-skipped(announcement-ignored-pre-W41)",
        LeiosNotifyDiag.standingFetchNote(full, false, false, false));
    DemoLeiosNotify empty =
        new DemoLeiosNotify.BlockAnnouncement(DemoLeiosNotify.Announcement.NONE);
    assertEquals(
        "fetch-skipped(empty-announcement)",
        LeiosNotifyDiag.standingFetchNote(empty, true, true, false));
    assertEquals(
        "fetch-n/a",
        LeiosNotifyDiag.standingFetchNote(new DemoLeiosNotify.Votes(List.of(vote(1))), true, true,
            false));
  }

  @Test
  @Timeout(30)
  @DisplayName("intake fetch note: notify-only, so offers are book-recorded, announcements ignored")
  void intakeFetchNote() {
    assertEquals(
        "fetch-skipped(notify-only-intake;book-recorded)",
        LeiosNotifyDiag.intakeFetchNote(new DemoLeiosNotify.BlockOffer(point(), 8)));
    assertEquals(
        "fetch-skipped(notify-only-intake;book-recorded)",
        LeiosNotifyDiag.intakeFetchNote(new DemoLeiosNotify.BlockTxsOffer(point())));
    assertEquals(
        "fetch-skipped(intake-ignores-announcements)",
        LeiosNotifyDiag.intakeFetchNote(
            new DemoLeiosNotify.BlockAnnouncement(
                new DemoLeiosNotify.Announcement(new byte[] {1}, 9))));
    assertEquals(
        "fetch-n/a",
        LeiosNotifyDiag.intakeFetchNote(new DemoLeiosNotify.Votes(List.of(vote(1)))));
  }

  @Test
  @Timeout(30)
  @DisplayName("majority rule: strict half; one wedged upstream never fires")
  void majorityRule() {
    assertFalse(LeiosNotifyDiag.majoritySilent(0, 0));
    assertFalse(LeiosNotifyDiag.majoritySilent(0, 3));
    assertFalse(LeiosNotifyDiag.majoritySilent(1, 3));
    assertFalse(LeiosNotifyDiag.majoritySilent(6, 13));
    assertTrue(LeiosNotifyDiag.majoritySilent(2, 3));
    assertTrue(LeiosNotifyDiag.majoritySilent(2, 2));
    assertTrue(LeiosNotifyDiag.majoritySilent(1, 1));
    assertTrue(LeiosNotifyDiag.majoritySilent(7, 13));
  }

  /** One fully-outstanding, reply-less link; healthy links answer between samples. */
  private static LeiosNotifyPipelineStats statsWith(int totalLinks, int silentLinks) {
    int depth = LeiosNotifyWindow.configuredDepth();
    LeiosNotifyPipelineStats stats = new LeiosNotifyPipelineStats();
    for (int i = 0; i < totalLinks; i++) {
      LeiosNotifyPipelineStats.Link link = stats.connect("test:" + i);
      link.outstanding.set(depth);
      if (i >= silentLinks) {
        link.replies.increment();
      }
    }
    return stats;
  }

  @Test
  @Timeout(120)
  @DisplayName("alarm: two majority-silent samples open one episode; recovery closes it")
  void majoritySilentEpisodeLifecycle() {
    System.setProperty(LeiosNotifyDiag.DIAG_PROPERTY, "true");
    LeiosNotifyPipelineStats stats = statsWith(3, 2);
    assertEquals(0, stats.silentEpisodes());
    stats.report();
    assertFalse(stats.inSilentEpisode(), "one quiet sample must not alarm");
    String line = stats.report();
    assertTrue(stats.inSilentEpisode());
    assertEquals(1, stats.silentEpisodes());
    assertTrue(line.contains("majSilent=1"), line);
    // A third silent sample must not open a second episode.
    stats.report();
    assertEquals(1, stats.silentEpisodes());
    // Two links answering break the majority: the episode ends, the counter stays.
    for (String label : new String[] {"test:0", "test:1"}) {
      LeiosNotifyPipelineStats.Link revived = stats.link(label);
      assertTrue(revived != null);
      revived.replies.increment();
    }
    stats.report();
    assertFalse(stats.inSilentEpisode());
    assertEquals(1, stats.silentEpisodes());
  }

  @Test
  @Timeout(120)
  @DisplayName("alarm: a single wedged upstream among answering links never fires")
  void singleWedgedUpstreamNeverFires() {
    System.setProperty(LeiosNotifyDiag.DIAG_PROPERTY, "true");
    LeiosNotifyPipelineStats stats = statsWith(3, 1);
    // The answering links must keep answering: deltas are per sample, so a link that answered
    // once and then goes quiet would read silent on the next sample.
    for (int i = 0; i < 3; i++) {
      for (String label : new String[] {"test:1", "test:2"}) {
        LeiosNotifyPipelineStats.Link answering = stats.link(label);
        assertTrue(answering != null);
        answering.replies.increment();
      }
      stats.report();
    }
    assertFalse(stats.inSilentEpisode());
    assertEquals(0, stats.silentEpisodes());
  }

  @Test
  @Timeout(120)
  @DisplayName("alarm: disarmed, even a fully silent intake leaves the line unchanged")
  void disarmedLeavesLineUnchanged() {
    System.clearProperty(LeiosNotifyDiag.DIAG_PROPERTY);
    LeiosNotifyPipelineStats stats = statsWith(3, 3);
    String first = stats.report();
    assertFalse(first.contains("majSilent"), first);
    assertEquals(0, stats.silentEpisodes());
    stats.report();
    assertFalse(stats.inSilentEpisode());
  }

  @Test
  @Timeout(30)
  @DisplayName("off by default: legacy lines carry no kind or fetch tokens")
  void disarmedEmitsNoKindLines() {
    System.clearProperty(LeiosNotifyDiag.DIAG_PROPERTY);
    DemoLeiosNotify votes = new DemoLeiosNotify.Votes(List.of(vote(3)));
    String standing = LeiosNotifyDiag.firstNotificationLine("standing", "h:1", votes, "fetch-n/a");
    String intake = LeiosNotifyDiag.firstNotificationLine("intake", "h:2", votes, "fetch-n/a");
    assertFalse(standing.contains("kind="), standing);
    assertFalse(standing.contains("fetch="), standing);
    assertFalse(intake.contains("kind="), intake);
    assertFalse(intake.contains("fetch="), intake);
  }

  @Test
  @Timeout(180)
  @DisplayName("alarm: a sustained majority-silent run opens exactly one episode and stays bounded")
  void sustainedSilentRunOpensExactlyOneEpisode() {
    System.setProperty(LeiosNotifyDiag.DIAG_PROPERTY, "true");
    LeiosNotifyPipelineStats stats = statsWith(3, 2);
    // Past the opening dump AND the first rate-limited repeat (every DUMP_EVERY_SILENT_SAMPLES
    // further silent samples) — still exactly one episode, every line bounded.
    int samples =
        LeiosNotifyDiag.SILENT_SAMPLES_TO_ALARM + LeiosNotifyDiag.DUMP_EVERY_SILENT_SAMPLES + 2;
    for (int i = 0; i < samples; i++) {
      String line = stats.report();
      // The first sample only counts toward the alarm; the episode (and its counter) opens on
      // the second consecutive majority-silent sample.
      assertTrue(line.contains(i == 0 ? "majSilent=0" : "majSilent=1"), line);
      assertTrue(
          line.length() < LeiosNotifyDiag.MAX_DUMP_CHARS, "status line exceeds dump bound");
    }
    assertTrue(stats.inSilentEpisode());
    assertEquals(1, stats.silentEpisodes());
    // Resume clears: every link answers, the episode ends, the counter stays.
    for (String label : new String[] {"test:0", "test:1", "test:2"}) {
      LeiosNotifyPipelineStats.Link revived = stats.link(label);
      assertTrue(revived != null);
      revived.replies.increment();
    }
    stats.report();
    assertFalse(stats.inSilentEpisode());
    assertEquals(1, stats.silentEpisodes());
  }

  @Test
  @Timeout(60)
  @DisplayName("dump: bounded, and it sees a parked virtual notify thread")
  void dumpSeesVirtualNotifyThreads() throws Exception {
    Thread probe =
        Thread.ofVirtual().name("leios-eb-diagtest-probe").start(
            () -> {
              try {
                Thread.sleep(30_000);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });
    try {
      // Let the virtual thread park so every mechanism can observe it.
      Thread.sleep(500);
      String dump = LeiosNotifyDiag.dumpNotifyThreads();
      assertTrue(dump != null && !dump.isEmpty());
      assertTrue(
          dump.length() <= LeiosNotifyDiag.MAX_DUMP_CHARS,
          "dump exceeds its bound: " + dump.length());
      // The in-process JVM dump sees virtual threads: the fallback disjunct would accept a
      // dump that never observes them, hiding a broken primary mechanism.
      assertTrue(
          dump.contains("leios-eb-diagtest-probe"),
          dump.substring(0, Math.min(400, dump.length())));
      assertFalse(
          dump.contains("PLATFORM THREADS ONLY"),
          dump.substring(0, Math.min(400, dump.length())));
    } finally {
      probe.interrupt();
      probe.join(5_000);
    }
  }

  @Test
  @Timeout(60)
  @DisplayName(
      "rejected first item still counts as seen: no never-notified rotation when disarmed")
  void rejectedFirstItemStillCountsAsSeen() throws Exception {
    System.clearProperty(LeiosNotifyDiag.DIAG_PROPERTY);
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    Mux clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    Mux serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    try {
      MuxChannel client = clientMux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
      MuxChannel server = serverMux.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID);
      Thread producer =
          Thread.ofVirtual()
              .name("test-notifydiag-reject-producer")
              .start(
                  () -> {
                    try {
                      server.receiveItem(); // the window's RequestNext
                      // Under W41 a Done with no MsgQuit from us is a discipline violation,
                      // refused by reply — the rejected first item.
                      server.send(new DemoLeiosNotify.Done().encode(WireGeneration.W41));
                    } catch (Exception done) {
                      // The consumer's rejection ends the exchange; closing the mux below
                      // releases a receive parked here.
                    }
                  });
      LeiosEbFollower.NotifyActivity activity =
          new LeiosEbFollower.NotifyActivity("test:reject");
      assertThrows(
          ProtocolException.class,
          () ->
              LeiosOfferIntake.drain(
                  client,
                  new LeiosClosureSource("test", 1, 0),
                  new LeiosRelayStore(),
                  new LeiosOfferBook(),
                  new LeiosVoteDedupGate(16),
                  1,
                  activity,
                  LeiosVoteTrace.Hop.OFF,
                  WireGeneration.W41));
      assertTrue(activity.seen.get(), "a rejected first item must still count as seen");
      assertFalse(
          LeiosEbFollower.shouldRotate(true, false, activity.seen.get()),
          "a seen-then-rejected peer must not rotate as never-notified");
      producer.join(5_000);
    } finally {
      clientMux.close();
      serverMux.close();
    }
  }

  @Test
  @Timeout(30)
  @DisplayName("dump: thread-name parsing reads the quoted name")
  void threadNameParsing() {
    assertEquals(
        "leios-eb-probe-vt",
        LeiosNotifyDiag.threadNameOf("#26 \"leios-eb-probe-vt\" virtual TIMED_WAITING"));
    assertEquals("", LeiosNotifyDiag.threadNameOf("no quotes here"));
    assertTrue(LeiosNotifyDiag.isNotifyThread("leios-eb-keepalive"));
    assertTrue(LeiosNotifyDiag.isNotifyThread("leios-notify-pipeline-stats"));
    assertFalse(LeiosNotifyDiag.isNotifyThread("Reference Handler"));
  }
}
