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

import com.zw3rk.bean.index.cnt.OffChainTokenMetadataSource;
import com.zw3rk.bean.index.projection.JsonEachRowGolden;
import com.zw3rk.bean.index.projection.ProjectionContext;
import com.zw3rk.bean.index.projection.ProjectionRow;
import com.zw3rk.bean.index.projection.ProjectionRunners;
import com.zw3rk.bean.index.projection.ProjectionTableSpecs;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Golden JSONEachRow fixtures for deterministic CNT public-metadata projections. */
final class ProjectionPublicMetadataGoldenTest {

  @Test
  void cntAssetSnapshotMatchesJsonEachRowGolden() throws Exception {
    ProjectionFixtureCorpus corpus = ProjectionFixtureCorpus.cntPublicMetadata();
    List<ProjectionRow> rows = new ArrayList<>();

    ProjectionRunners.runSnapshot(
        ProjectionContext.of("preview", corpus.index()),
        rows::add,
        new CntAssetSnapshotProjection(corpus.cip26()));

    JsonEachRowGolden.assertResource(
        "projection-golden/cnt_asset.jsonl",
        JsonEachRowGolden.linesFor(rows, ProjectionTableSpecs.CNT_ASSET));
  }

  @Test
  void cntMetadataSnapshotMatchesCip25AndCip68JsonEachRowGolden() throws Exception {
    ProjectionFixtureCorpus corpus = ProjectionFixtureCorpus.cntPublicMetadata();
    List<ProjectionRow> rows = new ArrayList<>();

    ProjectionRunners.runSnapshot(
        ProjectionContext.of("preview", corpus.index()),
        rows::add,
        new CntAssetMetadataSnapshotProjection(
            corpus.assetMetadata(), OffChainTokenMetadataSource.NONE));

    JsonEachRowGolden.assertResource(
        "projection-golden/cnt_asset_metadata.jsonl",
        JsonEachRowGolden.linesFor(rows, ProjectionTableSpecs.CNT_ASSET_METADATA));
  }
}
