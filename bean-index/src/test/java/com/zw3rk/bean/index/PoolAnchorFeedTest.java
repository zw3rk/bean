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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.anchor.AnchorFeed;
import com.zw3rk.bean.index.anchor.AnchorResolver;
import com.zw3rk.bean.index.anchor.BlobStore;
import com.zw3rk.bean.index.anchor.MetadataArchive;
import com.zw3rk.bean.index.anchor.MetadataArchive.AnchorRecord;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Workstream E end-to-end vertical slice: a pool registration's on-chain metadata anchor flows
 * {@link LedgerProjection} → {@link AnchorFeed} → {@link MetadataArchive} → an OK {@code
 * metadata_anchor} row with the verified document stored content-addressed.
 */
final class PoolAnchorFeedTest {

  @Test
  void poolAnchorFlowsThroughTheArchive() {
    byte[] poolId = Fixtures.hash28(0x0B);
    byte[] vrf = Fixtures.hash32(0x0C);
    byte[] doc = "{\"ticker\":\"BEAN\"}".getBytes(StandardCharsets.UTF_8);
    byte[] metaHash = Blake2b.hash256(doc);
    Cert.PoolRegister.MetadataRef ref =
        new Cert.PoolRegister.MetadataRef("https://pool.example/meta.json", metaHash);

    LedgerProjection proj = new LedgerProjection();
    proj.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(0x10, List.of(new Cert.PoolRegister(poolId, vrf, ref)))))));

    List<AnchorRecord> anchors = AnchorFeed.poolAnchors(proj, "preview");
    assertEquals(1, anchors.size(), "the registered pool's anchor is fed");
    AnchorRecord rec = anchors.get(0);
    assertEquals("pool", rec.kind());
    assertEquals(HexFormat.of().formatHex(poolId), rec.subjectId());
    assertEquals("https://pool.example/meta.json", rec.url());
    assertArrayEquals(metaHash, rec.hash());

    // End-to-end: feed → archive (the fetcher returns the registered document) → OK row + blob.
    Map<String, byte[]> stored = new HashMap<>();
    BlobStore store = stored::put;
    MetadataArchive archive =
        new MetadataArchive(
            (url, hash) -> new AnchorResolver.Result(AnchorResolver.Verdict.OK, doc), store);

    MetadataArchive.ArchiveRow row = archive.archive(rec, 1234L);

    assertEquals("OK", row.hashVerified());
    assertEquals("pool", row.anchorKind());
    assertArrayEquals(doc, stored.get(row.r2ObjectKey()), "verified pool metadata is archived");
  }

  @Test
  void drepAnchorFlowsThroughTheArchive() {
    byte[] doc = "{\"name\":\"BEAN DRep\"}".getBytes(StandardCharsets.UTF_8);
    byte[] metaHash = Blake2b.hash256(doc);
    Credential drep = Credential.keyHash(Fixtures.hash28(0x0D));
    Cert.Anchor anchor = new Cert.Anchor("https://drep.example/meta.json", metaHash);

    LedgerProjection proj = new LedgerProjection();
    proj.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(
                        0x10, List.of(new Cert.RegDRep(drep, 500L, Optional.of(anchor))))))));

    List<AnchorRecord> anchors = AnchorFeed.drepAnchors(proj, "preview");
    assertEquals(1, anchors.size(), "the registered DRep's anchor is fed");
    AnchorRecord rec = anchors.get(0);
    assertEquals("drep", rec.kind());
    assertEquals("key:" + HexFormat.of().formatHex(Fixtures.hash28(0x0D)), rec.subjectId());
    assertEquals("https://drep.example/meta.json", rec.url());

    Map<String, byte[]> stored = new HashMap<>();
    MetadataArchive archive =
        new MetadataArchive(
            (url, hash) -> new AnchorResolver.Result(AnchorResolver.Verdict.OK, doc), stored::put);
    MetadataArchive.ArchiveRow row = archive.archive(rec, 1234L);
    assertEquals("OK", row.hashVerified());
    assertEquals("drep", row.anchorKind());
    assertArrayEquals(doc, stored.get(row.r2ObjectKey()), "verified DRep metadata is archived");
  }
}
