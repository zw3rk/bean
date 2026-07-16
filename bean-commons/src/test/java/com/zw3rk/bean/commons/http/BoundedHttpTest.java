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
package com.zw3rk.bean.commons.http;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.commons.http.BoundedHttp.BoundedBodySubscriber;
import com.zw3rk.bean.commons.http.BoundedHttp.BoundedHttpException;
import com.zw3rk.bean.commons.http.BoundedHttp.HostResolver;
import com.zw3rk.bean.commons.http.BoundedHttp.Policy;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** Positive and negative tests for {@link BoundedHttp} — SSRF, redirect and body-size policy. */
final class BoundedHttpTest {

  private static Policy policy(String... hosts) {
    return new Policy(
        Set.of(hosts), 1_000_000, Duration.ofSeconds(5), Duration.ofSeconds(30), 3);
  }

  /** A resolver that returns fixed addresses for a host, regardless of DNS. */
  private static HostResolver fixed(InetAddress... addrs) {
    return host -> addrs;
  }

  private static InetAddress addr(String literal) {
    try {
      return InetAddress.getByName(literal);
    } catch (UnknownHostException e) {
      throw new AssertionError(e);
    }
  }

  // --- validateEndpoint: positive --------------------------------------------------------------

  @Test
  void acceptsHttpsAllowedHostResolvingToPublicAddress() throws Exception {
    BoundedHttp http =
        new BoundedHttp(policy("cdn.example.com"), fixed(addr("93.184.216.34")));
    // No exception == accepted.
    http.validateEndpoint(URI.create("https://cdn.example.com/artifact/snapshot"));
  }

  @Test
  void acceptsPublicIpv6() throws Exception {
    BoundedHttp http = new BoundedHttp(policy("cdn.example.com"), fixed(addr("2606:2800:220:1::1")));
    http.validateEndpoint(URI.create("https://cdn.example.com/x"));
  }

  // --- validateEndpoint: negative --------------------------------------------------------------

  @Test
  void rejectsNonHttpsScheme() {
    BoundedHttp http = new BoundedHttp(policy("cdn.example.com"), fixed(addr("93.184.216.34")));
    assertThrows(
        BoundedHttpException.class,
        () -> http.validateEndpoint(URI.create("http://cdn.example.com/x")));
    assertThrows(
        BoundedHttpException.class,
        () -> http.validateEndpoint(URI.create("ftp://cdn.example.com/x")));
    assertThrows(
        BoundedHttpException.class,
        () -> http.validateEndpoint(URI.create("file:///etc/passwd")));
  }

  @Test
  void rejectsHostNotOnAllowList() {
    BoundedHttp http = new BoundedHttp(policy("cdn.example.com"), fixed(addr("93.184.216.34")));
    assertThrows(
        BoundedHttpException.class,
        () -> http.validateEndpoint(URI.create("https://evil.example.org/x")));
  }

  @Test
  void rejectsLoopbackResolvedAddress() {
    BoundedHttp http = new BoundedHttp(policy("cdn.example.com"), fixed(addr("127.0.0.1")));
    assertThrows(
        BoundedHttpException.class,
        () -> http.validateEndpoint(URI.create("https://cdn.example.com/x")));
  }

  @Test
  void rejectsCloudMetadataLinkLocalAddress() {
    // 169.254.169.254 — the classic SSRF cloud-metadata target (IPv4 link-local).
    BoundedHttp http = new BoundedHttp(policy("cdn.example.com"), fixed(addr("169.254.169.254")));
    assertThrows(
        BoundedHttpException.class,
        () -> http.validateEndpoint(URI.create("https://cdn.example.com/latest/meta-data")));
  }

  @Test
  void rejectsSiteLocalPrivateAddress() {
    for (String p : new String[] {"10.0.0.5", "172.16.3.4", "192.168.1.1"}) {
      BoundedHttp http = new BoundedHttp(policy("cdn.example.com"), fixed(addr(p)));
      assertThrows(
          BoundedHttpException.class,
          () -> http.validateEndpoint(URI.create("https://cdn.example.com/x")),
          "should reject private " + p);
    }
  }

  @Test
  void rejectsAnyLocalAddress() {
    BoundedHttp http4 = new BoundedHttp(policy("cdn.example.com"), fixed(addr("0.0.0.0")));
    assertThrows(
        BoundedHttpException.class,
        () -> http4.validateEndpoint(URI.create("https://cdn.example.com/x")));
    BoundedHttp http6 = new BoundedHttp(policy("cdn.example.com"), fixed(addr("::")));
    assertThrows(
        BoundedHttpException.class,
        () -> http6.validateEndpoint(URI.create("https://cdn.example.com/x")));
  }

