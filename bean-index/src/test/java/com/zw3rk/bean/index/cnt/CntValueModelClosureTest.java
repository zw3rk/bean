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
package com.zw3rk.bean.index.cnt;

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** Keeps CNT metadata consumers independent of the zw3rk ledger's private value model. */
final class CntValueModelClosureTest {

  @Test
  void productionSourcesNeverConsumePrivateLedgerValueTypes() throws IOException {
    try (Stream<Path> files = Files.walk(productionSources())) {
      for (Path file : files.filter(Files::isRegularFile).toList()) {
        String source = Files.readString(file);
        assertFalse(
            source.contains("com.zw3rk.bean.ledger.conway.AssetId"),
            () -> file + " names the private ledger AssetId");
        assertFalse(
            source.contains("com.zw3rk.bean.ledger.conway.MultiAsset"),
            () -> file + " names the private ledger MultiAsset");
        assertFalse(
            source.contains("import com.zw3rk.bean.ledger.conway.*;"),
            () -> file + " uses a private-ledger wildcard import");
      }
    }
  }

  private static Path productionSources() {
    Path relative =
        Path.of("bean-index/src/main/java/com/zw3rk/bean/index/cnt");
    for (Path candidate : new Path[] {relative, Path.of("..").resolve(relative)}) {
      if (Files.isDirectory(candidate)) {
        return candidate;
      }
    }
    throw new IllegalStateException("cannot locate CNT production sources");
  }
}
