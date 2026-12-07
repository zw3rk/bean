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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Wave 3 batch J2: GenesisReplayMain usage errors and the L-SDH gate wiring. */
final class Regression_w3_j2_genesis_replay_main {

  @Test
  void ad70_danglingFlagAndBadNumberAreUsageExits() throws Exception {
    assertEquals(2, exit("--immutable"));
    assertEquals(2, exit("--network"));
    assertEquals(2, exit("--chunks", "abc"));
    assertEquals(2, exit("--bogus"));
    assertEquals(2, exit()); // (+) the plain missing-input usage exit is unchanged
  }

  @Test
  void ad71_lsdhMismatchesFailTheRunButAreNotDangerous() {
    // (-) mismatches alone fail the run (no weakening) ...
    assertTrue(GenesisReplayMain.runFailed(0, 0, 1, 0, Long.MAX_VALUE));
    // (+) ... none, no failure; and the 4-argument form is unchanged
    assertFalse(GenesisReplayMain.runFailed(0, 0, 0, 0, Long.MAX_VALUE));
    assertFalse(GenesisReplayMain.runFailed(0, 0, 0, Long.MAX_VALUE));
    assertTrue(GenesisReplayMain.runFailed(0, 1, 0, 0, Long.MAX_VALUE));
  }

  private static int exit(String... args) throws Exception {
    List<String> cmd = new ArrayList<>();
    cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    cmd.add("-cp");
    cmd.add(System.getProperty("java.class.path"));
    cmd.add(GenesisReplayMain.class.getName());
    cmd.addAll(List.of(args));
    Process p =
        new ProcessBuilder(cmd)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start();
    assertTrue(p.waitFor(120, TimeUnit.SECONDS), "child JVM finished");
    return p.exitValue();
  }
}
