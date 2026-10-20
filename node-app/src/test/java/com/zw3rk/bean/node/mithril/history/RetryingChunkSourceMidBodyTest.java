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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import java.io.IOException;
import java.security.cert.CertificateException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * A body stream that the JDK HTTP client ends mid-download is a connection failure and is retried.
 * The full-mainnet NDC-R8 gate (aarch64-darwin-1, c7384f639) died after 17 h 56 min at chunk 7295
 * with {@code fetching chunk 7295 failed: java.io.IOException: closed}: the JDK's {@code
 * HttpResponseInputStream} throws {@code IOException("closed", cause)} on every read after the
 * exchange failed, and none of the wrapped HTTP/2 stream failures was a {@code SocketException}, so
 * {@link RetryingChunkSource#isNetworkClass} said "permanent" and not one retry was made.
 */
final class RetryingChunkSourceMidBodyTest {

  private static final ImmutableFileReconstructor.Trio TRIO =
      new ImmutableFileReconstructor.Trio(new byte[1], new byte[2], new byte[3]);

  private static RetryingChunkSource retrying(
      ImmutableChunkSource inner, List<String> warnings, long[] clockNanos) {
    return new RetryingChunkSource(
        inner,
        Duration.ofMinutes(30),
        Duration.ofSeconds(5),
        Duration.ofSeconds(60),
        warnings::add,
        d -> clockNanos[0] += d.toNanos(),
        () -> clockNanos[0]);
  }

  @Test
  void theJdkClosedBodyStreamIsRetriedWhateverItsCause() {
    // The exact shapes the JDK HTTP client produces; each one used to end the run at once.
    IOException[] shapes = {
      new IOException("closed"),
      new IOException("closed", new IOException("Received RST_STREAM: Stream cancelled")),
      new IOException("closed", new IOException("RST_STREAM received \"no error\"")),
      new IOException("closed", new IOException("Stream 7 cancelled")),
      new IOException("closed", new IOException("Connection closed")),
      new IOException("closed", new IOException("request not processed by peer")),
    };
    for (IOException shape : shapes) {
      assertTrue(RetryingChunkSource.isNetworkClass(shape), shape + " <- " + shape.getCause());
    }
  }

  @Test
  void aClosedStreamIsRetriedThenTheChunkArrives() throws IOException {
    AtomicInteger calls = new AtomicInteger();
    ImmutableChunkSource inner =
        chunk -> {
          if (calls.getAndIncrement() < 2) {
            throw new IOException(
                "closed", new IOException("Received RST_STREAM: Stream cancelled"));
          }
          return TRIO;
        };
    List<String> warnings = new ArrayList<>();
    assertSame(TRIO, retrying(inner, warnings, new long[1]).fetch(7295));
    assertEquals(3, calls.get());
    assertEquals(2, warnings.size());
    assertTrue(warnings.get(0).contains("chunk 7295"), warnings.get(0));
  }

  @Test
  void aClosedStreamStillStopsAtTheEndOfTheRetryWindow() {
    AtomicInteger calls = new AtomicInteger();
    ImmutableChunkSource inner =
        chunk -> {
          calls.incrementAndGet();
          throw new IOException("closed");
        };
    long[] clock = new long[1];
    IOException e =
        assertThrows(IOException.class, () -> retrying(inner, new ArrayList<>(), clock).fetch(1));
    assertEquals("closed", e.getMessage());
    assertTrue(clock[0] <= Duration.ofMinutes(30).toNanos(), "never sleeps past the window");
    assertTrue(calls.get() > 2 && calls.get() < 100, "bounded: " + calls.get());
  }

  @Test
  void contentAndTrustFailuresAreStillNotRetried() {
    // Negative controls: the new patterns match whole messages, not substrings of content errors.
    assertFalse(
        RetryingChunkSource.isNetworkClass(
            new IOException("archive must contain exactly one *.chunk entry, found 0: []")));
    assertFalse(RetryingChunkSource.isNetworkClass(new IOException("chunk 5 (u) -> HTTP 404")));
    assertFalse(RetryingChunkSource.isNetworkClass(new IOException("unclosed tar entry")));
    assertFalse(
        RetryingChunkSource.isNetworkClass(
            new IOException("closed", new CertificateException("PKIX path building failed"))));
  }
}
