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
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Maps the ledger projection's on-chain anchors into {@link MetadataArchive.AnchorRecord}s for the
 * archive (Workstream E; lode/plan/bean-sentry-enrichment-design.md §E). Pool anchors today; DRep /
 * governance / constitution anchors join once ledger-conway retains them (§E, follow-up E3).
 */
public final class AnchorFeed {

  private AnchorFeed() {}

  /** Every registered pool's metadata anchor as an archive record for {@code network}. */
  public static List<MetadataArchive.AnchorRecord> poolAnchors(
      LedgerProjection projection, String network) {
    List<MetadataArchive.AnchorRecord> out = new ArrayList<>();
    for (Map.Entry<String, Cert.PoolRegister.MetadataRef> e : projection.poolAnchors().entrySet()) {
      Cert.PoolRegister.MetadataRef ref = e.getValue();
      out.add(new MetadataArchive.AnchorRecord(network, "pool", e.getKey(), ref.url(), ref.hash()));
    }
    return out;
  }

  /** Every registered DRep's metadata anchor as an archive record for {@code network}. */
  public static List<MetadataArchive.AnchorRecord> drepAnchors(
      LedgerProjection projection, String network) {
    List<MetadataArchive.AnchorRecord> out = new ArrayList<>();
    for (Map.Entry<Credential, Cert.Anchor> e : projection.drepAnchors().entrySet()) {
      Credential cred = e.getKey();
      Cert.Anchor anchor = e.getValue();
      String subjectId =
          (cred.isScript() ? "script:" : "key:") + HexFormat.of().formatHex(cred.hash());
      out.add(
          new MetadataArchive.AnchorRecord(
              network, "drep", subjectId, anchor.url(), anchor.hash()));
    }
    return out;
  }
}
