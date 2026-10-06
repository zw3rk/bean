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
package com.zw3rk.bean.node.mithril.history;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** S2c: an IOException (CDN, hash-chain, reconstruction) is reported plainly, like a digest one. */
final class MithrilHistoryBackfillMainReportingTest {

  @Test
  void anIoFailureIsReportedAsBackfillStoppedBeforeItIsRethrown(@TempDir Path work)
      throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          exchange.sendResponseHeaders(404, -1);
          exchange.close();
        });
    server.start();
    Path digests = work.resolve("digests.json");
    Files.write(digests, "[]".getBytes(StandardCharsets.US_ASCII));
    PrintStream originalErr = System.err;
    PrintStream originalOut = System.out;
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    try {
      System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
      System.setOut(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
      assertThrows(
          IOException.class,
          () ->
              MithrilHistoryBackfillMain.run(
                  new String[] {
                    "--to-chunk",
                    "0",
                    "--work-dir",
                    work.resolve("w").toString(),
                    "--digests-file",
                    digests.toString(),
                    "--cdn-template",
                    "http://127.0.0.1:"
                        + server.getAddress().getPort()
                        + "/{immutable_file_number}.tar.zst"
                  },
                  list -> {})); // S3a: the list is certified before any fetch; stub the live check
    } finally {
      System.setErr(originalErr);
      System.setOut(originalOut);
      server.stop(0);
    }
    String reported = err.toString(StandardCharsets.UTF_8);
    assertTrue(reported.contains("backfill stopped:"), reported);
    assertTrue(reported.contains("HTTP 404"), reported);
  }
}
