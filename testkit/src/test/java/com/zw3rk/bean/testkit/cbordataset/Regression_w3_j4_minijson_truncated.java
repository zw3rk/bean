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

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** AD177: a truncated report is a CorpusException, not a raw StringIndexOutOfBounds. */
final class Regression_w3_j4_minijson_truncated {

  private static final Path REPORT = Path.of("report.json");

  // AD177 (+): well-formed nested documents still parse.
  @Test
  void wellFormedDocumentsParse() {
    assertEquals(Map.of("a", List.of(1L, 2L)), MiniJson.parse("{\"a\": [1, 2]}"));
    assertEquals(Map.of(), MiniJson.parse("{}"));
    assertEquals(List.of(), MiniJson.parse("[ ]"));
  }

  // AD177 (-): every truncation point is a diagnosed parse error.
  @Test
  void truncatedDocumentsAreParseErrors() {
    for (String s : new String[] {"{", "[", "{\"a\":1", "{\"a\":1 ", "[1", "[1,", "{ "}) {
      assertThrows(IllegalArgumentException.class, () -> MiniJson.parse(s), s);
    }
  }

  // AD177 (regression): through Corpus.parseReference the failure is the documented exception.
  @Test
  void corpusReportsTruncationAsCorpusException() {
    assertThrows(
        CorpusException.class, () -> Corpus.parseReference("{", "conway", "10.0", REPORT));
  }
}
