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
package com.zw3rk.bean.node.forge.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.zw3rk.bean.node.forge.AdoptionStatus;
import com.zw3rk.bean.node.forge.ForgeAdoptionOracle;
import com.zw3rk.bean.node.forge.ForgeAdoptionOracle.Response;
import com.zw3rk.bean.node.forge.ForgeAdoptionOracle.Transport;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for task #150: the {@link ForgeAdoptionOracle} must <b>fail soft to {@link
 * AdoptionStatus#UNKNOWN}</b> on every failure mode — a transport error, timeout, connection reset,
 * 5xx, 429 rate-limit, or a malformed/truncated body — and must <b>never</b> emit {@link
 * AdoptionStatus#ORPHANED} for any of them. This is the whole point of the oracle: the old
 * follow-back tracker reported orphans that were not real (~0% adoption vs the true preprod 80% /
 * preview 46% / leios 7%), and a wrongly-reported ORPHANED here would re-introduce that exact
 * defect into the report / monitoring pipelines (A3/A4/D1) that depend on this component.
 *
 * <p>ORPHANED is reserved for a single, unambiguous signal: a well-formed authoritative response
 * that positively says the block is not on the settled chain (an empty Koios result / a mismatching
 * KleioScan canonical hash). Everything else is UNKNOWN.
 */
final class Regression_150_forge_adoption_oracle_fail_soft {

  private static final String HASH =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

  private static ForgeAdoptionOracle oracle(String network, Transport t) {
    // Bounded budget, zero backoff so the test is instant.
    return ForgeAdoptionOracle.forNetwork(network, t, 2, Duration.ZERO);
  }

  private static Transport fixed(Response r) {
    return request -> r;
  }

  private static Transport throwing(Exception e) {
    return request -> {
      if (e instanceof IOException io) {
        throw io;
      }
      if (e instanceof RuntimeException re) {
        throw re;
      }
      throw new IOException(e);
    };
  }

  @Test
  void everyFailureModeIsUnknownAndNeverOrphaned() {
    // Each of these is a way the old tracker's "absent ⇒ orphaned" logic would have produced a
    // false ORPHANED. All must be UNKNOWN across both oracle backends.
    record Case(String name, Transport transport) {}
    List<Case> failures =
        List.of(
            new Case("io-exception", throwing(new IOException("connection reset"))),
            new Case("interrupted", throwing(new IOException(new InterruptedException()))),
            new Case("runtime-exception", throwing(new IllegalStateException("boom"))),
            new Case("http-500", fixed(new Response(500, "internal error"))),
            new Case("http-502-html", fixed(new Response(502, "<html>Bad Gateway</html>"))),
            new Case("http-429", fixed(new Response(429, "Too Many Requests"))),
            new Case("http-503", fixed(new Response(503, "unavailable"))),
            new Case("empty-body-200", fixed(new Response(200, ""))),
            new Case("null-body-200", fixed(new Response(200, null))),
            new Case("truncated-json-200", fixed(new Response(200, "[{\"block_height\""))),
            new Case("garbage-200", fixed(new Response(200, "not json"))));

    for (String network : List.of("preprod", "preview", "leios")) {
      for (Case c : failures) {
        AdoptionStatus v = oracle(network, c.transport()).verdict(123, HASH);
        assertNotEquals(
            AdoptionStatus.ORPHANED,
            v,
            () -> "network=" + network + " case=" + c.name() + " wrongly reported ORPHANED");
        assertEquals(
            AdoptionStatus.UNKNOWN,
            v,
            () -> "network=" + network + " case=" + c.name() + " should be UNKNOWN");
      }
    }
  }

  @Test
  void onlyAWellFormedAuthoritativeAbsenceIsOrphaned() {
    // Koios: a valid empty array is the definitive "not on chain".
    assertEquals(
        AdoptionStatus.ORPHANED,
        oracle("preprod", fixed(new Response(200, "[]"))).verdict(1, HASH));
    // KleioScan: a valid canonical block whose hash differs from ours.
    String otherHash = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff";
    assertEquals(
        AdoptionStatus.ORPHANED,
        oracle("leios", fixed(new Response(200, "{\"hash\":\"" + otherHash + "\"}")))
            .verdict(1, HASH));
  }
}
