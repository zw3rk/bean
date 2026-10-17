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
package com.zw3rk.bean.ledger.conway.ndc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ndc.FixtureRunner.Observed;
import com.zw3rk.bean.ledger.conway.ndc.FixtureRunner.Outcome;
import com.zw3rk.bean.testkit.ledgerrules.FixtureLoader;
import com.zw3rk.bean.testkit.ledgerrules.FixtureRoot;
import com.zw3rk.bean.testkit.ledgerrules.Json;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Runs every pinned pragma ledger-rules fixture through bean's production code ({@link
 * FixtureRunner}) and dumps the raw observed outcome of each. Excluded from {@code test}; run by
 * {@code :ledger-conway:ndcLedgerReport}. Stage 2 of NDC-10: the raw dump. The predicate mapping,
 * the report and the ratchet are stage 3.
 *
 * <p>The raw file is written to {@code -Dndc.ledger.raw=<file>} when given, else to {@code
 * <ndc.reportDir>/../ndc-details/ledger-raw.json}. It names fixture ids, titles and expected
 * predicates from the pinned corpus, so it stays in {@code build/} and is never committed.
 */
@Tag("ndc")
@Tag("ndc-ledger")
final class NdcLedgerRulesReportTest {

  private static final int FIXTURES = 277;

  @Test
  void everyFixtureProducesARawOutcome() throws IOException {
    Path root = FixtureRoot.fromSystemProperties();
    List<LedgerFixture> fixtures = FixtureLoader.loadAll(root);
    assertEquals(FIXTURES, fixtures.size());

    List<Observed> observed = new ArrayList<>();
    for (LedgerFixture fx : fixtures) {
      observed.add(FixtureRunner.run(fx));
    }

    Path out = rawFile();
    Files.createDirectories(out.getParent());
    Files.writeString(out, render(fixtures, observed), StandardCharsets.UTF_8);
    System.out.println("ndc-ledger stage 2: raw outcomes written to " + out);
    Map<String, Integer> counts = new TreeMap<>();
    for (Observed o : observed) {
      counts.merge(o.path() + "/" + o.outcome(), 1, Integer::sum);
    }
    System.out.println("ndc-ledger stage 2: path/outcome counts " + counts);

    // The adapter must represent every fixture; a gap is a tooling bug to fix, not a bean result.
    for (int i = 0; i < fixtures.size(); i++) {
      Outcome oc = observed.get(i).outcome();
      assertTrue(
          oc != Outcome.UNSUPPORTED && oc != Outcome.BUILDER_ERROR,
          fixtures.get(i).id() + ": " + oc + " " + observed.get(i).message());
    }
  }

  private static Path rawFile() {
    String explicit = System.getProperty("ndc.ledger.raw");
    if (explicit != null && !explicit.isBlank()) {
      return Path.of(explicit);
    }
    Path reportDir = Path.of(System.getProperty("ndc.reportDir", "build/reports/ndc"));
    return reportDir.resolveSibling("ndc-details").resolve("ledger-raw.json");
  }

  // ---- JSON ----------------------------------------------------------------------------------

  private static String render(List<LedgerFixture> fixtures, List<Observed> observed) {
    StringBuilder sb = new StringBuilder(1 << 20);
    sb.append("{\n  \"generated_at\": ").append(Json.quote(Instant.now().toString())).append(",\n");
    sb.append("  \"posture\": {");
    boolean first = true;
    for (String name : System.getProperties().stringPropertyNames()) {
      if (name.startsWith("cardano.bean.")) {
        sb.append(first ? "" : ", ")
            .append(Json.quote(name))
            .append(": ")
            .append(Json.quote(System.getProperty(name)));
        first = false;
      }
    }
    sb.append("},\n  \"fixtures\": [\n");
    for (int i = 0; i < fixtures.size(); i++) {
      LedgerFixture fx = fixtures.get(i);
      Observed o = observed.get(i);
      sb.append("    {");
      field(sb, "id", fx.id()).append(", ");
      field(sb, "category", fx.category()).append(", ");
      field(sb, "title", fx.title()).append(", ");
      sb.append("\"expected\": ").append(expected(fx.expected())).append(", ");
      field(sb, "path", o.path() == null ? null : o.path().name().toLowerCase()).append(", ");
      sb.append("\"is_valid\": ").append(o.isValid()).append(", ");
      field(sb, "outcome", o.outcome().name().toLowerCase()).append(", ");
      field(sb, "message", o.message()).append(", ");
      field(sb, "structured", o.structured()).append(", ");
      field(sb, "structured_detail", o.structuredDetail()).append(", ");
      field(sb, "exception_class", o.exceptionClass()).append(", ");
      field(sb, "enforced_cause", o.enforcedCause()).append(", ");
      sb.append("\"monitored\": {");
      boolean firstRule = true;
      for (Map.Entry<String, List<String>> e : o.monitored().entrySet()) {
        sb.append(firstRule ? "" : ", ").append(Json.quote(e.getKey())).append(": ");
        sb.append(stringList(e.getValue()));
        firstRule = false;
      }
      sb.append("}, \"unwired\": ").append(stringList(o.unwired())).append(", ");
      sb.append("\"elapsed_ms\": ").append(o.elapsedMs()).append("}");
      sb.append(i + 1 < fixtures.size() ? ",\n" : "\n");
    }
    sb.append("  ]\n}\n");
    return sb.toString();
  }

  private static StringBuilder field(StringBuilder sb, String key, String value) {
    sb.append(Json.quote(key)).append(": ").append(value == null ? "null" : Json.quote(value));
    return sb;
  }

  private static String stringList(List<String> values) {
    StringBuilder sb = new StringBuilder("[");
    for (int i = 0; i < values.size(); i++) {
      sb.append(i == 0 ? "" : ", ").append(Json.quote(values.get(i)));
    }
    return sb.append("]").toString();
  }

  private static String expected(LedgerFixture.Expected e) {
    if (e instanceof LedgerFixture.Pass) {
      return "{\"kind\": \"pass\"}";
    }
    if (e instanceof LedgerFixture.DecodingFailure) {
      return "{\"kind\": \"decoding_failure\"}";
    }
    LedgerFixture.Fail f = (LedgerFixture.Fail) e;
    return "{\"kind\": \"fail\", \"predicate\": "
        + Json.quote(f.predicate())
        + ", \"description\": "
        + (f.description() == null ? "null" : Json.quote(f.description()))
        + "}";
  }
}
