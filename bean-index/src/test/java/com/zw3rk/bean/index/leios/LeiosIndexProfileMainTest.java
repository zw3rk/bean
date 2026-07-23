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
package com.zw3rk.bean.index.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class LeiosIndexProfileMainTest {

  @Test
  void emitsTheDocumentedSyntheticProfile(@TempDir Path dir) throws Exception {
    Path out = dir.resolve("profile");

    LeiosIndexProfileMain.main(
        new String[] {
          "--out-dir=" + out,
          "--ebs=4",
          "--votes-per-eb=3",
          "--tx-refs-per-eb=2",
          "--duplicates=2",
          "--query-samples=4"
        });

    Properties summary = loadProperties(out.resolve("summary.properties"));
    assertEquals("4", summary.getProperty("ebs"));
    assertEquals("3", summary.getProperty("votes_per_eb"));
    assertEquals("2", summary.getProperty("tx_refs_per_eb"));
    assertEquals("2", summary.getProperty("duplicate_factor"));
    assertEquals("4", summary.getProperty("query_samples"));
    assertEquals("4", summary.getProperty("actual_eb_count"));
    assertEquals("12", summary.getProperty("actual_vote_count"));
    assertEquals("8", summary.getProperty("actual_tx_ref_count"));
    assertEquals("4", summary.getProperty("actual_decode_rate_count"));
    assertEquals("0", summary.getProperty("errors"));

    List<String> samples = Files.readAllLines(out.resolve("operation-samples.tsv"));
    assertEquals("operation\tphase\tsample_index\tduration_nanos", samples.getFirst());
    assertEquals(54, samples.size(), "header + 32 inserts + 20 queries + reopen");

    List<String> operationSummary = Files.readAllLines(out.resolve("operation-summary.tsv"));
    assertEquals(
        "operation\tsamples\tp50_nanos\tp95_nanos\tmin_nanos\tmax_nanos",
        operationSummary.getFirst());
    assertEquals(11, operationSummary.size(), "header + ten measured operations");
    assertTrue(Files.readString(out.resolve("README.md")).startsWith("# Leios Index Profile\n\n"));
  }

  @Test
  void rejectsMalformedNonPositiveAndUnrepresentativeArguments(@TempDir Path dir) {
    assertThrows(
        IllegalArgumentException.class, () -> LeiosIndexProfileMain.main(new String[] {"ebs=4"}));
    assertThrows(
        IllegalArgumentException.class, () -> LeiosIndexProfileMain.main(new String[] {"--ebs=0"}));
    assertThrows(
        IllegalStateException.class,
        () ->
            LeiosIndexProfileMain.main(
                new String[] {
                  "--out-dir=" + dir.resolve("unrepresentative"), "--ebs=8", "--query-samples=3"
                }));
  }

  private static Properties loadProperties(Path path) throws IOException {
    Properties properties = new Properties();
    try (Reader reader = Files.newBufferedReader(path)) {
      properties.load(reader);
    }
    return properties;
  }
}
