// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// Licensed under the Apache License, Version 2.0 — see LICENSE.
package com.zw3rk.bean.network.protocols.leios.demo;

import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;

/**
 * The single default-off diagnostic flag for the LeiosNotify intake ({@code
 * cardano.bean.leios.notify.diag}), covering the three notify diagnostics together: the KIND of
 * each link's first notification ({@link #firstNotificationLine}), the majority-silent alarm (see
 * {@link LeiosNotifyPipelineStats}), and the bounded virtual-thread dump below ({@link
 * #dumpNotifyThreads}).
 *
 * <p>Follows the {@code -Dcardano.bean.leios.*} convention (see {@code LeiosClosureSourceResolver}
 * and {@link LeiosEbFollower#NOTIFY_ROTATE_PROPERTY}): parsed leniently, a missing or malformed
 * value keeps the documented default (off), never throws. Rollback: unset the property (or set it
 * to anything but {@code true}) and restart — the first-notification line reverts to its legacy
 * text, the pipeline status line loses its counter, and no dump ever runs.
 */
public final class LeiosNotifyDiag {

  private LeiosNotifyDiag() {}

  /**
   * Operator override (default {@code false} = today's exact behaviour): arm all three LeiosNotify
   * diagnostics — per-link first-notification KIND logging, the majority-silent alarm with its
   * virtual-thread dump, and the {@code majSilent} episode counter on the periodic {@code
   * notify-pipe} status line.
   */
  public static final String DIAG_PROPERTY = "cardano.bean.leios.notify.diag";

  /** Whether {@link #DIAG_PROPERTY} arms the notify diagnostics now. */
  public static boolean enabled() {
    return Boolean.getBoolean(DIAG_PROPERTY);
  }

  /**
   * How many consecutive majority-silent periodic samples open a silent episode (see {@link
   * LeiosNotifyPipelineStats}): two, so one quiet minute alone never alarms.
   */
  static final int SILENT_SAMPLES_TO_ALARM = 2;

  /**
   * While a silent episode persists, re-dump the notify threads at most this often (in periodic
   * samples): the opening dump plus one repeat per this many further silent samples.
   */
  static final int DUMP_EVERY_SILENT_SAMPLES = 5;

  /** A strictly-more-than-half of the registered notify links is silent. */
  public static boolean majoritySilent(int silentLinks, int totalLinks) {
    return totalLinks > 0 && silentLinks * 2 > totalLinks;
  }

  /**
   * The KIND of one decoded notify message for the first-notification line: {@code announcement},
   * {@code votes(n=…)}, {@code offers(body)} / {@code offers(closure)}, {@code done}, or {@code
   * other} for the protocol framings (quit/cancel) that never carry chain data.
   */
  public static String kindOf(DemoLeiosNotify message) {
    return switch (message) {
      case DemoLeiosNotify.BlockAnnouncement ignored -> "announcement";
      case DemoLeiosNotify.Votes v -> "votes(n=" + v.votes().size() + ")";
      case DemoLeiosNotify.BlockOffer ignored -> "offers(body)";
      case DemoLeiosNotify.BlockTxsOffer ignored -> "offers(closure)";
      case DemoLeiosNotify.Done ignored -> "done";
      default -> "other";
    };
  }

  /**
   * Why the standing link's first notification did or did not start a fetch: offers fetch (inline,
   * or off the loop on the offer worker), an announcement never does (it carries no body — it is
   * stored under {@link WireGeneration#W41} and ignored before it), and a W41 offer without a
   * closure bound is skipped.
   */
  static String standingFetchNote(
      DemoLeiosNotify message, boolean w41, boolean hasClosureBound, boolean offLoop) {
    if (message instanceof DemoLeiosNotify.BlockOffer
        || message instanceof DemoLeiosNotify.BlockTxsOffer) {
      if (w41 && !hasClosureBound) {
        return "fetch-skipped(no-closure-bound)";
      }
      return offLoop ? "fetch-started(offer-worker)" : "fetch-started(inline)";
    }
    if (message instanceof DemoLeiosNotify.BlockAnnouncement announcement) {
      if (!announcement.announcement().isPresent()) {
        return "fetch-skipped(empty-announcement)";
      }
      return w41
          ? "fetch-skipped(announcement-stored-no-body-to-fetch)"
          : "fetch-skipped(announcement-ignored-pre-W41)";
    }
    return "fetch-n/a";
  }

