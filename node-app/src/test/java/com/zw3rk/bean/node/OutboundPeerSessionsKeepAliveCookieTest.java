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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** CN129: the first KeepAlive cookie is random over word16, never the old constant. */
final class OutboundPeerSessionsKeepAliveCookieTest {

  /** CN129 (+): every first cookie is a valid word16. */
  @Test
  void cn129_firstCookieIsWord16() {
    for (int i = 0; i < 10_000; i++) {
      int c = OutboundPeerSessions.firstKeepAliveCookie();
      assertTrue(c >= 0 && c <= 0xFFFF, "cookie out of word16: " + c);
    }
  }

  /** CN129 (-/regression): not a constant fingerprint; 10k draws are overwhelmingly distinct. */
  @Test
  void cn129_firstCookieIsNotConstant() {
    Set<Integer> seen = new HashSet<>();
    for (int i = 0; i < 10_000; i++) {
      seen.add(OutboundPeerSessions.firstKeepAliveCookie());
    }
    assertTrue(seen.size() > 1_000, "first cookie looks constant/low-entropy: " + seen.size());
  }
}
