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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Drift guard of {@link CatchUpParityComposition}: it calls the boot stages that {@code
 * FullNodeMain.run} calls, in the same order, and stops where the blocking follow starts. If the
 * node adds, drops or reorders a stage, the parity harness would drive a composition the node no
 * longer builds; this test fails first.
 */
final class Regression_fs_w3_parity_composition {

  private static final Pattern STAGE_CALL =
      Pattern.compile("\\b([A-Z][A-Za-z]+Stage)\\.([a-z][A-Za-z]*)\\(");

  private static Path source(String name) {
    Path rel = Path.of("src/main/java/com/zw3rk/bean/node/" + name);
    return Files.exists(rel) ? rel : Path.of("node-app").resolve(rel);
  }

  /** The stage calls of {@code method}'s body, in source order, without comments. */
  private static List<String> stageCalls(String file, String methodStart, String methodEnd)
      throws IOException {
    String text = Files.readString(source(file));
    int from = text.indexOf(methodStart);
    int to = text.indexOf(methodEnd, from);
    assertFalse(from < 0 || to < 0, "method not found in " + file);
    String body =
        text.substring(from, to).replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\n]*", "");
    List<String> calls = new ArrayList<>();
    Matcher m = STAGE_CALL.matcher(body);
    while (m.find()) {
      calls.add(m.group(1) + "." + m.group(2));
    }
    return calls;
  }

  @Test
  void theHarnessCallsTheStagesInTheOrderTheNodeDoes() throws IOException {
    List<String> node =
        stageCalls(
            "FullNodeMain.java",
            "static void run(String[] args, BootHooks hooks)",
            "/** Work run on {@code main}");
    List<String> harness =
        stageCalls(
            "CatchUpParityComposition.java",
            "public static CatchUpParityComposition boot(",
            "// ── the handles");
    List<String> expected = new ArrayList<>(node);
    assertEquals(
        "FollowStage.follow", expected.remove(expected.size() - 1), "the node ends in the follow");
    assertEquals(expected, harness);
  }
}
