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

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Guards the exact KVM1 lane-C production closure against private ledger value-model reuse. */
final class KalxasIndexValueClosureTest {

  private static final List<String> PRODUCTION_PATHS =
      List.of(
          "bean-index/src/main/java/com/zw3rk/bean/index/AssetAnalytics.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/AssetMetadataProjection.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/BlockProjector.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/Cip25RecordSource.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/CntAssetMetadataSnapshotProjection.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/CntAssetSnapshotProjection.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/CntDexExportMain.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/HandleIndex.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/HandleResolver.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/InMemoryIndex.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/IndexCodecs.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/IndexMutation.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/IndexQuery.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/IndexSnapshot.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/LayeredLsmIndex.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/Match.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/MatchCodec.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/OffHeapIndex.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/OnDiskCip25Records.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/OracleCrossCheck.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/OracleUtxoJson.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/Pattern.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/QueryIndex.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/RocksDbIndex.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/RocksDbReadView.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/SnapshotBootstrap.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/SundaeV3FastBackfill.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/backend/ProjectionBundleStore.java");

  @Test
  void authoritativeLaneNamesNoPrivateLedgerAssetOrMultiAsset() throws IOException {
    Path root = repositoryRoot();
    for (String relative : PRODUCTION_PATHS) {
      Path source = root.resolve(relative);
      String content = Files.readString(source);
      assertFalse(
          content.contains("com.zw3rk.bean.ledger.conway.AssetId"),
          () -> source + " names private ledger AssetId");
      assertFalse(
          content.contains("com.zw3rk.bean.ledger.conway.MultiAsset"),
          () -> source + " names private ledger MultiAsset");
    }
  }

  private static Path repositoryRoot() {
    Path current = Path.of("").toAbsolutePath();
    while (current != null && !Files.isDirectory(current.resolve("bean-index"))) {
      current = current.getParent();
    }
    if (current == null) {
      throw new IllegalStateException("cannot locate repository root");
    }
    return current;
  }
}
