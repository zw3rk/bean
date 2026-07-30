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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.anchor.AnchorArchiveJob;
import com.zw3rk.bean.index.anchor.AnchorMetadataParser;
import com.zw3rk.bean.index.anchor.AnchorResolver;
import com.zw3rk.bean.index.anchor.MetadataAnchorSink;
import com.zw3rk.bean.index.anchor.MetadataArchive;
import com.zw3rk.bean.ledger.conway.Cert;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link AnchorArchiveJob} archives each new anchor (fetch+verify+store → row), emits it to the
 * sink, and dedups on re-run. Per-block callers feed block-local anchors; reconcile drains the full
 * projection snapshot.
 */
final class AnchorArchiveJobTest {

  /** A sink that just records the rows it is handed. */
  private static final class CollectingSink implements MetadataAnchorSink {
    final List<MetadataArchive.ArchiveRow> rows = new ArrayList<>();
    int flushes = 0;

    @Override
    public void accept(MetadataArchive.ArchiveRow row) {
      rows.add(row);
    }

    @Override
    public void flush() {
      flushes++;
    }
  }

  @Test
  void archivesPoolAnchorOnceThenDedups() {
    byte[] doc = "{\"ticker\":\"BEAN\",\"name\":\"BEAN Pool\"}".getBytes(StandardCharsets.UTF_8);
    byte[] hash = Blake2b.hash256(doc);
    byte[] poolId = Fixtures.hash28(0x0B);
    byte[] vrf = Fixtures.hash32(0x0C);
    Cert.PoolRegister.MetadataRef ref =
        new Cert.PoolRegister.MetadataRef("https://pool.example/meta.json", hash);

    LedgerProjection proj = new LedgerProjection();
    proj.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(0x10, List.of(new Cert.PoolRegister(poolId, vrf, ref)))))));

    Map<String, byte[]> stored = new HashMap<>();
    CollectingSink sink = new CollectingSink();
    AnchorArchiveJob job =
        new AnchorArchiveJob(
            (url, h) -> new AnchorResolver.Result(AnchorResolver.Verdict.OK, doc),
            stored::put,
            sink,
            AnchorMetadataParser.standard());

    job.run(proj, "preview", 1L);

    assertEquals(1, sink.rows.size(), "one anchor archived");
    MetadataArchive.ArchiveRow row = sink.rows.get(0);
    assertEquals("pool", row.anchorKind());
    assertEquals("OK", row.hashVerified());
    assertEquals("BEAN", row.ticker(), "ticker parsed from the verified blob");
    assertEquals("BEAN Pool", row.name());
    assertFalse(stored.isEmpty(), "the verified blob is stored");
    assertEquals(1, sink.flushes, "flushed once");

    // Re-running over the same projection archives nothing new (dedup by kind|subject|hash).
    job.run(proj, "preview", 2L);
    assertEquals(1, sink.rows.size(), "dedup — no new archive on re-run");
    assertEquals(1, job.archivedCount());
  }

  @Test
  void archivesBlockLocalRecordsWithoutProjectionScan() {
    byte[] doc = "{\"ticker\":\"BEAN\"}".getBytes(StandardCharsets.UTF_8);
    byte[] hash = Blake2b.hash256(doc);
    MetadataArchive.AnchorRecord rec =
        new MetadataArchive.AnchorRecord(
            "preview", "pool", "pool1", "https://pool.example/meta.json", hash);

    int[] fetches = {0};
    CollectingSink sink = new CollectingSink();
    AnchorArchiveJob job =
        new AnchorArchiveJob(
            (url, h) -> {
              fetches[0]++;
              return new AnchorResolver.Result(AnchorResolver.Verdict.OK, doc);
            },
            new HashMap<String, byte[]>()::put,
            sink,
            AnchorMetadataParser.standard());

    job.run(List.of(rec), 1L);
    job.run(List.of(rec), 2L);

    assertEquals(1, fetches[0], "block-local run dedups by kind|subject|hash");
    assertEquals(1, sink.rows.size());
    assertEquals(2, sink.flushes, "each run still flushes the sink");
  }

  @Test
  void reconcileRePushesKnownRowsWithoutRefetching() {
    byte[] doc = "{\"ticker\":\"BEAN\"}".getBytes(StandardCharsets.UTF_8);
    byte[] hash = Blake2b.hash256(doc);
    Cert.PoolRegister.MetadataRef ref =
        new Cert.PoolRegister.MetadataRef("https://pool.example/meta.json", hash);
    LedgerProjection proj = new LedgerProjection();
    proj.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(
                        0x10,
                        List.of(
                            new Cert.PoolRegister(
                                Fixtures.hash28(0x0B), Fixtures.hash32(0x0C), ref)))))));

    int[] fetches = {0};
    CollectingSink sink = new CollectingSink();
    AnchorArchiveJob job =
        new AnchorArchiveJob(
            (url, h) -> {
              fetches[0]++;
              return new AnchorResolver.Result(AnchorResolver.Verdict.OK, doc);
            },
            new HashMap<String, byte[]>()::put,
            sink,
            AnchorMetadataParser.standard());

    job.run(proj, "preview", 1L);
    assertEquals(1, fetches[0], "one fetch on first archive");
    assertEquals(1, sink.rows.size());

    // Reconcile re-emits the known row to the sink (the CH self-heal) WITHOUT hitting the network.
    job.reconcile(proj, "preview", 2L);
    assertEquals(1, fetches[0], "reconcile must NOT re-fetch the source document");
    assertEquals(2, sink.rows.size(), "the row is re-pushed for ClickHouse to re-converge");
    assertEquals("BEAN", sink.rows.get(1).ticker());
    assertEquals(2, sink.flushes, "reconcile flushes");
  }
}
