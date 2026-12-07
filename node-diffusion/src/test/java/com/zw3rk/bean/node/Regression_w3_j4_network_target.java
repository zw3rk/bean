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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** AD160: {@code fromSpec} accepts bracketed IPv6 and validates host and port. */
final class Regression_w3_j4_network_target {

  // AD160 (+): ordinary and bracketed IPv6 specs.
  @Test
  void ordinaryAndBracketedIpv6SpecsParse() {
    NetworkTarget t = NetworkTarget.fromSpec("relay.example:3001:42");
    assertEquals("relay.example", t.host());
    assertEquals(3001, t.port());
    NetworkTarget v6 = NetworkTarget.fromSpec("[::1]:3001:42");
    assertEquals("::1", v6.host());
    assertEquals(3001, v6.port());
    assertEquals(42L, v6.magic());
  }

  // AD160 (-): empty host, out-of-range port, bare IPv6, wrong part count.
  @Test
  void malformedSpecsAreRefusedUpFront() {
    for (String bad :
        new String[] {":3001:42", "h:0:42", "h:65536:42", "h:-1:42", "::1:3001:42", "h:3001", "h"}) {
      assertThrows(IllegalArgumentException.class, () -> NetworkTarget.fromSpec(bad), bad);
    }
  }
}
