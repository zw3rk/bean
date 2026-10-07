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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Fast sync plan W1: the boot prints the pipeline depth in force (plan section 7, "Depth"). */
class NodeConfigPipelineDepthBannerTest {

  /** BeanLoggerFinder routes System.Logger to stdout (INFO) and stderr, so read the streams. */
  private static List<String> parseAndCapture(String... args) {
    PrintStream oldOut = System.out;
    PrintStream oldErr = System.err;
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    PrintStream capture = new PrintStream(buf, true, StandardCharsets.UTF_8);
    System.setOut(capture);
    System.setErr(capture);
    try {
      NodeConfig.parse(args);
    } finally {
      System.setOut(oldOut);
      System.setErr(oldErr);
    }
    return List.of(buf.toString(StandardCharsets.UTF_8).split("\n"));
  }

  @Test
  void defaultBootPrintsDepthSixteen() {
    List<String> lines = parseAndCapture("--network", "preview");
    assertTrue(
        lines.stream().anyMatch(l -> l != null && l.contains("follow pipeline depth: 16")),
        "banner names the default depth, got " + lines);
  }

  @Test
  void backupDepthIsNamedAsTheBackup() {
    List<String> lines = parseAndCapture("--follow-pipeline-depth", "1");
    assertTrue(
        lines.stream()
            .anyMatch(
                l -> l != null && l.contains("follow pipeline depth: 1") && l.contains("backup")),
        "banner names depth 1 as the synchronous backup, got " + lines);
  }
}
