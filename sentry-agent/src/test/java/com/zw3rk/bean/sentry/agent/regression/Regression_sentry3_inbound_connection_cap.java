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

import com.zw3rk.bean.sentry.protocol.SentryInbound;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/**
 * SENTRY-3 (2026-07-13 deep review §E): the inbound capture path (the sole mempool source in
 * production) was bounded only by {@link SentryInbound}'s node-sized {@code MAX_CONNECTIONS=256} and
 * could not be shed under RSS pressure — the OOM-precursor class the MemoryGovernor exists for, on
 * the uncovered inbound half of a 64 MiB-heap microVM. The inbound cap is now tier-appropriate (far
 * below 256) by default and operator-configurable so it can be sized to the memory tier.
 */
final class Regression_sentry3_inbound_connection_cap {

  @Test
  void inboundCapDefaultsFarBelowTheNodeSized256() {
    int cap = SentryConfig.fromProperties(new Properties()).inboundMaxConnections();
    assertTrue(cap < 256, "the inbound cap must be tier-appropriate, not the node-sized 256");
    assertEquals(
        SentryInbound.DEFAULT_MAX_INBOUND_CONNECTIONS,
        cap,
        "defaults to the documented tier-appropriate inbound cap");
  }

  @Test
  void inboundCapIsConfigurable() {
    Properties p = new Properties();
    p.setProperty("inbound.max.connections", "32");
    assertEquals(32, SentryConfig.fromProperties(p).inboundMaxConnections());
  }
}
