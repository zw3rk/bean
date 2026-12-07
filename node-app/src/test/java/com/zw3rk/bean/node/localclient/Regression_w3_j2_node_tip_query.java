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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Wave 3 batch J2: query-tip refuses a torn tip and bad arguments. */
final class Regression_w3_j2_node_tip_query {

  // GetChainPoint origin is [] (0x80); GetChainBlockNo origin is [0] (0x81 00), else [1, n].
  private static final byte[] POINT_ORIGIN = {(byte) 0x80};
  private static final byte[] BLOCK_ORIGIN = {(byte) 0x81, 0x00};
  private static final byte[] BLOCK_ONE = {(byte) 0x82, 0x01, 0x05};

  @Test
  void ad140_originOnlyWhenBothRepliesSayOrigin() {
    assertEquals(-1, NodeTipQueryMain.decode(POINT_ORIGIN, BLOCK_ORIGIN).slot()); // (+)
    // (-) the tip left origin between the two queries: not origin
    assertThrows(IllegalStateException.class, () -> NodeTipQueryMain.decode(POINT_ORIGIN, BLOCK_ONE));
    // (+) a real tip still decodes
    byte[] point = {(byte) 0x82, 0x07, 0x41, 0x09};
    var tip = NodeTipQueryMain.decode(point, BLOCK_ONE);
    assertEquals(7, tip.slot());
    assertEquals(5, tip.blockNo());
  }

  @Test
  void ad141_trailingFlagAndBadMagicAreUsageExits() throws Exception {
    assertEquals(2, exit("--socket"));
    assertEquals(2, exit("--socket", "/nonexistent/ad141.sock", "--magic"));
    assertEquals(2, exit("--socket", "/nonexistent/ad141.sock", "--magic", "x"));
  }

  private static int exit(String... args) throws Exception {
    List<String> cmd = new ArrayList<>();
    cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    cmd.add("-cp");
    cmd.add(System.getProperty("java.class.path"));
    cmd.add(NodeTipQueryMain.class.getName());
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
