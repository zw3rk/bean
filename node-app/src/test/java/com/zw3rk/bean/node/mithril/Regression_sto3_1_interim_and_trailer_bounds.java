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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * Regression (STO3-1, security audit Round 3) — <b>unbounded {@code 1xx} interim responses and
 * unbounded chunked trailer headers in {@link PinnedHttpsTransport}</b>.
 *
 * <p>{@code readHead} reset its byte/line counters on every interim block with no cap on the number
 * of interims, and {@code ChunkedInput} read chunked trailers with only a per-line length check — a
 * hostile endpoint held the fetch thread parsing headers forever. Now the interim blocks share one
 * cumulative byte/line budget with at most {@link PinnedHttpsTransport#MAX_INTERIM_RESPONSES}
 * interims, and trailers share the head budget; the final response keeps its own fresh per-block
 * budget.
 */
final class Regression_sto3_1_interim_and_trailer_bounds {

  private static InputStream stream(String head) {
    return new ByteArrayInputStream(head.getBytes(StandardCharsets.US_ASCII));
  }

  private static String interim(String status) {
    return "HTTP/1.1 " + status + "\r\n\r\n";
  }

  @Test
  void endlessInterimsAreRefused() {
    StringBuilder attack = new StringBuilder();
    for (int i = 0; i < PinnedHttpsTransport.MAX_INTERIM_RESPONSES + 1; i++) {
      attack.append(interim("103 Early Hints"));
    }
    attack.append("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n");
    // Pre-fix the interims are skipped without bound and the final 200 is returned.
    assertThrows(
        IOException.class,
        () -> PinnedHttpsTransport.readHead(stream(attack.toString())),
        "more than MAX_INTERIM_RESPONSES interim responses must be refused");
  }

  @Test
  void interimBytesShareOneCumulativeBudget() throws IOException {
    // Each interim stays under the per-block 128 KiB cap, but three ~50 KiB blocks exceed it
    // in total: pre-fix all three are skipped and the final 200 is returned.
    String block = "HTTP/1.1 100 Continue\r\n" + "X-Pad: " + "a".repeat(50_000) + "\r\n" + "\r\n";
    String triple = block + block + block + "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n";
    assertThrows(
        IOException.class,
        () -> PinnedHttpsTransport.readHead(stream(triple)),
        "interim blocks totalling over MAX_HEAD_BYTES must be refused");

    // Positive control: two such blocks (~100 KiB in total, under the cap) still pass.
    String pair = block + block + "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n";
    assertEquals(
        200,
        PinnedHttpsTransport.readHead(stream(pair)).status,
        "interims under the cumulative budget must still pass");
  }

  @Test
  void interimLinesShareOneCumulativeBudget() {
    // Sixty small headers per interim: each block is under the 100-line cap, but two blocks
    // total over it. Pre-fix both are skipped and the final 200 is returned.
    StringBuilder block = new StringBuilder("HTTP/1.1 103 Early Hints\r\n");
    for (int i = 0; i < 60; i++) {
      block.append("X-H").append(i).append(": v\r\n");
    }
    block.append("\r\n");
    String attack = block.toString() + block + "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n";
    assertThrows(
        IOException.class,
        () -> PinnedHttpsTransport.readHead(stream(attack)),
        "interim blocks totalling over MAX_HEAD_LINES must be refused");
  }

  @Test
  void endlessTrailersAreRefused() {
    StringBuilder attack = new StringBuilder("0\r\n");
    for (int i = 0; i < PinnedHttpsTransport.MAX_HEAD_LINES + 1; i++) {
      attack.append("X-Trailer-").append(i).append(": v\r\n");
    }
    attack.append("\r\n");
    InputStream in = stream(attack.toString());
    PinnedHttpsTransport.ChunkedInput chunked = new PinnedHttpsTransport.ChunkedInput(in);
    // Pre-fix the trailer lines are skipped without bound and the body ends at EOF (-1).
    assertThrows(
        IOException.class,
        () -> {
          byte[] buf = new byte[64];
          while (chunked.read(buf, 0, buf.length) != -1) {
            // drain
          }
        },
        "more than MAX_HEAD_LINES trailer lines must be refused");
  }

  @Test
  void oneInterimAndSmallTrailersStillPass() throws IOException {
    // Positive control: a single small interim plus a final response is the legitimate shape.
    PinnedHttpsTransport.RawResponse raw =
        PinnedHttpsTransport.readHead(
            stream(interim("100 Continue") + "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n"));
    assertEquals(200, raw.status);

    // Positive control: exactly MAX_INTERIM_RESPONSES interims are still accepted.
    StringBuilder allowed = new StringBuilder();
    for (int i = 0; i < PinnedHttpsTransport.MAX_INTERIM_RESPONSES; i++) {
      allowed.append(interim("103 Early Hints"));
    }
    allowed.append("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n");
    assertEquals(200, PinnedHttpsTransport.readHead(stream(allowed.toString())).status);

    // Positive control: a chunked body with two trailers decodes byte-exact.
    InputStream body = stream("5\r\nhello\r\n0\r\nX-A: b\r\nX-C: d\r\n\r\n");
    PinnedHttpsTransport.ChunkedInput chunked = new PinnedHttpsTransport.ChunkedInput(body);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[64];
    int n;
    while ((n = chunked.read(buf, 0, buf.length)) != -1) {
      out.write(buf, 0, n);
    }
    assertArrayEquals(
        "hello".getBytes(StandardCharsets.US_ASCII),
        out.toByteArray(),
        "a chunked body with two trailers must still decode");
  }
}
