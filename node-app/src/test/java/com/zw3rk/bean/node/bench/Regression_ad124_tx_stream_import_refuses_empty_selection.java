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
package com.zw3rk.bean.node.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * AD124: {@link TxStreamImportMain} must not exit 0 when it selected nothing (empty stream file or
 * {@code --limit 0}): a load run that submitted nothing is not a success. Runs the real {@code
 * main} in a child JVM since it ends with {@code System.exit}.
 */
final class Regression_ad124_tx_stream_import_refuses_empty_selection {

  @TempDir private Path tmp;

  private static int run(String... args) throws Exception {
    List<String> cmd = new java.util.ArrayList<>();
    cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    cmd.add("-cp");
    cmd.add(System.getProperty("java.class.path"));
    cmd.add(TxStreamImportMain.class.getName());
    cmd.addAll(List.of(args));
    Process p =
        new ProcessBuilder(cmd)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start();
    assertTrue(p.waitFor(60, TimeUnit.SECONDS), "child JVM finished");
    return p.exitValue();
  }

  /** (+) a non-empty stream parses (dry run) and exits 0. */
  @Test
  void nonEmptyStreamDryRunSucceeds() throws Exception {
    Path f = tmp.resolve("one.framed");
    Files.write(f, TxStreamFrames.encodeFramed(List.of(new byte[] {(byte) 0x84, 1, 2, 3, 4})));
    assertEquals(0, run("--stream", f.toString(), "--dry-run"));
  }

  /** (-) an empty stream file exits non-zero, in the dry run and on the submitting path. */
  @Test
  void emptyStreamFileFails() throws Exception {
    Path f = tmp.resolve("empty.framed");
    Files.write(f, new byte[0]);
    assertEquals(2, run("--stream", f.toString(), "--dry-run"));
    assertEquals(
        2, run("--stream", f.toString(), "--socket", tmp.resolve("no.sock").toString(), "--magic", "2"));
  }

  /** (-) {@code --limit 0} selects nothing and exits non-zero. */
  @Test
  void limitZeroFails() throws Exception {
    Path f = tmp.resolve("one.framed");
    Files.write(f, TxStreamFrames.encodeFramed(List.of(new byte[] {(byte) 0x84, 1, 2, 3, 4})));
    assertEquals(2, run("--stream", f.toString(), "--limit", "0", "--dry-run"));
  }
}
