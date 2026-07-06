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
package com.zw3rk.bean.index.anchor;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The bounded, non-destructive anchor re-resolution pass (ADR-0036 Decision 1-2). It reads the
 * <b>failed</b> anchor set — {@code hash_verified IN ('UNFETCHABLE','MISMATCH')} — from a {@link
 * FailedAnchorSource} (ClickHouse, the source of truth for <em>what failed</em>, not the possibly-
 * empty projection), reconstructs each {@link MetadataArchive.AnchorRecord}, and re-archives it
 * through the existing {@link MetadataArchive} + {@link MetadataAnchorSink}, <b>bypassing the
 * in-memory seen-cache</b> that {@link AnchorArchiveJob} uses to avoid re-hammering operators.
 *
 * <p>Because {@code sentry.metadata_anchor} is a {@code ReplacingMergeTree(updated_at)} keyed on
 * the <em>invariant on-chain</em> {@code (network, anchor_kind, subject_id, anchor_hash)}, a
 * re-fetch emits a row with the identical sort key and a fresher {@code updated_at}; a now-OK row
 * supersedes the stale UNFETCHABLE on merge — <b>no DELETE</b>. The prior {@code
 * first_seen_onchain} is carried forward (never regressed to the retry time).
 *
 * <p><b>Operator-friendly</b>: only the failed set is re-hit, with bounded concurrency + per-fetch
 * jitter so the ~1600-anchor pass spreads out. The same job serves both the one-shot recovery pass
 * and the periodic low-cadence self-heal.
 */
public final class AnchorRetryJob {

  /**
   * One failed anchor read back from the store: the on-chain identity + its recorded first-sight.
   */
  public record FailedAnchor(
      String network,
      String anchorKind,
      String subjectId,
      String anchorUrl,
      String anchorHashHex,
      long firstSeenOnchain) {}

  /** The source of the current failed set (a ClickHouse SELECT in production; a stub in tests). */
  @FunctionalInterface
  public interface FailedAnchorSource {
    List<FailedAnchor> readFailedAnchors();
  }

  /**
   * A one-pass summary for logging/verification. {@code byReason} counts the emitted rows' reasons.
   */
  public record Summary(
      int retried, int ok, int mismatch, int stillUnfetchable, Map<String, Integer> byReason) {
    @Override
    public String toString() {
      return "retried="
          + retried
          + " ok="
          + ok
          + " mismatch="
          + mismatch
          + " still_unfetchable="
          + stillUnfetchable
          + " by-reason="
          + byReason;
    }
  }

  private final FailedAnchorSource source;
  private final MetadataArchive archive;
  private final MetadataAnchorSink sink;
  private final int concurrency;
  private final long maxJitterMillis;

  /**
   * @param concurrency the maximum number of simultaneous fetches (rate-limit; e.g. 4-8).
   * @param maxJitterMillis an upper bound on a random per-fetch pre-sleep (0 disables); spreads the
   *     pass out so no operator is hammered.
   */
  public AnchorRetryJob(
      FailedAnchorSource source,
      MetadataArchive archive,
      MetadataAnchorSink sink,
      int concurrency,
      long maxJitterMillis) {
    this.source = Objects.requireNonNull(source, "source");
    this.archive = Objects.requireNonNull(archive, "archive");
    this.sink = Objects.requireNonNull(sink, "sink");
    if (concurrency <= 0) {
      throw new IllegalArgumentException("concurrency must be > 0");
    }
    this.concurrency = concurrency;
    if (maxJitterMillis < 0) {
      throw new IllegalArgumentException("maxJitterMillis must be >= 0");
    }
    this.maxJitterMillis = maxJitterMillis;
  }

  /**
   * Run one pass: read the failed set, re-resolve each (bounded/jittered), emit each superseding
   * row to the sink, then flush. Idempotent and safely re-runnable (ReplacingMergeTree collapses
   * duplicates).
   */
  public Summary runOnce(long nowEpochSec) {
    List<FailedAnchor> failed = source.readFailedAnchors();

    // Fetch concurrently but bounded; collect the rows, then load the sink sequentially so the
    // single INSERT is deterministic and the sink need not be re-entrant.
    List<MetadataArchive.ArchiveRow> rows = new CopyOnWriteArrayList<>();
    Semaphore gate = new Semaphore(concurrency);
    try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
      for (FailedAnchor fa : failed) {
        acquire(gate);
        exec.submit(
            () -> {
              try {
                jitter();
                rows.add(reArchive(fa, nowEpochSec));
              } finally {
                gate.release();
              }
            });
      }
    } // close() awaits all tasks

    int ok = 0;
    int mismatch = 0;
    int stillUnfetchable = 0;
    Map<String, Integer> byReason = new TreeMap<>();
    for (MetadataArchive.ArchiveRow row : rows) {
      sink.accept(row);
      switch (row.hashVerified()) {
        case "OK" -> ok++;
        case "MISMATCH" -> mismatch++;
        default -> stillUnfetchable++;
      }
      byReason.merge(row.reason(), 1, Integer::sum);
    }
    sink.flush();
    return new Summary(failed.size(), ok, mismatch, stillUnfetchable, byReason);
  }

  private MetadataArchive.ArchiveRow reArchive(FailedAnchor fa, long nowEpochSec) {
    MetadataArchive.AnchorRecord rec =
        new MetadataArchive.AnchorRecord(
            fa.network(),
            fa.anchorKind(),
            fa.subjectId(),
            fa.anchorUrl(),
            java.util.HexFormat.of().parseHex(fa.anchorHashHex()));
    // Preserve the prior first_seen_onchain — a retry must not stamp it as "now" (ADR-0036 caveat).
    return archive.archive(rec, nowEpochSec, fa.firstSeenOnchain());
  }

  private void jitter() {
    if (maxJitterMillis <= 0) {
      return;
    }
    try {
      Thread.sleep(ThreadLocalRandom.current().nextLong(maxJitterMillis + 1));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static void acquire(Semaphore gate) {
    try {
      gate.acquire();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("anchor retry interrupted while scheduling", e);
    }
  }
}
