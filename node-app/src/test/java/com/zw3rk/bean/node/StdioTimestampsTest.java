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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * bean's operational log had <b>no timestamps at all</b> — {@code ForgeAdoptionTracker} and most of
 * the node print straight to {@code System.out}, so nothing bean logged could be correlated against
 * anything external. Diagnosing the 2026-08-27 orphan investigation required tailing {@code
 * node.log} through an ad-hoc stamping pipe just to line it up with the relay logs.
 *
 * <p>The format is deliberately identical to fly's log timestamps ({@code
 * 2026-08-27T01:23:45.678Z}) so node and relay logs join directly.
 */
final class StdioTimestampsTest {

  private static final Instant T = Instant.parse("2026-08-27T01:23:45.678Z");
  private static final String STAMP = "2026-08-27T01:23:45.678Z ";

  private static String wrapped(java.util.function.Consumer<PrintStream> writer) {
    ByteArrayOutputStream sink = new ByteArrayOutputStream();
    OutputStream ts = StdioTimestamps.wrap(sink, () -> T);
    PrintStream ps = new PrintStream(ts, true, StandardCharsets.UTF_8);
    writer.accept(ps);
    ps.flush();
    return sink.toString(StandardCharsets.UTF_8);
  }

  @Test
  @DisplayName("(+) every line is prefixed, in the same format fly uses")
  void oneLineOnePrefix() {
    assertEquals(STAMP + "forged block 77594\n", wrapped(p -> p.println("forged block 77594")));
  }

  @Test
  @DisplayName("(+) a multi-line write gets one prefix PER LINE, not one per write")
  void multiLineWriteIsPrefixedPerLine() {
    String out = wrapped(p -> p.print("alpha\nbeta\ngamma\n"));
    assertEquals(STAMP + "alpha\n" + STAMP + "beta\n" + STAMP + "gamma\n", out);
  }

  @Test
  @DisplayName("(+) printf built up in pieces gets exactly ONE prefix for the line")
  void partialWritesShareOnePrefix() {
    // System.err.printf("a=%d ", 1) then printf("b=%d%n", 2) is the shape the relay governor uses.
    String out =
        wrapped(
            p -> {
              p.print("mempool=183 ");
              p.print("packed=183 ");
              p.print("ebOverflow=0");
              p.print("\n");
            });
    assertEquals(STAMP + "mempool=183 packed=183 ebOverflow=0\n", out);
  }

  @Test
  @DisplayName("(+) UTF-8 survives byte-exact — the log is full of emoji")
  void utf8IsNotCorrupted() {
    String line = "🌿 leios status — best-tally 76.8% ⚒️ forged";
    String out = wrapped(p -> p.println(line));
    assertEquals(STAMP + line + "\n", out);
    // and byte-for-byte: a naive char-wise scan would split multi-byte sequences.
    byte[] expected = (STAMP + line + "\n").getBytes(StandardCharsets.UTF_8);
    ByteArrayOutputStream sink = new ByteArrayOutputStream();
    PrintStream ps =
        new PrintStream(StdioTimestamps.wrap(sink, () -> T), true, StandardCharsets.UTF_8);
    ps.println(line);
    ps.flush();
    assertArrayEquals(expected, sink.toByteArray());
  }

  @Test
  @DisplayName("(+) blank lines are stamped too, so every line parses uniformly")
  void blankLinesAreStamped() {
    assertEquals(STAMP + "\n" + STAMP + "x\n", wrapped(p -> p.print("\nx\n")));
  }

  @Test
  @DisplayName("(-) a trailing partial line is stamped once and not lost")
  void trailingPartialLineIsStampedOnce() {
    assertEquals(STAMP + "no newline yet", wrapped(p -> p.print("no newline yet")));
  }

  @Test
  @DisplayName("(-) disabled by property: byte-identical passthrough")
  void disabledIsPurePassthrough() throws IOException {
    ByteArrayOutputStream sink = new ByteArrayOutputStream();
    OutputStream out = StdioTimestamps.wrap(sink, () -> T, false);
    out.write("raw\nbytes\n".getBytes(StandardCharsets.UTF_8));
    out.flush();
    assertEquals("raw\nbytes\n", sink.toString(StandardCharsets.UTF_8));
  }

  @Test
  @DisplayName("(+) concurrent writers never interleave a prefix into another line")
  void concurrentWritesKeepPrefixesWellFormed() throws Exception {
    ByteArrayOutputStream sink = new ByteArrayOutputStream();
    PrintStream ps =
        new PrintStream(StdioTimestamps.wrap(sink, () -> T), true, StandardCharsets.UTF_8);
    int threads = 8;
    int perThread = 200;
    CountDownLatch go = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(threads);
    for (int i = 0; i < threads; i++) {
      final int id = i;
      Thread.ofVirtual()
          .start(
              () -> {
                try {
                  go.await();
                  for (int n = 0; n < perThread; n++) {
                    ps.println("thread-" + id + " line-" + n);
                  }
                } catch (InterruptedException ignored) {
                  Thread.currentThread().interrupt();
                } finally {
                  done.countDown();
                }
              });
    }
    go.countDown();
    assertTrue(done.await(30, TimeUnit.SECONDS), "writers did not finish");
    ps.flush();

    List<String> lines = sink.toString(StandardCharsets.UTF_8).lines().toList();
    assertEquals(threads * perThread, lines.size(), "one output line per println");
    for (String l : lines) {
      assertTrue(l.startsWith(STAMP), "line lost or duplicated its prefix: " + l);
      assertTrue(
          l.substring(STAMP.length()).startsWith("thread-"),
          "a prefix was injected mid-line: " + l);
    }
  }
}
