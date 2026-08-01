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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Keeps the Kalxas consumers on the immutable zw3rk header-observation seam. */
final class HeaderFactsConsumerBoundaryTest {

  private static final List<String> FORBIDDEN_DIRECT_TYPES =
      List.of("LeaderElection", "PraosHeader", "TPraosHeader", "Ratio");

  @Test
  void headerConsumersUseOnlyTheConsensusHeaderProjectionFacade() throws IOException {
    for (String relative :
        List.of(
            "bean-index/src/main/java/com/zw3rk/bean/index/http/scan/ScanBlockApi.java",
            "bean-index/src/main/java/com/zw3rk/bean/index/ingest/MultiEraBlockDecoder.java")) {
      String source = Files.readString(sourcePath(relative));
      assertTrue(
          source.contains("import com.zw3rk.bean.consensus.ConsensusHeaderProjection;"),
          () -> relative + " must import the supported ConsensusHeaderProjection facade");
      for (String forbidden : FORBIDDEN_DIRECT_TYPES) {
        assertFalse(
            source.contains("com.zw3rk.bean.consensus." + forbidden)
                || source.contains("com.zw3rk.bean.ledger.conway." + forbidden),
            () -> relative + " directly imports forbidden internal type " + forbidden);
      }
    }
  }

  private static Path sourcePath(String relative) {
    for (Path candidate : List.of(Path.of(relative), Path.of("..", relative))) {
      if (Files.isRegularFile(candidate)) {
        return candidate;
      }
    }
    throw new IllegalStateException("source not found from test cwd: " + relative);
  }
}
