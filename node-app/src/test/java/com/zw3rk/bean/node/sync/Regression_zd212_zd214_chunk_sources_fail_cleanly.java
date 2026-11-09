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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** ZD212 / ZD214: stray chunk-directory files and a garbage Content-Length fail cleanly. */
final class Regression_zd212_zd214_chunk_sources_fail_cleanly {

  @Test
  void aNonNumericChunkFileIsIgnoredNotACrash(@TempDir Path dir) throws IOException {
    Files.writeString(dir.resolve("00000.chunk"), "a");
    Files.writeString(dir.resolve("00001.chunk"), "b");
    Files.writeString(dir.resolve("backup.chunk"), "x");
    Files.writeString(dir.resolve("00002.chunk.part"), "y");
    DirChunkSource src = new DirChunkSource(dir);
    assertEquals(2, src.chunkCount());
    assertEquals("b", new String(src.fetchChunk(1), StandardCharsets.UTF_8));
  }

  @Test
  void chunkFileNamesAreDigitsDotChunk() {
    assertTrue(DirChunkSource.isChunkFileName("00042.chunk"));
    assertFalse(DirChunkSource.isChunkFileName("foo.chunk"));
    assertFalse(DirChunkSource.isChunkFileName(".chunk"));
    assertFalse(DirChunkSource.isChunkFileName("99999999999999999999.chunk"));
  }

  @Test
  void aMalformedContentLengthIsAFetchErrorNotARawNumberFormatException() throws Exception {
    try (ServerSocket ss = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
      Thread t =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try (Socket s = ss.accept()) {
                      s.getInputStream().read(new byte[2048]);
                      s.getOutputStream()
                          .write(
                              ("HTTP/1.1 200 OK\r\nContent-Length: abc\r\n"
                                      + "Connection: close\r\n\r\nxy")
                                  .getBytes(StandardCharsets.US_ASCII));
                      s.getOutputStream().flush();
                    } catch (IOException ignored) {
                      // the client hung up
                    }
                  });
      HttpChunkSource src =
          new HttpChunkSource("http://127.0.0.1:" + ss.getLocalPort() + "/immutable", 1, 5);
      assertThrows(UncheckedIOException.class, () -> src.fetchChunk(0));
      t.join(5_000);
    }
  }
}
