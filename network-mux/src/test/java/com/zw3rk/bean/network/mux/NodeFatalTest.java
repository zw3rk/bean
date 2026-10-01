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
package com.zw3rk.bean.network.mux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** WS78: the node-wide thread policy — one FATAL line, then the armed halter with exit code 70. */
final class NodeFatalTest {

  @Test
  @Timeout(10)
  void anErrorOnALinkedThreadHaltsWithExitCode70() throws Exception {
    List<Integer> halts = new CopyOnWriteArrayList<>();
    NodeFatal.Halter previous = NodeFatal.arm(halts::add);
    try {
      Thread t =
          Thread.ofPlatform()
              .name("ws78-node-wide")
              .uncaughtExceptionHandler(NodeFatal.HANDLER)
              .start(
                  () -> {
                    throw new StackOverflowError("injected");
                  });
      t.join(TimeUnit.SECONDS.toMillis(5));
      assertEquals(List.of(NodeFatal.EXIT_CODE), halts);
    } finally {
      NodeFatal.arm(previous);
    }
  }

  @Test
  void unarmedFailOnlyLogsAndReturns() {
    NodeFatal.Halter previous = NodeFatal.arm(null);
    try {
      NodeFatal.fail("ws78-unarmed", new OutOfMemoryError("injected")); // must return
    } finally {
      NodeFatal.arm(previous);
    }
  }

  @Test
  void armReturnsThePreviousHalter() {
    NodeFatal.Halter first = status -> {};
    NodeFatal.Halter previous = NodeFatal.arm(first);
    try {
      assertEquals(first, NodeFatal.arm(null));
      assertNull(NodeFatal.arm(first));
    } finally {
      NodeFatal.arm(previous);
    }
  }

  @Test
  void theFatalLineNamesTheThreadTheCauseChainAndTheRemedy() {
    String line =
        NodeFatal.fatalLine(
            "chain-select",
            new IllegalStateException("outer", new StackOverflowError("inner")),
            true);
    assertTrue(line.startsWith("FATAL [node-wide] thread chain-select died: "), line);
    assertTrue(
        line.contains(
            "java.lang.IllegalStateException: outer <- java.lang.StackOverflowError: inner"),
        line);
    assertTrue(line.contains("Remedy: a bug"), line);
    assertTrue(line.contains("exit code 70"), line);
    assertFalse(line.contains("\n"), "one line");
    assertTrue(
        NodeFatal.fatalLine("t", new Error("x"), false).contains("NOT halting"),
        "an unarmed process says it does not halt");
  }

  @Test
  void theRemedyFollowsTheClassOfTheCause() {
    assertTrue(NodeFatal.remedy(new OutOfMemoryError()).contains("raise -Xmx"));
    assertTrue(NodeFatal.remedy(new StackOverflowError()).contains("deeper than this thread"));
    assertTrue(NodeFatal.remedy(new NoClassDefFoundError("x")).contains("reinstall the build"));
    assertTrue(NodeFatal.remedy(new InternalError()).contains("undefined state"));
    assertTrue(NodeFatal.remedy(new IllegalStateException()).contains("does not handle"));
  }

  @Test
  void theJvmIsNotShuttingDownDuringATest() {
    assertFalse(NodeFatal.jvmShuttingDown());
  }
}
