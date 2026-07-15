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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * INDEX-4 (finding C5 / API-01): every bean-index HTTP + WebSocket surface must default to loopback
 * so an unauthenticated index (incl. Ogmios {@code submitTransaction}) is never exposed on all
 * interfaces by accident. Binding the wildcard address is an explicit {@code --public-bind} opt-in.
 *
 * <p>These pin the {@link BeanIndexMain.Ports#resolvedBindHost()} decision — the single seam every
 * surface's bind host now flows through (matching the WebSocket server's pre-existing loopback
 * default). Before the fix the HTTP surfaces resolved a blank host to {@code null} → wildcard bind.
 */
final class IndexBindDefaultTest {

  /** A blank {@code --bind-host} (the default) must resolve to loopback, NOT the wildcard. */
  @Test
  void blankBindHostDefaultsToLoopback() {
    BeanIndexMain.Ports ports = new BeanIndexMain.Ports(0, 0, 0, 0, 0, 0, "");
    assertEquals("127.0.0.1", ports.resolvedBindHost());
  }

  /** A {@code null} host is treated the same as blank — loopback. */
  @Test
  void nullBindHostDefaultsToLoopback() {
    BeanIndexMain.Ports ports = new BeanIndexMain.Ports(0, 0, 0, 0, 0, 0, null);
    assertEquals("127.0.0.1", ports.resolvedBindHost());
  }

  /** Wildcard exposure requires the explicit public-bind opt-in. */
  @Test
  void publicBindOptInBindsWildcard() {
    BeanIndexMain.Ports ports = new BeanIndexMain.Ports(0, 0, 0, 0, 0, 0, "", false, true);
    assertEquals("0.0.0.0", ports.resolvedBindHost());
  }

  /** An explicit host always wins — even over the public-bind opt-in. */
  @Test
  void explicitHostWinsOverPublicBind() {
    BeanIndexMain.Ports ports = new BeanIndexMain.Ports(0, 0, 0, 0, 0, 0, "192.168.1.5", false, true);
    assertEquals("192.168.1.5", ports.resolvedBindHost());
  }

  /** An explicit host is honoured without any opt-in. */
  @Test
  void explicitHostHonoured() {
    BeanIndexMain.Ports ports = new BeanIndexMain.Ports(0, 0, 0, 0, 0, 0, "10.0.0.7");
    assertEquals("10.0.0.7", ports.resolvedBindHost());
  }

  /** The shared resolver used by both {@code Ports} and the checkpoint-admin listener. */
  @Test
  void resolverHelperDefaultsLoopbackAndOptsIntoWildcard() {
    assertEquals("127.0.0.1", BeanIndexMain.resolveBindHost("", false));
    assertEquals("127.0.0.1", BeanIndexMain.resolveBindHost(null, false));
    assertEquals("0.0.0.0", BeanIndexMain.resolveBindHost("", true));
    assertEquals("example.internal", BeanIndexMain.resolveBindHost("example.internal", true));
  }
}
