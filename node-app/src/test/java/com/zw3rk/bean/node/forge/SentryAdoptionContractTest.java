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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.zw3rk.bean.node.forkoracle.SentryChainClient;
import com.zw3rk.bean.node.forkoracle.SentryChainClient.Transport;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Repository-boundary characterization for the passive sentry adoption analysis. This is
 * Bitgongjakso-bound evidence over a Kalxas window, not active zw3rk running-node fork choice.
 */
final class SentryAdoptionContractTest {

  private static String fixture(String name) {
    try (InputStream in =
        SentryAdoptionContractTest.class.getResourceAsStream("/contracts/kalxas-chain/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing contract fixture " + name);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static SentryAdoptionOracle oracle(String json) {
    SentryChainClient client =
        new SentryChainClient(
            "https://sentry-api.kalxas.com", "Basic fixture", (uri, headers) -> json);
    return new SentryAdoptionOracle("preview", client, 30);
  }

  @Test
  void forkedWindowMapsSettledSpineAndLoserWithoutChangingActiveForkChoice() {
    SentryAdoptionOracle oracle = oracle(fixture("forked.json"));

    assertEquals(
        AdoptionStatus.ADOPTED,
        oracle.verdict(100, "0000000000000000000000000000000000000000000000000000000000000000"));
    assertEquals(
        AdoptionStatus.ORPHANED,
        oracle.verdict(101, "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"));
    assertEquals(
        AdoptionStatus.UNKNOWN,
        oracle.verdict(102, "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"));
    assertEquals(
        AdoptionStatus.UNKNOWN,
        oracle.verdict(103, "3333333333333333333333333333333333333333333333333333333333333333"));
  }

  @Test
  void absentFromBoundedWindowIsUnknownNeverFalseOrphaned() {
    AdoptionStatus status = oracle(fixture("linear.json")).verdict(1, "c".repeat(64));

    assertEquals(AdoptionStatus.UNKNOWN, status);
    assertNotEquals(AdoptionStatus.ORPHANED, status);
  }

  @Test
  void emptyWindowAndMalformedResponseFailSoftToUnknown() {
    assertEquals(
        AdoptionStatus.UNKNOWN, oracle(fixture("empty.json")).verdict(100, "0".repeat(64)));
    assertEquals(AdoptionStatus.UNKNOWN, oracle("{").verdict(100, "0".repeat(64)));
  }

  @Test
  void timeoutAndNon200FailureAreMemoizedAndFailSoftToUnknown() {
    for (String reason : new String[] {"HTTP 502", "request timed out"}) {
      AtomicInteger calls = new AtomicInteger();
      Transport transport =
          new Transport() {
            @Override
            public String get(URI uri, Map<String, String> headers) throws IOException {
              calls.incrementAndGet();
              throw new IOException(reason);
            }
          };
      SentryChainClient client =
          new SentryChainClient("https://sentry-api.kalxas.com", "Basic fixture", transport);
      SentryAdoptionOracle oracle = new SentryAdoptionOracle("preview", client, 30);

      assertEquals(AdoptionStatus.UNKNOWN, oracle.verdict(100, "0".repeat(64)));
      assertEquals(AdoptionStatus.UNKNOWN, oracle.verdict(101, "a".repeat(64)));
      assertEquals(1, calls.get(), "passive failure is cached and cannot manufacture a verdict");
    }
  }
}
