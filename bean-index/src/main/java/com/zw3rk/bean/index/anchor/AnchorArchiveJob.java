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
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;

/**
 * The per-block archive loop (Workstream E, item 4): drains every anchor the {@link
 * LedgerProjection} exposes ({@link AnchorFeed#all} — pool / DRep / governance), archives each
 * <b>new</b> one via the {@link MetadataArchive} (fetch + fail-closed verify + content-addressed
 * store), and emits the resulting {@code metadata_anchor} row to a {@link MetadataAnchorSink}.
 * Re-running over the growing projection only archives anchors not seen before (deduped by {@code
 * kind|subject|hash}), so the caller can simply invoke {@link #run} after each followed block.
 */
public final class AnchorArchiveJob {

  private final MetadataArchive archive;
  private final MetadataAnchorSink sink;
  private final Set<String> archived = new HashSet<>();

  public AnchorArchiveJob(
      AnchorFetcher fetcher,
      BlobStore store,
      MetadataAnchorSink sink,
      AnchorMetadataParser parser) {
    this.archive = new MetadataArchive(fetcher, store, parser);
    this.sink = Objects.requireNonNull(sink, "sink");
  }

  /** Archive every not-yet-seen anchor in {@code projection}, then flush the sink. */
  public void run(LedgerProjection projection, String network, long nowEpochSec) {
    for (MetadataArchive.AnchorRecord rec : AnchorFeed.all(projection, network)) {
      String key = rec.kind() + "|" + rec.subjectId() + "|" + HexFormat.of().formatHex(rec.hash());
      if (archived.add(key)) {
        sink.accept(archive.archive(rec, nowEpochSec));
      }
    }
    sink.flush();
  }

  /** How many distinct anchors this job has archived so far (across all {@link #run} calls). */
  public int archivedCount() {
    return archived.size();
  }
}
