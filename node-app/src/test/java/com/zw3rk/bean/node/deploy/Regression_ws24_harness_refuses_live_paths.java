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
package com.zw3rk.bean.node.deploy;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.node.bench.DeployGateHarnessMain;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * The operator check cannot bind a socket or write a store. The bench harness, which can, refuses
 * a socket path that already exists and an {@code --out} that exists and is non-empty.
 */
class Regression_ws24_harness_refuses_live_paths {

  @Test
  void checkMainRejectsServeScanAndRebuild() throws Exception {
    assertEquals(2, DeployGateCheckMain.run(new String[] {"serve", "--socket", "/tmp/ws24-no-bind"}));
    assertEquals(2, DeployGateCheckMain.run(new String[] {"scan", "--store", "/tmp/ws24-no-scan"}));
    assertEquals(
        2,
        DeployGateCheckMain.run(
            new String[] {"rebuild", "--tables", "/tmp/ws24-no-tables", "--out", "/tmp/ws24-no-out"}));
  }

  @Test
  void serveRefusesASocketPathThatAlreadyExists() throws Exception {
    Path socket = Files.createTempFile("ws24-sock", ".sock");
    byte[] before = Files.readAllBytes(socket);
    try {
      int code =
          DeployGateHarnessMain.run(
              new String[] {"serve", "--socket", socket.toString(), "--store", "/no/such/ws24-store"});
      assertEquals(2, code);
      assertArrayEquals(before, Files.readAllBytes(socket));
    } finally {
      Files.deleteIfExists(socket);
    }
  }

  @Test
  void rebuildRefusesAnOutThatExistsAndIsNonEmpty() throws Exception {
    Path out = Files.createTempDirectory("ws24-out");
    Path marker = out.resolve("utxo.idx");
    Files.writeString(marker, "live");
    try {
      int code =
          DeployGateHarnessMain.run(
              new String[] {"rebuild", "--tables", "/no/such/ws24-tables", "--out", out.toString()});
      assertEquals(2, code);
      assertEquals("live", Files.readString(marker));
    } finally {
      Files.deleteIfExists(marker);
      Files.deleteIfExists(out);
    }
  }
}
