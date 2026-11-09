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
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.ndc.FixtureRunner.Observed;
import com.zw3rk.bean.ledger.conway.ndc.FixtureRunner.Outcome;
import com.zw3rk.bean.ledger.conway.ndc.PredicateMapping.Named;
import com.zw3rk.bean.testkit.ledgerrules.FixtureLoader;
import com.zw3rk.bean.testkit.ledgerrules.FixtureRoot;
import com.zw3rk.bean.testkit.ledgerrules.Json;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture;
import com.zw3rk.bean.testkit.ledgerrules.LedgerRulesReport;
import com.zw3rk.bean.testkit.ledgerrules.LedgerRulesReport.Row;
import com.zw3rk.bean.testkit.ledgerrules.Ratchet;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * NDC-10: runs every pinned pragma ledger-rules fixture through bean's production code ({@link
 * FixtureRunner}), names what bean did in the fixtures' vocabulary ({@link PredicateMapping}),
 * writes the pragma report and its details, and applies the exact-equality ratchet. Excluded from
 * {@code test}; run by {@code :ledger-conway:ndcLedgerReport} ({@code make ndc-ledger}).
 *
 * <p>Outputs. The report goes to {@code <ndc.reportDir>/ledger-rules.json}. The details (the
 * expectation, bean's message, path and structured variant for every fixture) go to {@code
 * <ndc.reportDir>/../ndc-details/ledger-rules.json}; they name fixture titles from the pinned
 * corpus, so they stay under {@code build/} and are never committed.
 *
 * <p>Ratchet. {@code <ndc.conformance>/ledger-rules.ratchet.json} maps every fixture id to what
 * bean did. A normal run fails on any difference, in either direction, and names the ids. {@code
 * -Dndc.ledger.writeBaseline=true} ({@code make ndc-ledger-baseline}) rewrites the file from this
 * run instead. A rewrite belongs in a triage commit that says why each changed id changed.
 */
@Tag("ndc")
@Tag("ndc-ledger")
final class NdcLedgerRulesReportTest {

  private static final int FIXTURES = 368;
  private static final String RATCHET_FILE = "ledger-rules.ratchet.json";
  private static final String BASELINE_PROPERTY = "ndc.ledger.writeBaseline";

  /** Where each route came from, as written into the report's {@code implementation.routing}. */
  private static final String ROUTING =
      "is_valid=true: Mempool.admit (production admission); is_valid=false:"
          + " LedgerValidator.applyBlockTransaction; a transaction that does not decode:"
          + " Mempool.admit's malformed-transaction verdict";

  @Test
  void ledgerRulesReport() throws IOException {
    // A report left by an earlier run must never stand in for this run's (a failed run, or a
    // build host's copy, would otherwise look like a fresh report to the driver).
    Path reportDir =
        Path.of(System.getProperty("ndc.reportDir", "build/reports/ndc")).toAbsolutePath();
    Files.deleteIfExists(reportDir.resolve(LedgerRulesReport.SCENARIO + ".json"));

    Path root = FixtureRoot.fromSystemProperties();
    List<LedgerFixture> fixtures = FixtureLoader.loadAll(root);
    assertEquals(FIXTURES, fixtures.size());

    List<Observed> observed = new ArrayList<>();
    for (LedgerFixture fx : fixtures) {
      observed.add(FixtureRunner.run(fx));
    }

    // A builder error is a tooling bug to fix, never a bean result. An UNSUPPORTED fixture is a
    // refusal (a parameter bean does not apply, see ParamPolicy): it is a non-pass row named
    // bean:Unsupported and the ratchet pins it, so none can appear or vanish unseen.
    List<String> tooling = new ArrayList<>();
    for (int i = 0; i < fixtures.size(); i++) {
      if (observed.get(i).outcome() == Outcome.BUILDER_ERROR) {
        tooling.add(fixtures.get(i).id() + ": " + observed.get(i).message());
      }
    }
    assertTrue(tooling.isEmpty(), "adapter errors building these fixtures: " + tooling);

    List<Row> rows = new ArrayList<>();
    Map<String, String> ratchet = new TreeMap<>();
    Map<String, List<String>> carriers = new TreeMap<>();
    Map<String, List<String>> affected = new TreeMap<>();
    for (int i = 0; i < fixtures.size(); i++) {
      LedgerFixture fx = fixtures.get(i);
      Observed o = observed.get(i);
      List<Cert> certs = certificatesOf(fx);
      Named named = PredicateMapping.name(o, facts(fx, certs));
      List<String> notApplied = new ArrayList<>();
      List<String> notAppliedAffecting = new ArrayList<>();
      for (ParamPolicy.Entry e : unapplied(fx)) {
        notApplied.add(e.key());
        carriers.computeIfAbsent(e.key(), k -> new ArrayList<>()).add(fx.id());
        if (ParamPolicy.affects(e, fx, certs)) {
          notAppliedAffecting.add(e.key());
          affected.computeIfAbsent(e.key(), k -> new ArrayList<>()).add(fx.id());
        }
      }
      Map<String, Object> detail = detail(fx, o, named);
      detail.put("params_not_applied", notApplied);
      detail.put("params_not_applied_affecting", notAppliedAffecting);
      boolean matched = PredicateMapping.matches(fx.expected(), o.outcome(), o, facts(fx, certs));
      String reported =
          matched && fx.expected() instanceof LedgerFixture.Fail f ? f.predicate() : named.name();
      rows.add(new Row(fx.id(), matched, reported, detail));
      ratchet.put(fx.id(), named.full());
    }

    LedgerRulesReport.Written w =
        LedgerRulesReport.write(
            reportDir,
            Instant.now(),
            datasetCommit(),
            corpus(root),
            implementation(carriers, affected),
            Map.of("elapsed_ms_total", observed.stream().mapToLong(Observed::elapsedMs).sum()),
            rows);
    System.out.println(
        "ndc-ledger: passed "
            + w.passed()
            + " of "
            + w.total()
            + " (failed "
            + w.failed()
            + "); report "
            + w.report()
            + ", details "
            + w.details());
    System.out.println("ndc-ledger: path/outcome counts " + counts(observed));

    String problem = applyRatchet(ratchet);
    if (problem != null) {
      // No report survives a ratchet failure: the details stay for diagnosis. The message goes to
      // stdout as well, because Gradle's console shows only the exception class of a failed test.
      Files.deleteIfExists(w.report());
      System.out.println("ndc-ledger: " + problem);
      fail(problem);
    }
  }

