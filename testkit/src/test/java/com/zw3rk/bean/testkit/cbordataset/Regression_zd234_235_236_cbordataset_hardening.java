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
package com.zw3rk.bean.testkit.cbordataset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD234: a malformed reference report surfaced as a bare NPE or ClassCastException instead of a
 * {@link CorpusException}. ZD235: {@code MiniJson} accepted RFC 8259-invalid escapes and numbers.
 * ZD236: {@code Ratchet.writeBaseline} deleted the acknowledged files before writing their
 * replacements, so a mid-rewrite failure destroyed triaged entries.
 */
final class Regression_zd234_235_236_cbordataset_hardening {

  // ── ZD234 ─────────────────────────────────────────────────────────────────────────────────────

  private static final Path REPORT = Path.of("haskell-latest.json");
  private static final String PIN = "0123456789abcdef";

  @Test
  void aWellFormedReportParses() {
    Corpus.Reference ref =
        Corpus.parseReference(
            "{\"protocol_version\":\"10.0\",\"corpus\":\"c\",\"rules\":{\"a\":{}}}",
            "conway",
            PIN,
            REPORT);
    assertEquals(List.of("a"), List.copyOf(ref.rules().keySet()));
    assertEquals("c", ref.context().corpus());
  }

  @Test
  void aReportWithoutRulesIsACorpusException() {
    assertThrows(
        CorpusException.class,
        () -> Corpus.parseReference("{\"protocol_version\":\"10.0\"}", "conway", PIN, REPORT));
    assertThrows(
        CorpusException.class, () -> Corpus.parseReference("[]", "conway", PIN, REPORT));
    assertThrows(
        CorpusException.class,
        () -> Corpus.parseReference("{\"rules\":[]}", "conway", PIN, REPORT));
    assertThrows(
        CorpusException.class,
        () -> Corpus.parseReference("{\"rules\":{},\"corpus\":7}", "conway", PIN, REPORT));
  }

  // ── ZD235 ─────────────────────────────────────────────────────────────────────────────────────

  @Test
  void validEscapesAndIntegersParse() {
    assertEquals("A\n/\"\\", MiniJson.parse("\"\\u0041\\n\\/\\\"\\\\\""));
    assertEquals(List.of(1L, -2L, 0L), MiniJson.parse("[1,-2,0]"));
  }

  @Test
  void invalidEscapesAndNumbersAreRefused() {
    for (String bad :
        new String[] {
          "\"\\u+123\"", // a sign is not a hex digit
          "\"\\u12\"", // truncated
          "\"\\x\"", // unknown escape
          "\"abc", // unterminated
          "\"a\nb\"", // raw control character
          "01", // leading zero
          "+1",
          "-",
          "1.5",
          "1e3"
        }) {
      assertThrows(IllegalArgumentException.class, () -> MiniJson.parse(bad), bad);
    }
  }

  // ── ZD236 ─────────────────────────────────────────────────────────────────────────────────────

  private static EraResult resultWith(String... rules) {
    EraResult result = new EraResult(new EraContext("conway", "10.0", "c", PIN));
    for (String rule : rules) {
      RuleResult rr = new RuleResult(RuleMapping.unmapped(rule, "test"));
      rr.divergences()
          .add(
              new Divergence(
                  "s-" + rule,
                  rule,
                  Divergence.Verdict.ACCEPT,
                  Outcome.REJECT,
                  "-",
                  "label",
                  "reason"));
      result.put(rule, rr);
    }
    return result;
  }

  private static void acknowledged(Path eraDir, String rule, String status) throws IOException {
    Files.createDirectories(eraDir);
    Files.writeString(
        eraDir.resolve(rule + ".txt"), "# header\ns-" + rule + "\tACCEPT\tREJECT\t-\t" + status + "\n");
  }

  @Test
  void aSuccessfulRewriteKeepsTriagedStatusesAndDropsStaleFiles(@TempDir Path dir)
      throws IOException {
    Path eraDir = dir.resolve("conway");
    acknowledged(eraDir, "r1", "BUG");
    acknowledged(eraDir, "stale", "ACCEPTED");
    Ratchet.writeBaseline(dir, resultWith("r1", "r2"));
    assertTrue(Files.readString(eraDir.resolve("r1.txt")).contains("\tBUG\n"));
    assertTrue(Files.readString(eraDir.resolve("r2.txt")).contains("\tUNTRIAGED\n"));
    assertTrue(Files.notExists(eraDir.resolve("stale.txt")));
    assertTrue(Files.notExists(eraDir.resolve("r1.txt.tmp")));
  }

  @Test
  void aFailureMidRewriteLeavesTheTriagedFilesIntact(@TempDir Path dir) throws IOException {
    Path eraDir = dir.resolve("conway");
    acknowledged(eraDir, "r1", "BUG");
    // r2's staging file cannot be created: a directory squats on its name.
    Files.createDirectories(eraDir.resolve("r2.txt.tmp"));
    assertThrows(
        java.io.UncheckedIOException.class,
        () -> Ratchet.writeBaseline(dir, resultWith("r1", "r2")));
    assertTrue(
        Files.readString(eraDir.resolve("r1.txt")).contains("\tBUG\n"),
        "the triaged entry must survive a failed rewrite");
  }
}
