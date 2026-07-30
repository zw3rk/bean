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
package com.zw3rk.bean.sentry.enricher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Keeps the sentry enricher on the immutable zw3rk transaction projection boundary. */
final class SentryEnricherLedgerBoundaryTest {

  private static final String SOURCE_ROOT =
      "sentry-enricher/src/main/java/com/zw3rk/bean/sentry/enricher/";

  private static final List<BoundaryRow> REMAINING_R12_ROWS =
      List.of(
          new BoundaryRow(
              "API-R12-1347",
              "BlockEnricher.java",
              "import com.zw3rk.bean.ledger.conway.ConwayBlockBody;"),
          new BoundaryRow("API-R12-1348", "BlockEnricher.java", "ConwayBlockBody.BlockTransaction"),
          new BoundaryRow(
              "API-R12-1349",
              "BlockEnricher.java",
              "import com.zw3rk.bean.ledger.conway.ConwayTx;"),
          new BoundaryRow(
              "API-R12-1352",
              "SentryValidator.java",
              "import com.zw3rk.bean.ledger.conway.ConwayBlockBody;"),
          new BoundaryRow(
              "API-R12-1353", "SentryValidator.java", "ConwayBlockBody.BlockTransaction"),
          new BoundaryRow(
              "API-R12-1354",
              "SentryValidator.java",
              "import com.zw3rk.bean.ledger.conway.ConwayTx;"),
          new BoundaryRow(
              "API-R12-1355",
              "SentryValidator.java",
              "import com.zw3rk.bean.ledger.conway.Transaction;"),
          new BoundaryRow("API-R12-1356", "SentryValidator.java", "Transaction.Input"),
          new BoundaryRow(
              "API-R12-1359",
              "TxEnricher.java",
              "import com.zw3rk.bean.ledger.conway.ConwayTx;"));

  @Test
  void enricherUsesOnlyTheLedgerTransactionProjection() throws IOException {
    Path repository = repositoryRoot();
    List<String> violations = new ArrayList<>();
    for (BoundaryRow row : REMAINING_R12_ROWS) {
      String source = Files.readString(repository.resolve(SOURCE_ROOT + row.file()));
      if (source.contains(row.forbidden())) {
        violations.add(row.id() + "=" + row.file() + ":" + row.forbidden());
      }
    }
    assertTrue(
        violations.isEmpty(),
        () -> "sentry enricher still names private ledger types: " + violations);

    for (String file : List.of("BlockEnricher.java", "SentryValidator.java", "TxEnricher.java")) {
      String source = Files.readString(repository.resolve(SOURCE_ROOT + file));
      assertEquals(
          1,
          source
              .lines()
              .filter(
                  line ->
                      line.equals(
                          "import com.zw3rk.bean.ledger.conway.api."
                              + "LedgerTransactionProjection;"))
              .count(),
          () -> file + " must import exactly the supported transaction projection");
    }
  }

  private static Path repositoryRoot() {
    Path current = Path.of("").toAbsolutePath();
    while (current != null && !Files.isDirectory(current.resolve("sentry-enricher"))) {
      current = current.getParent();
    }
    if (current == null) {
      throw new IllegalStateException("cannot locate repository root");
    }
    return current;
  }

  private record BoundaryRow(String id, String file, String forbidden) {}
}