  /** What the mapping may read: the transaction's certificates and the initial accounts. */
  private static PredicateMapping.Facts facts(LedgerFixture fx, List<Cert> certs) {
    Set<Credential> registered = new HashSet<>();
    for (LedgerFixture.Account a : fx.initialState().accounts()) {
      registered.add(InitialLedgerState.credential(a.credentialCbor()));
    }
    return new PredicateMapping.Facts(certs, registered);
  }

  /** The unapplied parameters this fixture carries; empty when the adapter refuses the fixture. */
  private static List<ParamPolicy.Entry> unapplied(LedgerFixture fx) {
    try {
      return ParamPolicy.requireSupported(fx);
    } catch (FixtureStateBuilder.UnsupportedFixture refused) {
      return List.of();
    }
  }

  /** The transaction's own certificates, empty when it does not decode. */
  private static List<Cert> certificatesOf(LedgerFixture fx) {
    try {
      return ConwayTx.decodeConwayTransaction(fx.transaction()).body().certificates().certs();
    } catch (RuntimeException undecodable) {
      return List.of();
    }
  }

  // ---- ratchet --------------------------------------------------------------------------------

  /** Rewrites the ratchet (baseline mode) or compares with it; returns the problem, or null. */
  private static String applyRatchet(Map<String, String> observed) {
    String conformance = System.getProperty("ndc.conformance");
    if (conformance == null || conformance.isBlank()) {
      return "system property ndc.conformance is not set; run through the Gradle ndc task";
    }
    Path file = Path.of(conformance).resolve(RATCHET_FILE);
    if (Boolean.getBoolean(BASELINE_PROPERTY)) {
      Ratchet.write(file, observed);
      System.out.println("ndc-ledger: ratchet rewritten (" + observed.size() + " ids) at " + file);
      return null;
    }
    if (!Files.isRegularFile(file)) {
      return "the ledger-rules ratchet "
          + file
          + " does not exist; create it with `make ndc-ledger-baseline`";
    }
    List<String> diff = Ratchet.diff(Ratchet.read(file), observed);
    if (!diff.isEmpty()) {
      return diff.size()
          + " fixture(s) differ from the ratchet "
          + file
          + " (review each, then `make ndc-ledger-baseline` in a triage commit):\n  "
          + String.join("\n  ", diff);
    }
    System.out.println("ndc-ledger: ratchet equal (" + observed.size() + " ids)");
    return null;
  }

  // ---- report content -------------------------------------------------------------------------

  /** {@code pragma-org/node-diversity-conformance@<pin> ledger-rules v<scenario version>}. */
  private static String corpus(Path fixtureRoot) throws IOException {
    String pins = Files.readString(confDir().resolve("pins.env"), StandardCharsets.UTF_8);
    String pin = null;
    for (String line : pins.split("\n")) {
      if (line.startsWith("PRAGMA_PIN=")) {
        pin = line.substring("PRAGMA_PIN=".length()).trim();
      }
    }
    if (pin == null || pin.length() < 8) {
      fail("PRAGMA_PIN is missing from conformance/ndc/pins.env");
    }
    Path scenario = fixtureRoot.getParent().resolve("scenario.json");
    Object parsed = Json.parse(Files.readString(scenario, StandardCharsets.UTF_8));
    Object version = ((Map<?, ?>) parsed).get("version");
    return "pragma-org/node-diversity-conformance@"
        + pin.substring(0, 8)
        + " ledger-rules v"
        + version;
  }

  private static Path confDir() {
    return Path.of(System.getProperty("ndc.conformance"));
  }