  @Test
  void rejectsIpv6UniqueLocalAndMulticast() {
    BoundedHttp ula = new BoundedHttp(policy("cdn.example.com"), fixed(addr("fd00::1")));
    assertThrows(
        BoundedHttpException.class,
        () -> ula.validateEndpoint(URI.create("https://cdn.example.com/x")));
    BoundedHttp fc = new BoundedHttp(policy("cdn.example.com"), fixed(addr("fc00::1")));
    assertThrows(
        BoundedHttpException.class,
        () -> fc.validateEndpoint(URI.create("https://cdn.example.com/x")));
    BoundedHttp mc = new BoundedHttp(policy("cdn.example.com"), fixed(addr("ff02::1")));
    assertThrows(
        BoundedHttpException.class,
        () -> mc.validateEndpoint(URI.create("https://cdn.example.com/x")));
  }

  @Test
  void rejectsMixedResolutionWhereAnyAddressIsBlocked() {
    // DNS-rebinding / mixed-answer: one public + one loopback must still be rejected.
    BoundedHttp http =
        new BoundedHttp(
            policy("cdn.example.com"), fixed(addr("93.184.216.34"), addr("127.0.0.1")));
    assertThrows(
        BoundedHttpException.class,
        () -> http.validateEndpoint(URI.create("https://cdn.example.com/x")));
  }

  @Test
  void rejectsHostThatDoesNotResolve() {
    HostResolver failing =
        host -> {
          throw new UnknownHostException(host);
        };
    BoundedHttp http = new BoundedHttp(policy("cdn.example.com"), failing);
    assertThrows(
        BoundedHttpException.class,
        () -> http.validateEndpoint(URI.create("https://cdn.example.com/x")));
  }

  @Test
  void rejectsHostResolvingToNoAddresses() {
    BoundedHttp http = new BoundedHttp(policy("cdn.example.com"), fixed());
    assertThrows(
        BoundedHttpException.class,
        () -> http.validateEndpoint(URI.create("https://cdn.example.com/x")));
  }

  // --- redirect re-validation ------------------------------------------------------------------

  @Test
  void followsRedirectToAllowedPublicHost() throws Exception {
    BoundedHttp http =
        new BoundedHttp(
            new Policy(
                Set.of("a.example.com", "b.example.com"),
                1_000,
                Duration.ofSeconds(5),
                Duration.ofSeconds(5),
                3),
            fixed(addr("93.184.216.34")));
    URI target = http.validateRedirect(URI.create("https://a.example.com/x"), "https://b.example.com/y");
    assertEquals("https://b.example.com/y", target.toString());
  }

  @Test
  void rejectsRedirectToBlockedHostOrAddress() {
    BoundedHttp http = new BoundedHttp(policy("a.example.com"), fixed(addr("127.0.0.1")));
    // Redirect to a host that is allow-listed but resolves to loopback (SSRF via redirect).
    assertThrows(
        BoundedHttpException.class,
        () -> http.validateRedirect(URI.create("https://a.example.com/x"), "https://a.example.com/y"));
    // Redirect to a plaintext / off-list host.
    BoundedHttp http2 = new BoundedHttp(policy("a.example.com"), fixed(addr("93.184.216.34")));
    assertThrows(
        BoundedHttpException.class,
        () -> http2.validateRedirect(URI.create("https://a.example.com/x"), "http://a.example.com/y"));
    assertThrows(
        BoundedHttpException.class,
        () -> http2.validateRedirect(URI.create("https://a.example.com/x"), "https://evil.example.org/y"));
  }

  @Test
  void rejectsMissingRedirectLocation() {
    BoundedHttp http = new BoundedHttp(policy("a.example.com"), fixed(addr("93.184.216.34")));
    assertThrows(
        BoundedHttpException.class,
        () -> http.validateRedirect(URI.create("https://a.example.com/x"), null));
  }

  // --- isBlockedAddress unit ---------------------------------------------------------------------