  /**
   * Why the intake link's first notification did or did not start a fetch: an intake link never
   * fetches itself (notify-only by design) — it records offers into the shared book, whose
   * listener fires the puller's directed dial, and it ignores announcements entirely.
   */
  static String intakeFetchNote(DemoLeiosNotify message) {
    if (message instanceof DemoLeiosNotify.BlockOffer
        || message instanceof DemoLeiosNotify.BlockTxsOffer) {
      return "fetch-skipped(notify-only-intake;book-recorded)";
    }
    if (message instanceof DemoLeiosNotify.BlockAnnouncement) {
      return "fetch-skipped(intake-ignores-announcements)";
    }
    return "fetch-n/a";
  }

  /**
   * The legacy first-notification line, byte-for-byte what the loops logged before the
   * diagnostics existed. Logged at the old position (before decoding) whenever this link's first
   * notification arrives, however the decode turns out — so rotation's {@code seen} input and the
   * disarmed log are unaffected by decode failures.
   *
   * @param scope {@code "standing"} or {@code "intake"} (the legacy line's prefix differs per link)
   */
  static String legacyFirstNotificationLine(String scope, String peerLabel) {
    return switch (scope) {
      case "intake" -> "🌿 offer-intake: " + peerLabel + " delivered its first notification";
      default ->
          "🌿 LeiosNotify: standing EB connection to "
              + peerLabel
              + " delivered its first notification";
    };
  }

  /**
   * The first-notification line for one notify link. With the diagnostics off this is byte-for-byte
   * the legacy line; armed, it appends the decoded KIND and the fetch disposition, e.g. {@code …
   * delivered its first notification: kind=votes(n=3) fetch=fetch-n/a}.
   *
   * @param scope {@code "standing"} or {@code "intake"} (the legacy line's prefix differs per link)
   */
  public static String firstNotificationLine(
      String scope, String peerLabel, DemoLeiosNotify message, String fetchNote) {
    String legacy = legacyFirstNotificationLine(scope, peerLabel);
    if (!enabled()) {
      return legacy;
    }
    return legacy + ": kind=" + kindOf(message) + " fetch=" + fetchNote;
  }

  /**
   * Whether a thread belongs to the LeiosNotify intake: every notify link thread is named {@code
   * leios-…} (standing keepalive/inactivity/serve/offer-worker, intake keepalive/inactivity) or
   * carries {@code notify}.
   */
  static boolean isNotifyThread(String name) {
    return name.contains("leios-") || name.contains("notify");
  }

  /** How many notify-thread blocks a dump keeps. */
  static final int MAX_DUMP_THREADS = 32;

  /** How many stack lines a dump keeps per notify thread (plus its header). */
  static final int MAX_FRAMES_PER_THREAD = 16;

  /** The hard cap on a returned dump, in characters. */
  static final int MAX_DUMP_CHARS = 16_384;

  /** How much of the JVM-written thread dump file is read back before filtering, in characters. */
  static final int MAX_DUMP_FILE_CHARS = 262_144;

  /**
   * A bounded dump of the {@code leios-*}/{@code *notify*} virtual threads, produced by the JVM
   * itself in-process — no {@code jcmd} subprocess. The primary mechanism is {@link
   * com.sun.management.HotSpotDiagnosticMXBean#dumpThreads}: unlike {@link
   * Thread#getAllStackTraces} (and the {@code threadPrint} diagnostic command, which both omit
   * virtual threads — measured), its dump includes them. The dump is taken in {@code TEXT_PLAIN},
   * read back bounded, filtered to the notify threads, and the file is deleted; the fallback is
   * the platform-thread-only {@link Thread#getAllStackTraces} view, clearly marked as such.
   *
   * <p>Rate limiting lives with the caller (the majority-silent alarm dumps at most on episode
   * start plus every {@link #DUMP_EVERY_SILENT_SAMPLES} further silent samples); size bounding
   * lives here and always holds, however often this is called.
   */
  public static String dumpNotifyThreads() {
    String dump = mxBeanDump();
    if (dump != null) {
      return dump;
    }
    return platformThreadDump();
  }