  /**
   * The Amaru commit that last changed the scenario corpus, recorded as {@code dataset_commit}
   * (the suite marks a report without it Outdated). From {@code -Dndc.ledger.datasetCommit}, else
   * {@code AMARU_SCENARIOS_PIN} in {@code conformance/ndc/pins.env}.
   */
  private static String datasetCommit() throws IOException {
    String override = System.getProperty("ndc.ledger.datasetCommit", "").trim();
    if (override.matches("[0-9a-f]{40}")) {
      return override;
    }
    if (!override.isEmpty()) {
      fail("ndc.ledger.datasetCommit must be 40 hex, got: " + override);
    }
    String pins = Files.readString(confDir().resolve("pins.env"), StandardCharsets.UTF_8);
    for (String line : pins.split("\n")) {
      if (line.startsWith("AMARU_SCENARIOS_PIN=")) {
        String pin = line.substring("AMARU_SCENARIOS_PIN=".length()).trim();
        if (pin.matches("[0-9a-f]{40}")) {
          return pin;
        }
        fail("AMARU_SCENARIOS_PIN in conformance/ndc/pins.env must be 40 hex, got: " + pin);
      }
    }
    fail("AMARU_SCENARIOS_PIN is missing from conformance/ndc/pins.env");
    throw new IllegalStateException("unreachable");
  }

  private static Map<String, Object> implementation(
      Map<String, List<String>> carriers, Map<String, List<String>> affected) {
    Map<String, Object> posture = new LinkedHashMap<>();
    posture.put(
        "admission", "Mempool.admit with production defaults; no enforcement flag is changed");
    posture.put(
        "block",
        "LedgerValidator.applyBlockTransaction with the production enforcing posture"
            + " (scriptPlanEnforce on, as BlockValidator); monitor-only rules stay count-only");
    posture.put(
        "result",
        "pass = expectation met; otherwise the observed predicate name (Accepted for a fail"
            + " fixture that bean accepted); bean:<Variant> and bean:text name no predicate");
    posture.put("parameters_not_applied", parametersNotApplied(carriers, affected));
    Map<String, Object> props = new TreeMap<>();
    for (String name : System.getProperties().stringPropertyNames()) {
      if (name.startsWith("cardano.bean.")) {
        props.put(name, System.getProperty(name));
      }
    }
    posture.put("jvm_properties", props);
    Map<String, Object> impl = new LinkedHashMap<>();
    impl.put("name", "cardano-bean");
    impl.put("language", "Java");
    impl.put("routing", ROUTING);
    impl.put("posture", posture);
    return impl;
  }

  /**
   * Every parameter bean does not apply (ParamPolicy.TABLE), with its reason, the NDC item for the
   * rule it would feed, how many fixtures carry the preset value and which of them it affects.
   */
  private static List<Object> parametersNotApplied(
      Map<String, List<String>> carriers, Map<String, List<String>> affected) {
    List<Object> out = new ArrayList<>();
    for (ParamPolicy.Entry e : ParamPolicy.TABLE.values()) {
      if (e.kind() == ParamPolicy.Kind.APPLIED) {
        continue;
      }
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("key", e.key());
      m.put(
          "how", e.kind() == ParamPolicy.Kind.ZERO_ONLY ? "only the value 0 is run" : "tolerated");
      m.put("reason", e.reason());
      m.put("gap", e.gap());
      m.put("fixtures_carrying", carriers.getOrDefault(e.key(), List.of()).size());
      m.put("fixtures_affected", affected.getOrDefault(e.key(), List.of()));
      out.add(m);
    }
    return out;
  }

  private static Map<String, Object> detail(LedgerFixture fx, Observed o, Named named) {
    Map<String, Object> d = new LinkedHashMap<>();
    d.put("category", fx.category());
    d.put("title", fx.title());
    d.put("expected", expected(fx.expected()));
    d.put("observed", named.full());
    d.put("path", o.path() == null ? null : o.path().name().toLowerCase());
    d.put("is_valid", o.isValid());
    d.put("outcome", o.outcome().name().toLowerCase());
    d.put("message", o.message());
    d.put("structured", o.structured());
    d.put("structured_detail", o.structuredDetail());
    d.put("exception_class", o.exceptionClass());
    d.put("enforced_cause", o.enforcedCause());
    d.put("monitored", o.monitored());
    d.put("unwired", o.unwired());
    d.put("elapsed_ms", o.elapsedMs());
    return d;
  }

  private static Map<String, Object> expected(LedgerFixture.Expected e) {
    Map<String, Object> m = new LinkedHashMap<>();
    if (e instanceof LedgerFixture.Pass) {
      m.put("kind", "pass");
    } else if (e instanceof LedgerFixture.DecodingFailure) {
      m.put("kind", "decoding_failure");
    } else {
      LedgerFixture.Fail f = (LedgerFixture.Fail) e;
      m.put("kind", "fail");
      m.put("predicate", f.predicate());
      m.put("description", f.description());
    }
    return m;
  }

  private static Map<String, Integer> counts(List<Observed> observed) {
    Map<String, Integer> counts = new TreeMap<>();
    for (Observed o : observed) {
      counts.merge(o.path() + "/" + o.outcome(), 1, Integer::sum);
    }
    return counts;
  }
}
