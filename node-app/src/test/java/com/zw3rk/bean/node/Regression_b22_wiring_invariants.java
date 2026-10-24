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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * NDC-B22 wiring invariants behind the fail-closed forge.
 *
 * <p>(1) The slot-to-epoch schedules a producer wires never return a negative epoch for a
 * non-negative slot, so the forge's "map wired but no epoch" fail-closed branch cannot fire on a
 * real schedule (it is for a future schedule or a test map). (2) The legacy unguarded {@code
 * StatefulValidationWiring.armLedgerStateSources} (seven arguments) and {@code
 * wireLedgerStateIntoMempool} (three arguments) overloads are not called from production source:
 * the node boots through the guarded eight-argument {@code armLedgerStateSources} only.
 */
final class Regression_b22_wiring_invariants {

  @Test
  void everyProducerScheduleIsNonNegativeForANonNegativeSlot() {
    List<EpochSchedule> schedules =
        List.of(
            EpochSchedule.forNetwork("mainnet"),
            EpochSchedule.forNetwork("preprod"),
            EpochSchedule.forNetwork("preview"),
            EpochSchedule.forNetwork("leios"),
            EpochSchedule.fromGenesis(1L),
            EpochSchedule.fromGenesis(86_400L));
    long[] slots = {0L, 1L, 86_399L, 86_400L, 4_492_799L, 4_492_800L, 125_082_980L, Long.MAX_VALUE};
    for (EpochSchedule schedule : schedules) {
      for (long slot : slots) {
        assertTrue(schedule.epochOf(slot) >= 0, schedule + " slot " + slot);
      }
    }
    assertEquals(0L, EpochSchedule.forNetwork("preview").epochOf(0L));
  }

  @Test
  void productionSourceCallsOnlyTheGuardedOverloads() throws IOException {
    Path main = Path.of("src/main/java");
    assertTrue(
        Files.isDirectory(main), "the test runs in the node-app module: " + main.toAbsolutePath());
    Pattern call = Pattern.compile("(armLedgerStateSources|wireLedgerStateIntoMempool)\\s*\\(");
    int guardedArmCalls = 0;
    try (Stream<Path> files = Files.walk(main)) {
      for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
        String source = Files.readString(file);
        String name = file.getFileName().toString();
        if (name.equals("StatefulValidationWiring.java")) {
          continue; // the overloads delegate to each other; checked below
        }
        Matcher m = call.matcher(source);
        while (m.find()) {
          String callee = m.group(1);
          String args = arguments(source, m.end());
          int arity = args.isBlank() ? 0 : topLevelCommas(args) + 1;
          if (callee.equals("armLedgerStateSources") && (arity == 8 || arity == 9)) {
            // 8: the slot-to-epoch guarded overload (NDC-B22); 9: the same plus the NDC-4
            // committee seam, which likewise carries the epoch schedule.
            guardedArmCalls++;
          } else if (isJavadocOrComment(source, m.start())) {
            continue;
          } else {
            throw new AssertionError(
                name
                    + " calls "
                    + callee
                    + " with "
                    + arity
                    + " arguments: production must use the"
                    + " guarded armLedgerStateSources overloads (NDC-B22)");
          }
        }
      }
    }
    assertEquals(1, guardedArmCalls, "LedgerStage arms the sources through the guarded overload");
  }

  /** The text between the parenthesis opened just before {@code from} and its match. */
  private static String arguments(String source, int from) {
    int depth = 1;
    int i = from;
    while (i < source.length() && depth > 0) {
      char c = source.charAt(i++);
      if (c == '(') {
        depth++;
      } else if (c == ')') {
        depth--;
      }
    }
    return source.substring(from, i - 1).replaceAll("//[^\n]*", "");
  }

  private static int topLevelCommas(String args) {
    int depth = 0;
    int commas = 0;
    for (char c : args.toCharArray()) {
      if (c == '(' || c == '{' || c == '<') {
        depth++;
      } else if (c == ')' || c == '}' || c == '>') {
        depth--;
      } else if (c == ',' && depth == 0) {
        commas++;
      }
    }
    return commas;
  }

  private static boolean isJavadocOrComment(String source, int at) {
    int lineStart = source.lastIndexOf('\n', at) + 1;
    String prefix = source.substring(lineStart, at).stripLeading();
    return prefix.startsWith("*")
        || prefix.startsWith("//")
        || prefix.contains("{@code")
        || prefix.contains("{@link");
  }
}
