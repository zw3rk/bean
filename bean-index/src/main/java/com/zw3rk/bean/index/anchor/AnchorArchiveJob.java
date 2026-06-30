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

import com.zw3rk.bean.index.LedgerProjection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The per-block archive loop (Workstream E, item 4): drains every anchor the {@link
 * LedgerProjection} exposes ({@link AnchorFeed#all} — pool / DRep / governance), archives each
 * <b>new</b> one via the {@link MetadataArchive} (fetch + fail-closed verify + content-addressed
 * store), and emits the resulting {@code metadata_anchor} row to a {@link MetadataAnchorSink}.
 * Re-running over the growing projection only archives anchors not seen before (deduped by {@code
 * kind|subject|hash}), so the caller can simply invoke {@link #run} after each followed block.
 *
 * <p><b>Reconcile (self-heal).</b> ClickHouse is a write-only downstream copy of these rows — it
 * never pulls back, so a lost {@code INSERT} (a sink outage, a crash with an unsent batch) leaves a
 * gap that only a re-push closes. {@link #run} alone re-pushes only on process restart (the dedup
 * is in-memory). {@link #reconcile} re-emits <b>every</b> known row to the sink without re-fetching
 * the source documents (the rows are remembered here; the verified blobs already live in the
 * BlobStore), so a periodic reconcile makes ClickHouse converge to this job's full anchor set
 * continuously, independent of restarts. Idempotent at the sink: {@code metadata_anchor} is a
 * {@code ReplacingMergeTree} keyed on {@code (network, kind, subject, hash)}.
 *
 * <p>Thread-safe: {@link #run} and {@link #reconcile} are synchronized, so a reconcile fired from a
 * timer cannot interleave with a per-block run.
 */
public final class AnchorArchiveJob {

  private final MetadataArchive archive;
  private final MetadataAnchorSink sink;

  // key (kind|subject|hash) → the last row produced for that anchor. Lets reconcile RE-EMIT the
  // full
  // set to the sink without re-fetching every source URL (which would hammer operators' servers).
  private final Map<String, MetadataArchive.ArchiveRow> rows = new HashMap<>();

  public AnchorArchiveJob(
      AnchorFetcher fetcher,
      BlobStore store,
      MetadataAnchorSink sink,
      AnchorMetadataParser parser) {
    this.archive = new MetadataArchive(fetcher, store, parser);
    this.sink = Objects.requireNonNull(sink, "sink");
  }

  private static String key(MetadataArchive.AnchorRecord rec) {
    return rec.kind() + "|" + rec.subjectId() + "|" + HexFormat.of().formatHex(rec.hash());
  }

  /**
   * Archive every not-yet-seen anchor in {@code projection} (fetch+verify), then flush the sink.
   */
  public synchronized void run(LedgerProjection projection, String network, long nowEpochSec) {
    run(AnchorFeed.all(projection, network), nowEpochSec);
  }

  /**
   * Archive every not-yet-seen anchor in {@code records} (fetch+verify), then flush the sink.
   */
  public synchronized void run(List<MetadataArchive.AnchorRecord> records, long nowEpochSec) {
    for (MetadataArchive.AnchorRecord rec : records) {
      String k = key(rec);
      if (!rows.containsKey(k)) {
        MetadataArchive.ArchiveRow row = archive.archive(rec, nowEpochSec);
        rows.put(k, row);
        sink.accept(row);
      }
    }
    sink.flush();
  }

  /**
   * Re-push EVERY anchor in {@code projection} to the sink so ClickHouse re-converges without a
   * restart: a known anchor re-emits its remembered row (no re-fetch); one not yet archived (e.g.
   * the archive was enabled mid-run) is archived now. Then flush.
   */
  public synchronized void reconcile(
      LedgerProjection projection, String network, long nowEpochSec) {
    reconcile(AnchorFeed.all(projection, network), nowEpochSec);
  }

  /**
   * Re-push EVERY anchor in {@code records}. Use this when the caller needs to snapshot records on
   * the ingest thread, then do fetch/store/sink work elsewhere.
   */
  public synchronized void reconcile(
      List<MetadataArchive.AnchorRecord> records, long nowEpochSec) {
    for (MetadataArchive.AnchorRecord rec : records) {
      String k = key(rec);
      MetadataArchive.ArchiveRow row = rows.get(k);
      if (row == null) {
        row = archive.archive(rec, nowEpochSec);
        rows.put(k, row);
      }
      sink.accept(row); // re-push; the sink's ReplacingMergeTree target dedups
    }
    sink.flush();
  }

  /** How many distinct anchors this job has archived so far (across all {@link #run} calls). */
  public synchronized int archivedCount() {
    return rows.size();
  }
}
