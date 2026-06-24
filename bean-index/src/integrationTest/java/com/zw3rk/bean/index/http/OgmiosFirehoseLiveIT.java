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
package com.zw3rk.bean.index.http;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zw3rk.bean.index.InMemoryBlockStore;
import com.zw3rk.bean.index.InMemoryIndex;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * <b>Live</b> end-to-end of the Ogmios chain-sync firehose against a real, <b>external, non-JVM</b>
 * WebSocket client ({@code websocat}, a Rust RFC-6455 implementation) over a real TCP socket — the
 * strongest "a real Ogmios consumer can connect and follow" check, beyond the in-JVM {@code
 * HttpClient} component tests. It drives the actual N2C-over-WS protocol: {@code findIntersection}
 * → {@code nextBlock} (RollBackward to the intersection) → {@code nextBlock} (RollForward, the
 * decoded Conway {@code Block<Praos>}), and asserts the streamed frames.
 *
 * <p>Gated on two env vars (so CI without the tools skips, never fails): {@code BEAN_WEBSOCAT} =
 * the {@code websocat} binary, {@code BEAN_BLOCK_FIXTURE} = the real Conway block CBOR.
 */
final class OgmiosFirehoseLiveIT {

  @Test
  void externalWebsocatClientFollowsTheFirehose() throws Exception {
    String websocat = System.getenv("BEAN_WEBSOCAT");
    String fixture = System.getenv("BEAN_BLOCK_FIXTURE");
    assumeTrue(websocat != null && Files.isExecutable(Path.of(websocat)), "BEAN_WEBSOCAT not set");
    assumeTrue(fixture != null && Files.isReadable(Path.of(fixture)), "BEAN_BLOCK_FIXTURE not set");

    byte[] conway = Files.readAllBytes(Path.of(fixture));
    InMemoryIndex index = new InMemoryIndex();
    InMemoryBlockStore store = new InMemoryBlockStore(16);
    store.put(0, new byte[32], conway); // one real Conway block at the chain start

    try (OgmiosWebSocketServer server = new OgmiosWebSocketServer(index, null, null, store)) {
      int port = server.start(0);
      List<String> frames = runWebsocat(websocat, port);

      System.out.println("── streamed by the external websocat client ──");
      frames.forEach(f -> System.out.println("  " + f));

      String all = String.join("\n", frames);
      assertTrue(
          all.contains("\"method\":\"findIntersection\""), "findIntersection echoed: " + all);
      assertTrue(
          all.contains("\"direction\":\"backward\""), "RollBackward to intersection: " + all);
      assertTrue(all.contains("\"direction\":\"forward\""), "RollForward streamed: " + all);
      // The RollForward carries the decoded Ogmios Block<Praos>, not raw CBOR.
      assertTrue(all.contains("\"era\":\"conway\""), "block decoded as conway: " + all);
      assertTrue(all.contains("\"type\":\"praos\""), "block typed as praos: " + all);
    }
  }

  /** Run the Ogmios chain-sync handshake through websocat; return the text frames it received. */
  private static List<String> runWebsocat(String websocat, int port) throws IOException {
    Process p =
        new ProcessBuilder(websocat, "-t", "--no-close", "ws://127.0.0.1:" + port + "/")
            .redirectErrorStream(false)
            .start();
    try {
      try (OutputStream in = p.getOutputStream()) {
        // Origin → IntersectionFound; nextBlock #1 → RollBackward; nextBlock #2 → RollForward.
        in.write(
            ("{\"jsonrpc\":\"2.0\",\"method\":\"findIntersection\",\"params\":{\"points\":[\"origin\"]},\"id\":\"fi\"}\n"
                 + "{\"jsonrpc\":\"2.0\",\"method\":\"nextBlock\",\"id\":\"n1\"}\n"
                 + "{\"jsonrpc\":\"2.0\",\"method\":\"nextBlock\",\"id\":\"n2\"}\n")
                .getBytes(StandardCharsets.UTF_8));
        in.flush();
        // Keep stdin open ~3s so websocat stays connected while the server answers.
        List<String> frames = new ArrayList<>();
        try (BufferedReader r =
            new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
          long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
          while (System.nanoTime() < deadline && frames.size() < 3) {
            if (!r.ready()) {
              sleep(50);
              continue;
            }
            String line = r.readLine();
            if (line == null) {
              break;
            }
            if (!line.isBlank()) {
              frames.add(line);
            }
          }
          return frames;
        }
      }
    } finally {
      p.destroyForcibly();
    }
  }

  private static void sleep(long ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
