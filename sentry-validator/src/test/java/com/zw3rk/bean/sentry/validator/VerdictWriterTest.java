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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.sentry.validator.DryRunValidator.Result;
import com.zw3rk.bean.sentry.validator.DryRunValidator.Verdict;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The tx_validation_result feed (#88): a verdict serializes to a single JSONEachRow line whose keys
 * match the ClickHouse columns, the validator-only columns (validation_mode='dryrun',
 * validator_node_id) are filled, the schema promises phase one plus scripts and the exact stable
 * reject-class domain, numbers are unquoted, and a free-text reject_reason is JSON-escaped so it
 * never breaks the line.
 */
final class VerdictWriterTest {

  @Test
  void schemaAndSerializationDeclareTheExactScriptValidationContract() throws Exception {
    String schema =
        Files.readString(
            repositoryRoot().resolve("config").resolve("sentry-clickhouse").resolve("schema.sql"));
    String contract = normalizeSqlLineComments(schema);
    assertTrue(
        contract.contains(
            "validation_mode='dryrun' selects LedgerDryRun PHASE_ONE_AND_SCRIPTS: modelled Conway"
                + " phase-1 plus modelled Plutus script evaluation; 'accept' means both selected"
                + " stages accepted."),
        "schema must describe the implemented provider validation mode");
    assertTrue(
        contract.contains(
            "reject_class exact domain: '' | 'unresolved_input' | 'genuine' |"
                + " 'malformed_transaction' | 'internal_error'."),
        "schema must carry the complete stable reject-class domain");
    assertTrue(
        contract.contains(
            "Only 'genuine' is page-worthy; malformed/internal failures are never genuine."),
        "schema must preserve the paging invariant");
    assertFalse(contract.contains("Phase-2 (Plutus) validity is deferred"), schema);
    assertFalse(contract.contains("phase-2-deferred"), schema);

    assertExactJson(DryRunValidator.Result.ACCEPT, "", DryRunValidator.REJECT_NONE);
    assertExactJson(
        DryRunValidator.Result.REJECT, "reason", DryRunValidator.REJECT_UNRESOLVED_INPUT);
    assertExactJson(DryRunValidator.Result.REJECT, "reason", DryRunValidator.REJECT_GENUINE);
    assertExactJson(
        DryRunValidator.Result.REJECT, "reason", DryRunValidator.REJECT_MALFORMED_TRANSACTION);
    assertExactJson(DryRunValidator.Result.REJECT, "reason", DryRunValidator.REJECT_INTERNAL_ERROR);
  }

  private static String normalizeSqlLineComments(String sql) {
    return sql.replaceAll("(?m)^\\s*--\\s?", " ").replaceAll("\\s+", " ").trim();
  }

  private static Path repositoryRoot() {
    Path current = Path.of("").toAbsolutePath();
    while (current != null && !Files.isDirectory(current.resolve("config/sentry-clickhouse"))) {
      current = current.getParent();
    }
    if (current == null) {
      throw new IllegalStateException("cannot locate repository root");
    }
    return current;
  }

  @Test
  void acceptVerdictMapsToTheTableColumns() {
    Verdict v =
        new Verdict(
            "preview",
            "abcd",
            "ff00",
            42,
            "pph",
            Result.ACCEPT,
            "",
            true,
            DryRunValidator.REJECT_NONE);
    String json = VerdictWriter.toJson(v, "node-1");
    assertTrue(json.contains("\"network\":\"preview\""), json);
    assertTrue(json.contains("\"tx_id\":\"abcd\""), json);
    assertTrue(json.contains("\"validator_node_id\":\"node-1\""), json);
    assertTrue(json.contains("\"tip_hash\":\"ff00\""), json);
    assertTrue(json.contains("\"tip_slot\":42"), "tip_slot is an unquoted number: " + json);
    assertTrue(json.contains("\"validation_mode\":\"dryrun\""), json);
    assertTrue(json.contains("\"protocol_params_hash\":\"pph\""), json);
    assertTrue(json.contains("\"result\":\"accept\""), json);
    assertTrue(json.contains("\"reject_reason\":\"\""), json);
    assertTrue(json.contains("\"settled\":1"), "settled is an unquoted 0/1: " + json);
    assertTrue(json.contains("\"reject_class\":\"\""), json);
  }

  @Test
  void genuineRejectSerializesItsClass() {
    Verdict v =
        new Verdict(
            "preview",
            "abcd",
            "ff00",
            42,
            "pph",
            Result.REJECT,
            "x",
            false,
            DryRunValidator.REJECT_GENUINE);
    String json = VerdictWriter.toJson(v, "n");
    assertTrue(json.contains("\"settled\":0"), json);
    assertTrue(json.contains("\"reject_class\":\"genuine\""), json);
  }

  @Test
  void internalAndMalformedRejectsKeepTheirNonGenuineClasses() {
    Verdict internal =
        new Verdict(
            "preview",
            "abcd",
            "ff00",
            42,
            "pph",
            Result.REJECT,
            "resolver offline",
            true,
            DryRunValidator.REJECT_INTERNAL_ERROR);
    String internalJson = VerdictWriter.toJson(internal, "n");
    assertTrue(internalJson.contains("\"reject_class\":\"internal_error\""), internalJson);
    assertFalse(
        internalJson.contains("\"reject_class\":\"genuine\""),
        "a settled internal failure must not trigger genuine-reject alerting");

    Verdict malformed =
        new Verdict(
            "preview",
            "ef01",
            "ff00",
            42,
            "pph",
            Result.REJECT,
            "bad envelope",
            false,
            DryRunValidator.REJECT_MALFORMED_TRANSACTION);
    assertTrue(
        VerdictWriter.toJson(malformed, "n")
            .contains("\"reject_class\":\"malformed_transaction\""));
  }

  @Test
  void rejectReasonIsJsonEscapedAndStaysOnOneLine(@TempDir Path dir) throws Exception {
    Path out = dir.resolve("tx_validation_result.jsonl");
    VerdictWriter w = new VerdictWriter(out, "node-1");
    // A reject reason with a quote, newline and tab — must not break the JSONL line.
    Verdict v =
        new Verdict(
            "mainnet",
            "dead",
            "beef",
            7,
            "h",
            Result.REJECT,
            "input not found: \"x\"\nslot\t9",
            true,
            DryRunValidator.REJECT_UNRESOLVED_INPUT);
    w.write(v);

    List<String> lines = Files.readAllLines(out);
    assertEquals(1, lines.size(), "an escaped reason must not split into multiple lines");
    String line = lines.get(0);
    assertTrue(line.contains("\"result\":\"reject\""), line);
    assertTrue(line.contains("\\\"x\\\""), "the embedded quotes are escaped: " + line);
    assertTrue(line.contains("\\n") && line.contains("\\t"), "newline/tab escaped: " + line);
  }

  @Test
  void appendsOneLinePerVerdict(@TempDir Path dir) throws Exception {
    Path out = dir.resolve("tx_validation_result.jsonl");
    VerdictWriter w = new VerdictWriter(out, "n");
    w.write(
        new Verdict(
            "preview", "a", "t", 1, "p", Result.ACCEPT, "", true, DryRunValidator.REJECT_NONE));
    w.write(
        new Verdict(
            "preview",
            "b",
            "t",
            1,
            "p",
            Result.REJECT,
            "bad",
            false,
            DryRunValidator.REJECT_GENUINE));
    assertEquals(2, Files.readAllLines(out).size());
  }

  private static void assertExactJson(Result result, String reason, String rejectClass) {
    Verdict verdict =
        new Verdict("preview", "tx", "tip", 42, "pph", result, reason, true, rejectClass);
    assertEquals(
        "{\"network\":\"preview\",\"tx_id\":\"tx\",\"validator_node_id\":\"node\","
            + "\"tip_hash\":\"tip\",\"tip_slot\":42,\"validation_mode\":\"dryrun\","
            + "\"protocol_params_hash\":\"pph\",\"result\":\""
            + (result == Result.ACCEPT ? "accept" : "reject")
            + "\",\"reject_reason\":\""
            + reason
            + "\",\"settled\":1,\"reject_class\":\""
            + rejectClass
            + "\"}",
        VerdictWriter.toJson(verdict, "node"));
  }
}