  @Test
  void isBlockedAddressClassifiesEachClass() {
    assertTrue(BoundedHttp.isBlockedAddress(addr("127.0.0.1")));
    assertTrue(BoundedHttp.isBlockedAddress(addr("::1")));
    assertTrue(BoundedHttp.isBlockedAddress(addr("0.0.0.0")));
    assertTrue(BoundedHttp.isBlockedAddress(addr("169.254.169.254")));
    assertTrue(BoundedHttp.isBlockedAddress(addr("10.1.2.3")));
    assertTrue(BoundedHttp.isBlockedAddress(addr("192.168.0.1")));
    assertTrue(BoundedHttp.isBlockedAddress(addr("172.31.255.255")));
    assertTrue(BoundedHttp.isBlockedAddress(addr("224.0.0.1")));
    assertTrue(BoundedHttp.isBlockedAddress(addr("fd12:3456::1")));
    assertTrue(BoundedHttp.isBlockedAddress(addr("ff02::1")));
    // Public addresses are not blocked.
    assertFalse(BoundedHttp.isBlockedAddress(addr("93.184.216.34")));
    assertFalse(BoundedHttp.isBlockedAddress(addr("8.8.8.8")));
    assertFalse(BoundedHttp.isBlockedAddress(addr("2606:2800:220:1::1")));
  }

  // --- bounded body subscriber -----------------------------------------------------------------

  /** A no-op subscription that records cancellation. */
  private static final class RecordingSubscription implements Flow.Subscription {
    final AtomicBoolean cancelled = new AtomicBoolean();

    @Override
    public void request(long n) {}

    @Override
    public void cancel() {
      cancelled.set(true);
    }
  }

  @Test
  void boundedSubscriberAssemblesBodyUnderTheCap() throws Exception {
    BoundedBodySubscriber sub = new BoundedBodySubscriber(16);
    RecordingSubscription s = new RecordingSubscription();
    sub.onSubscribe(s);
    sub.onNext(List.of(ByteBuffer.wrap(new byte[] {1, 2, 3})));
    sub.onNext(List.of(ByteBuffer.wrap(new byte[] {4, 5})));
    sub.onComplete();
    byte[] body = getNow(sub.getBody());
    assertArrayEquals(new byte[] {1, 2, 3, 4, 5}, body);
    assertFalse(s.cancelled.get());
  }

  @Test
  void boundedSubscriberAcceptsExactlyTheCap() throws Exception {
    BoundedBodySubscriber sub = new BoundedBodySubscriber(4);
    sub.onSubscribe(new RecordingSubscription());
    sub.onNext(List.of(ByteBuffer.wrap(new byte[] {1, 2, 3, 4})));
    sub.onComplete();
    assertEquals(4, getNow(sub.getBody()).length);
  }

  @Test
  void boundedSubscriberCancelsAndFailsWhenOverTheCap() {
    BoundedBodySubscriber sub = new BoundedBodySubscriber(4);
    RecordingSubscription s = new RecordingSubscription();
    sub.onSubscribe(s);
    // First chunk fits; the second pushes the total over 4.
    sub.onNext(List.of(ByteBuffer.wrap(new byte[] {1, 2, 3})));
    sub.onNext(List.of(ByteBuffer.wrap(new byte[] {4, 5})));
    assertTrue(s.cancelled.get(), "subscription should be cancelled on overflow");
    ExecutionException ex =
        assertThrows(ExecutionException.class, () -> getNow(sub.getBody()));
    assertTrue(ex.getCause() instanceof BoundedHttpException);
  }

  @Test
  void boundedSubscriberRejectsSingleOversizeChunk() {
    BoundedBodySubscriber sub = new BoundedBodySubscriber(3);
    RecordingSubscription s = new RecordingSubscription();
    sub.onSubscribe(s);
    sub.onNext(List.of(ByteBuffer.wrap(new byte[] {1, 2, 3, 4, 5, 6})));
    assertTrue(s.cancelled.get());
    assertThrows(ExecutionException.class, () -> getNow(sub.getBody()));
  }

  // --- policy validation -----------------------------------------------------------------------

  @Test
  void policyRejectsInvalidArguments() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new Policy(Set.of("h"), 0, Duration.ofSeconds(1), Duration.ofSeconds(1), 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> new Policy(Set.of("h"), 10, Duration.ZERO, Duration.ofSeconds(1), 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> new Policy(Set.of("h"), 10, Duration.ofSeconds(1), Duration.ofSeconds(1), -1));
  }

  @Test
  void emptyAllowListRejectsEveryHost() {
    BoundedHttp http = new BoundedHttp(policy(), fixed(addr("93.184.216.34")));
    assertThrows(
        BoundedHttpException.class,
        () -> http.validateEndpoint(URI.create("https://anything.example.com/x")));
  }

  private static byte[] getNow(CompletionStage<byte[]> stage)
      throws InterruptedException, ExecutionException, TimeoutException {
    return stage.toCompletableFuture().get(2, TimeUnit.SECONDS);
  }
}