  private static String mxBeanDump() {
    java.nio.file.Path dir = null;
    java.nio.file.Path file = null;
    try {
      com.sun.management.HotSpotDiagnosticMXBean mx =
          java.lang.management.ManagementFactory.getPlatformMXBean(
              com.sun.management.HotSpotDiagnosticMXBean.class);
      // dumpThreads creates the file itself and refuses a path that already exists, so the
      // temp directory is created first and the dump goes to a not-yet-existing file inside.
      dir = java.nio.file.Files.createTempDirectory("bean-leios-notify-threads");
      file = dir.resolve("threads.dump");
      mx.dumpThreads(
          file.toString(),
          com.sun.management.HotSpotDiagnosticMXBean.ThreadDumpFormat.TEXT_PLAIN);
      StringBuilder kept = new StringBuilder(4096);
      kept.append(
          "🌿 notify-diag: notify-thread dump (JVM dumpThreads, includes virtual threads):\n");
      int threads = 0;
      int frames = 0;
      boolean keeping = false;
      String content;
      try (java.io.BufferedReader reader = java.nio.file.Files.newBufferedReader(file)) {
        StringBuilder head = new StringBuilder(Math.min(MAX_DUMP_FILE_CHARS, 65536));
        char[] buf = new char[8192];
        int n;
        while (head.length() < MAX_DUMP_FILE_CHARS && (n = reader.read(buf)) != -1) {
          head.append(buf, 0, n);
        }
        content = head.toString();
      }
      for (String line : content.split("\n")) {
        if (line.startsWith("#")) {
          keeping = threads < MAX_DUMP_THREADS && isNotifyThread(threadNameOf(line));
          frames = 0;
          if (keeping) {
            threads++;
          }
        }
        if (keeping && frames <= MAX_FRAMES_PER_THREAD) {
          if (kept.length() + line.length() + 1 > MAX_DUMP_CHARS) {
            break;
          }
          kept.append(line).append('\n');
          frames++;
        }
      }
      if (threads == 0) {
        kept.append("(no leios-/notify threads in this JVM dump)\n");
      }
      return kept.toString();
    } catch (Exception | LinkageError failed) {
      return null;
    } finally {
      if (file != null) {
        try {
          java.nio.file.Files.deleteIfExists(file);
        } catch (java.io.IOException ignored) {
          // The temp dump is best-effort evidence; a leftover is the OS temp cleaner's.
        }
      }
      if (dir != null) {
        try {
          java.nio.file.Files.deleteIfExists(dir);
        } catch (java.io.IOException ignored) {
          // Same as above: the empty temp directory is the OS temp cleaner's if we lose it.
        }
      }
    }
  }

  /** The thread name quoted in a {@code dumpThreads} text header ({@code #n "name" …}). */
  static String threadNameOf(String header) {
    int open = header.indexOf('"');
    int close = header.indexOf('"', open + 1);
    if (open < 0 || close <= open) {
      return "";
    }
    return header.substring(open + 1, close);
  }

  private static String platformThreadDump() {
    StringBuilder kept = new StringBuilder(4096);
    kept.append(
        "🌿 notify-diag: notify-thread dump (Thread.getAllStackTraces fallback:"
            + " PLATFORM THREADS ONLY, virtual threads omitted):\n");
    int threads = 0;
    for (var entry : Thread.getAllStackTraces().entrySet()) {
      if (!isNotifyThread(entry.getKey().getName())) {
        continue;
      }
      if (threads >= MAX_DUMP_THREADS || kept.length() >= MAX_DUMP_CHARS) {
        break;
      }
      threads++;
      String header = "\"" + entry.getKey().getName() + "\" " + entry.getKey().getState();
      if (kept.length() + header.length() + 1 > MAX_DUMP_CHARS) {
        break;
      }
      kept.append(header).append('\n');
      int frames = 0;
      for (StackTraceElement frame : entry.getValue()) {
        if (frames >= MAX_FRAMES_PER_THREAD || kept.length() >= MAX_DUMP_CHARS) {
          break;
        }
        String at = "    at " + frame;
        if (kept.length() + at.length() + 1 > MAX_DUMP_CHARS) {
          break;
        }
        kept.append(at).append('\n');
        frames++;
      }
    }
    if (threads == 0) {
      kept.append("(no leios-/notify platform threads visible)\n");
    }
    return kept.toString();
  }
}
