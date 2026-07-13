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
package com.zw3rk.bean.sentry.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.sentry.protocol.PeerAddress;
import com.zw3rk.bean.sentry.protocol.PeerPool;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * SENTRY-7 (2026-07-13 deep review §E): seeds were resolved once at construction, so a long-running
 * sentry pinned its startup-time IPs — if backbone DNS rotates and PeerSharing yields nothing, the
 * follow set could not recover without a restart. A periodic re-resolution must surface a rotated /
 * new backbone IP into the pool (which dedups, so nothing already known is re-queued).
 */
final class Regression_sentry7_seed_dns_reresolution {

  private static InetAddress[] ips(String... addrs) {
    InetAddress[] out = new InetAddress[addrs.length];
    for (int i = 0; i < addrs.length; i++) {
      try {
        out[i] = InetAddress.getByName(addrs[i]); // IP literal ⇒ no DNS
      } catch (UnknownHostException e) {
        throw new AssertionError(e);
      }
    }
    return out;
  }

  @Test
  void reResolveSurfacesARotatedBackboneIp() {
    PeerPool pool = new PeerPool(1000);
    List<PeerAddress> seeds = List.of(new PeerAddress("backbone.example", 3001));

    // Startup resolution → one IP.
    Map<String, InetAddress[]> dns1 = Map.of("backbone.example", ips("10.0.0.1"));
    SentryAgent.reResolveInto(pool, seeds, dns1::get);
    assertEquals(new PeerAddress("10.0.0.1", 3001), pool.claim().orElseThrow());
    assertTrue(pool.claim().isEmpty(), "only the one resolved candidate so far");

    // DNS rotates the backbone to a new IP; a periodic re-resolve must offer it — without a restart.
    Map<String, InetAddress[]> dns2 = Map.of("backbone.example", ips("10.0.0.2"));
    SentryAgent.reResolveInto(pool, seeds, dns2::get);
    assertEquals(
        new PeerAddress("10.0.0.2", 3001),
        pool.claim().orElseThrow(),
        "a periodic re-resolve surfaces the rotated IP");
  }

  @Test
  void reResolveDedupesAlreadyKnownIps() {
    PeerPool pool = new PeerPool(1000);
    List<PeerAddress> seeds = List.of(new PeerAddress("backbone.example", 3001));
    Map<String, InetAddress[]> dns = Map.of("backbone.example", ips("10.0.0.1", "10.0.0.2"));
    SentryAgent.reResolveInto(pool, seeds, dns::get);
    SentryAgent.reResolveInto(pool, seeds, dns::get); // same IPs again — must not re-queue
    assertEquals(2, pool.knownCount(), "unchanged DNS re-resolution adds nothing new");
  }
}
