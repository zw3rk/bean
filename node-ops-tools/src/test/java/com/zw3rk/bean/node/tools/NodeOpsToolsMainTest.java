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
package com.zw3rk.bean.node.tools;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

final class NodeOpsToolsMainTest {

  private static final List<String> MOVED_COMMANDS =
      List.of(
          "follow-stall",
          "utxo-health",
          "block-capture",
          "leios-keygen",
          "vote-misses",
          "staking-capture",
          "eta-schedule",
          "genesis-ratify-compare",
          "discover-peers",
          "eta-continue",
          "checkpoint-soak",
          "eta-refold",
          "v2ctx-rca",
          "genesis-sync-probe");

  @Test
  void exposesExactlyTheMovedMechanicalTools() {
    assertEquals(14, NodeOpsToolsMain.commands().size());
    assertEquals(MOVED_COMMANDS, List.copyOf(NodeOpsToolsMain.commands().keySet()));
  }

  @Test
  void helpListsEveryMovedCommandAndSucceeds() throws Exception {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    int status =
        NodeOpsToolsMain.run(
            new String[] {"--help"},
            NodeOpsToolsMain.commands(),
            new PrintStream(bytes, true, StandardCharsets.UTF_8),
            new PrintStream(new ByteArrayOutputStream()));

    assertEquals(0, status);
    String help = bytes.toString(StandardCharsets.UTF_8);
    MOVED_COMMANDS.forEach(command -> assertTrue(help.contains(command), help));
  }

  @Test
  void dispatchesTheSelectedCommandWithOnlyItsTailArguments() throws Exception {
    AtomicReference<String[]> received = new AtomicReference<>();
    Map<String, NodeOpsToolsMain.Command> commands = new LinkedHashMap<>();
    commands.put("probe", received::set);

    int status =
        NodeOpsToolsMain.run(
            new String[] {"probe", "--slot", "42"},
            commands,
            new PrintStream(new ByteArrayOutputStream()),
            new PrintStream(new ByteArrayOutputStream()));

    assertEquals(0, status);
    assertArrayEquals(new String[] {"--slot", "42"}, received.get());
  }

  @Test
  void missingOrUnknownCommandFailsWithoutInvokingATool() throws Exception {
    ByteArrayOutputStream errors = new ByteArrayOutputStream();
    PrintStream err = new PrintStream(errors, true, StandardCharsets.UTF_8);

    assertEquals(
        2,
        NodeOpsToolsMain.run(
            new String[0],
            NodeOpsToolsMain.commands(),
            new PrintStream(new ByteArrayOutputStream()),
            err));
    assertEquals(
        2,
        NodeOpsToolsMain.run(
            new String[] {"not-a-tool"},
            NodeOpsToolsMain.commands(),
            new PrintStream(new ByteArrayOutputStream()),
            err));
    assertTrue(errors.toString(StandardCharsets.UTF_8).contains("unknown command"));
  }
}
