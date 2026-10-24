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
import com.zw3rk.bean.node.mithril.MithrilFetchPolicy.ValidatedFetch;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Hermetic harness for the aggregator-client fetch path: a fake {@link PinnedTransport} serving
 * scripted replies while recording the exact address each hop was dialled at.
 */
final class FakePinnedTransport implements PinnedTransport {

  record Call(ValidatedFetch target, InetAddress dial) {}

  record Reply(int status, Map<String, List<String>> headers, byte[] body) {
    static Reply ok(byte[] body) {
      return new Reply(200, Map.of(), body);
    }

    static Reply redirect(String location) {
      return new Reply(302, Map.of("Location", List.of(location)), new byte[0]);
    }
  }

  final List<Call> calls = new ArrayList<>();
  final Map<String, Reply> replies = new HashMap<>();

  @Override
  public Response open(
      ValidatedFetch target, InetAddress dial, Duration connectTimeout, Duration readTimeout) {
    calls.add(new Call(target, dial));
    Reply reply = replies.get(target.uri().toString());
    if (reply == null) {
      throw new IllegalStateException("no fake reply for " + target.uri());
    }
    return new Response(reply.status(), reply.headers(), new ByteArrayInputStream(reply.body()));
  }
}

/** <b>CON-19</b>: the fetch path must dial the checked address — one DNS lookup, pinned. */
final class Regression_con19_mithril_pinned_fetch {

  private static final InetAddress CHECKED;
  private static final InetAddress REBOUND;

  static {
    try {
      CHECKED = InetAddress.getByName("93.184.216.34");
      REBOUND = InetAddress.getByName("198.51.100.9");
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void dialsTheCheckedAddressNotAFreshResolution() throws IOException {
    // A hostile DNS flips its answer between the policy check and the connect (low TTL): the
    // first lookup says public, the second says another public address the attacker observes.
    AtomicInteger lookups = new AtomicInteger();
    HostResolver flipFlop =
        host -> new InetAddress[][] {{CHECKED}, {REBOUND}}[Math.min(lookups.getAndIncrement(), 1)];
    FakePinnedTransport fake = new FakePinnedTransport();
    fake.replies.put(
        "https://cdn.example/object",
        FakePinnedTransport.Reply.ok("{}".getBytes(StandardCharsets.UTF_8)));
    MithrilAggregatorClient client =
        new MithrilAggregatorClient("https://agg.example", fake, flipFlop);

    client.getBytes("https://cdn.example/object");

    assertEquals(1, lookups.get(), "one hop performs exactly one DNS lookup");
    assertEquals(1, fake.calls.size());
    assertEquals(
        CHECKED,
        fake.calls.get(0).dial(),
        "the dial must go to the checked address, not a fresh resolution");
  }

  @Test
  void redirectHopsAreRevalidatedBeforeDialling() {
    HostResolver resolver =
        host -> {
          if (host.equals("evil.example")) {
            return new InetAddress[] {InetAddress.getByName("10.0.0.1")};
          }
          return new InetAddress[] {CHECKED};
        };
    FakePinnedTransport fake = new FakePinnedTransport();
    fake.replies.put(
        "https://agg.example/artifact",
        FakePinnedTransport.Reply.redirect("https://evil.example/x"));
    MithrilAggregatorClient client =
        new MithrilAggregatorClient("https://agg.example", fake, resolver);

    IOException e =
        assertThrows(IOException.class, () -> client.getBytes("https://agg.example/artifact"));
    assertTrue(e.getMessage().contains("non-public address"), e.getMessage());
    assertEquals(1, fake.calls.size(), "the evil hop must never be dialled");
  }

  @Test
  void hostHeaderNamesTheOriginalHost() {
    ValidatedFetch standard =
        new ValidatedFetch(
            URI.create("https://cdn.example/o"), "cdn.example", 443, List.of(CHECKED));
    assertEquals("cdn.example", PinnedHttpsTransport.hostHeader(standard));
    ValidatedFetch customPort =
        new ValidatedFetch(
            URI.create("https://cdn.example:8443/o"), "cdn.example", 8443, List.of(CHECKED));
    assertEquals("cdn.example:8443", PinnedHttpsTransport.hostHeader(customPort));
  }

  @Test
  void closedPortDialProvesTheSocketGoesToThePinnedAddress() throws IOException {
    // "pinned.test" does not resolve; if the transport resolved the hostname it would fail with
    // UnknownHost. A refusal from the (closed) pinned IP proves the dial went to the address.
    int closed;
    try (var socket = new java.net.ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      closed = socket.getLocalPort();
    }
    ValidatedFetch target =
        new ValidatedFetch(
            URI.create("https://pinned.test:" + closed + "/object"),
            "pinned.test",
            closed,
            List.of(InetAddress.getByName("127.0.0.1")));
    PinnedHttpsTransport transport = new PinnedHttpsTransport();
    // A refusal proves the TCP dial reached the pinned IP. Resolving the unresolvable hostname
    // "pinned.test" would fail with UnknownHostException instead.
    assertThrows(
        java.net.ConnectException.class,
        () ->
            transport.open(
                target,
                InetAddress.getByName("127.0.0.1"),
                Duration.ofSeconds(5),
                Duration.ofSeconds(5)),
        "the dial must target the pinned address, not resolve the hostname");
  }

  @Test
  void validateCarriesEveryCheckedAddress() throws IOException {
    // Two public unicast addresses: the documentation range REBOUND would be filtered by
    // SEC-F-4's isPublicUnicast, leaving one address.
    HostResolver two =
        host ->
            new InetAddress[] {
              InetAddress.getByName("93.184.216.34"), InetAddress.getByName("1.1.1.1")
            };
    ValidatedFetch target =
        MithrilFetchPolicy.validate(URI.create("https://cdn.example:8443/o"), two);
    assertEquals("cdn.example", target.host());
    assertEquals(8443, target.port());
    assertEquals(2, target.addresses().size());
  }
}
