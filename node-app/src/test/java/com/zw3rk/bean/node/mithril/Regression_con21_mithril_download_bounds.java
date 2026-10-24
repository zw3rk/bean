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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.MithrilFetchPolicy.HostResolver;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * <b>CON-21</b>: the chain walk fetched every certificate bounded only by the 64 MiB
 * <i>per-certificate</i> cap (up to ~1.3 TiB across the 20,000-link walk), and archive bodies had
 * no read deadline past the response headers. Certificates are now capped at 8 MiB each (~65x the
 * largest measured mainnet certificate), the whole walk at 64 MiB (what the boot path can re-verify
 * from disk), and every body aborts after its no-progress stall budget.
 */
final class Regression_con21_mithril_download_bounds {

  private static final InetAddress PUBLIC;

  static {
    try {
      PUBLIC = InetAddress.getByName("93.184.216.34");
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static final HostResolver RESOLVER = host -> new InetAddress[] {PUBLIC};

  private static MithrilAggregatorClient client(FakePinnedTransport fake) {
    return new MithrilAggregatorClient("https://agg.example", fake, RESOLVER);
  }

  @Test
  void certificateRawRefusesAnOversizedCertificate() {
    FakePinnedTransport fake = new FakePinnedTransport();
    fake.replies.put(
        "https://agg.example/certificate/abc",
        FakePinnedTransport.Reply.ok(new byte[(int) (MithrilAggregatorClient.CERT_MAX_BYTES + 1)]));
    IOException e = assertThrows(IOException.class, () -> client(fake).certificateRaw("abc"));
    assertTrue(e.getMessage().contains("byte cap"), e.getMessage());
  }

  @Test
  void certificateRawStillFetchesARealSizedCertificate() throws IOException {
    FakePinnedTransport fake = new FakePinnedTransport();
    byte[] body = "{\"hash\":\"abc\"}".getBytes(StandardCharsets.UTF_8);
    fake.replies.put("https://agg.example/certificate/abc", FakePinnedTransport.Reply.ok(body));
    assertEquals(body.length, client(fake).certificateRaw("abc").length);
  }

  @Test
  void chainWalkRefusesPastTheCumulativeBudget() {
    // ~4.3 KiB certificates, none genesis: the walk must stop at the 64 MiB cumulative budget
    // (~15,000 links, under the 20,000-link walk cap), not walk to the unterminated end.
    FakePinnedTransport fake = new FakePinnedTransport();
    String padding = "s".repeat(4096);
    int count = 16_000;
    for (int i = 0; i < count; i++) {
      String cert =
          "{\"hash\":\"c"
              + i
              + "\",\"previous_hash\":\"c"
              + (i + 1)
              + "\",\"epoch\":1,\"protocol_message\":{\"message_parts\":{}},"
              + "\"signed_message\":\""
              + padding
              + "\",\"aggregate_verification_key\":\"a\",\"multi_signature\":\"m\","
              + "\"metadata\":{\"parameters\":{\"k\":1,\"m\":1,\"phi_f\":0.5}}}";
      fake.replies.put(
          "https://agg.example/certificate/c" + i,
          FakePinnedTransport.Reply.ok(cert.getBytes(StandardCharsets.UTF_8)));
    }
    // A terminated end (empty previous_hash): without the byte budget the walk fetches every
    // link and fails with "did not terminate" — a different message, so the budget assertion
    // below discriminates the fix.
    String end =
        "{\"hash\":\"c"
            + count
            + "\",\"previous_hash\":\"\",\"epoch\":1,\"protocol_message\":{\"message_parts\":{}},"
            + "\"signed_message\":\""
            + padding
            + "\",\"aggregate_verification_key\":\"a\",\"multi_signature\":\"m\","
            + "\"metadata\":{\"parameters\":{\"k\":1,\"m\":1,\"phi_f\":0.5}}}";
    fake.replies.put(
        "https://agg.example/certificate/c" + count,
        FakePinnedTransport.Reply.ok(end.getBytes(StandardCharsets.UTF_8)));
    IOException e = assertThrows(IOException.class, () -> client(fake).certificateChainRaw("c0"));
    assertTrue(e.getMessage().contains("download budget"), e.getMessage());
    assertTrue(
        fake.calls.size() < count,
        "the walk must stop at the byte budget, not fetch every link: " + fake.calls.size());
  }

  @Test
  void archiveBodiesAreStallGuarded() throws IOException {
    FakePinnedTransport fake = new FakePinnedTransport();
    fake.replies.put(
        "https://cdn.example/archive.tar.zst",
        FakePinnedTransport.Reply.ok("bytes".getBytes(StandardCharsets.UTF_8)));
    MithrilAggregatorClient downloader =
        new MithrilAggregatorClient("https://agg.example", fake, RESOLVER);
    try (InputStream body = downloader.getStream("https://cdn.example/archive.tar.zst")) {
      assertTrue(
          body instanceof StallTimeoutInputStream,
          "every streamed body must carry the no-progress stall guard: " + body.getClass());
      assertEquals("bytes", new String(body.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  // --- the stall guard itself, on a controllable clock -------------------------------------------

  @Test
  void stallGuardAbortsAfterTheBudgetWithoutProgress() {
    AtomicLong clock = new AtomicLong(1_000L);
    InputStream neverEnding =
        new InputStream() {
          @Override
          public int read() {
            return -1; // EOF without progress: the guard fires on the stalled clock, not on data
          }
        };
    StallTimeoutInputStream guarded = new StallTimeoutInputStream(neverEnding, 500L, clock::get);
    clock.set(1_000L + 501L);
    assertThrows(SocketTimeoutException.class, guarded::read);
  }

  @Test
  void stallGuardRestartsOnProgress() throws IOException {
    AtomicLong clock = new AtomicLong(0L);
    StallTimeoutInputStream guarded =
        new StallTimeoutInputStream(
            new ByteArrayInputStream("xy".getBytes(StandardCharsets.UTF_8)), 100L, clock::get);
    clock.set(90L);
    assertEquals('x', guarded.read());
    clock.set(90L + 90L); // 90 ms since the last byte: inside the restarted budget
    assertEquals('y', guarded.read());
  }
}
