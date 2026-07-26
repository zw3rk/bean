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

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

final class LedgerCheckpointRealDbSoakTest {

  @Test
  void earliestImmutableWarningIsEmittedOnStderr() {
    var stdoutBytes = new ByteArrayOutputStream();
    var stderrBytes = new ByteArrayOutputStream();
    var stdout = new PrintStream(stdoutBytes, true, StandardCharsets.UTF_8);
    var stderr = new PrintStream(stderrBytes, true, StandardCharsets.UTF_8);

    LedgerCheckpointRealDbSoak.printEarliestImmutableWarning(stderr, 10, 20);

    assertEquals("", stdoutBytes.toString(StandardCharsets.UTF_8));
    assertEquals(
        "⚠ the ImmutableDb's earliest block (slot 10) is at or below the snapshot base"
            + " (slot 20). The off-heap overlay's resume-slot guard skips blocks at/below"
            + " the base, so the incremental-stake re-derivation would see no post-base"
            + " outputs. Point --snapshot at a snapshot STRICTLY BELOW the db's first"
            + " block."
            + System.lineSeparator(),
        stderrBytes.toString(StandardCharsets.UTF_8));
  }
}
