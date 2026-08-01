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
package com.zw3rk.bean.sentry.validator;

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Pins the K7 runtime to supported ledger and storage projections. */
final class SentryValidatorRuntimeBoundaryTest {

  private static final List<String> RUNTIME_SOURCES =
      List.of(
          "BlockEvolveFeed.java",
          "DryRunValidator.java",
          "DryRunValidatorMain.java",
          "LiveLedgerState.java",
          "OracleReplay.java");

  @Test
  void runtimeNamesNoProviderImplementationModel() throws IOException {
    Path source =
        repositoryRoot()
            .resolve(
                "sentry-validator/src/main/java/com/zw3rk/bean/sentry/validator");
    for (String file : RUNTIME_SOURCES) {
      String content = Files.readString(source.resolve(file));
      for (String forbidden :
          List.of(
              "com.zw3rk.bean.ledger.conway.ConwayBlockBody",
              "com.zw3rk.bean.ledger.conway.ConwayTx",
              "com.zw3rk.bean.ledger.conway.LedgerPoint",
              "com.zw3rk.bean.ledger.conway.ProtocolParams",
              "com.zw3rk.bean.ledger.conway.SnapshotLoader",
              "com.zw3rk.bean.ledger.conway.Transaction",
              "com.zw3rk.bean.ledger.conway.UtxoEntry",
              "com.zw3rk.bean.storage.BloomFilter",
              "com.zw3rk.bean.storage.LsmUtxoStore",
              "com.zw3rk.bean.storage.UtxoLookup",
              "com.zw3rk.bean.storage.UtxoRun")) {
        assertFalse(content.contains(forbidden), () -> file + " names " + forbidden);
      }
    }
  }

  @Test
  void legacySnapshotScannerIsDeleted() {
    Path scanner =
        repositoryRoot()
            .resolve(
                "sentry-validator/src/main/java/com/zw3rk/bean/sentry/validator/SnapshotUtxoScan.java");
    assertFalse(Files.exists(scanner), "LedgerSnapshotReader must own snapshot decoding");
  }

  private static Path repositoryRoot() {
    Path current = Path.of("").toAbsolutePath();
    while (current != null && !Files.isDirectory(current.resolve("sentry-validator"))) {
      current = current.getParent();
    }
    if (current == null) {
      throw new IllegalStateException("cannot locate repository root");
    }
    return current;
  }
}
