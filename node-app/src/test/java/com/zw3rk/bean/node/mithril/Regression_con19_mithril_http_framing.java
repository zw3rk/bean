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

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The minimal HTTP/1.1 framing of {@link PinnedHttpsTransport} (CON-19/CON-21): status +
 * content-length, chunked (extensions, trailers, precedence over content-length), interim-1xx
 * skipping, and fail-closed malformed/oversized heads. All hermetic (byte arrays in, no network).
 */
final class Regression_con19_mithril_http_framing {

  private static PinnedHttpsTransport.RawResponse head(String text) throws IOException {
    return PinnedHttpsTransport.readHead(new ByteArrayInputStream(text.getBytes(US_ASCII)));
  }

  private static String readBody(PinnedHttpsTransport.RawResponse raw, byte[] rest)
      throws IOException {
    InputStream body = PinnedHttpsTransport.frameBody(raw, new ByteArrayInputStream(rest));
    String out = new String(body.readAllBytes(), US_ASCII);
    body.close();
    return out;
  }

  @Test
  void contentLengthBody() throws IOException {
    PinnedHttpsTransport.RawResponse raw =
        head("HTTP/1.1 200 OK\r\nContent-Length: 5\r\nX-A: b\r\n\r\n");
    assertEquals(200, raw.status);
    assertEquals(List.of("5"), raw.headers.get("Content-Length"));
    assertEquals("hello", readBody(raw, "hello".getBytes(US_ASCII)));
  }

  @Test
  void truncatedContentLengthIsAnErrorNotASilentPrefix() throws IOException {
    PinnedHttpsTransport.RawResponse raw = head("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\n");
    assertThrows(
        EOFException.class,
        () -> readBody(raw, "hi".getBytes(US_ASCII)),
        "a short body must fail, not silently truncate");
  }

  @Test
  void chunkedBodyWithExtensionAndTrailers() throws IOException {
    PinnedHttpsTransport.RawResponse raw =
        head("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n");
    String chunks = "5;ext=1\r\nhello\r\n6\r\n world\r\n0\r\nX-Trailer: v\r\n\r\n";
    assertEquals("hello world", readBody(raw, chunks.getBytes(US_ASCII)));
  }

  @Test
  void chunkedWinsOverContentLength() throws IOException {
    PinnedHttpsTransport.RawResponse raw =
        head("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Length: 3\r\n\r\n");
    assertEquals("hi", readBody(raw, "2\r\nhi\r\n0\r\n\r\n".getBytes(US_ASCII)));
  }

  @Test
  void interimResponsesAreSkipped() throws IOException {
    PinnedHttpsTransport.RawResponse raw =
        head(
            "HTTP/1.1 103 Early\r\nLink: </x>\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n");
    assertEquals(200, raw.status);
    assertEquals("ok", readBody(raw, "ok".getBytes(US_ASCII)));
  }

  @Test
  void closeDelimitedBodyReadsToEof() throws IOException {
    PinnedHttpsTransport.RawResponse raw = head("HTTP/1.0 200 OK\r\n\r\n");
    assertEquals("tail", readBody(raw, "tail".getBytes(US_ASCII)));
  }

  @Test
  void malformedStatusLineIsRefused() {
    assertThrows(IOException.class, () -> head("NOT-HTTP AT ALL\r\n\r\n"));
    assertThrows(IOException.class, () -> head("HTTP/1.1 99 Weird\r\n\r\n"));
    assertThrows(IOException.class, () -> head("HTTP/1.1 OK\r\n\r\n"));
  }

  @Test
  void malformedChunkSizeIsRefused() throws IOException {
    PinnedHttpsTransport.RawResponse raw =
        head("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n");
    assertThrows(
        IOException.class, () -> readBody(raw, "zz\r\nnope\r\n0\r\n\r\n".getBytes(US_ASCII)));
  }

  @Test
  void chunkWithoutCrlfTerminatorIsRefused() throws IOException {
    PinnedHttpsTransport.RawResponse raw =
        head("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n");
    assertThrows(IOException.class, () -> readBody(raw, "2\r\nhiXX0\r\n\r\n".getBytes(US_ASCII)));
  }

  @Test
  void unsupportedTransferEncodingIsRefused() throws IOException {
    PinnedHttpsTransport.RawResponse raw =
        head("HTTP/1.1 200 OK\r\nTransfer-Encoding: gzip\r\n\r\n");
    assertThrows(IOException.class, () -> readBody(raw, new byte[0]));
  }

  @Test
  void malformedHeaderLineIsRefused() {
    assertThrows(IOException.class, () -> head("HTTP/1.1 200 OK\r\nno-colon-here\r\n\r\n"));
  }

  @Test
  void oversizedHeadIsRefused() {
    StringBuilder head = new StringBuilder("HTTP/1.1 200 OK\r\n");
    for (int i = 0; i < 101; i++) {
      head.append("X-Pad-").append(i).append(": abcdef\r\n");
    }
    head.append("\r\n");
    assertThrows(IOException.class, () -> head(head.toString()));
    String hugeLine = "HTTP/1.1 200 OK\r\nX-Big: " + "x".repeat(200 * 1024) + "\r\n\r\n";
    assertThrows(IOException.class, () -> head(hugeLine));
  }

  @Test
  void headerLookupIsCaseInsensitive() throws IOException {
    PinnedHttpsTransport.RawResponse raw = head("HTTP/1.1 302 Go\r\nLOCATION: /x\r\n\r\n");
    assertEquals(302, raw.status);
    assertEquals("/x", PinnedHttpsTransport.firstHeader(raw.headers, "location"));
  }

  @Test
  void emptyResponseIsRefused() {
    assertThrows(IOException.class, () -> head(""));
  }
}
