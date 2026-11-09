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
package com.zw3rk.bean.network.protocols.keepalive;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** ZD149 (KeepAliveServer twin): a huge idle override must not wrap into "no deadline". */
final class Regression_zd149_keepalive_idle_overflow {

  @Test
  void hugeIdleOverridesSaturateInsteadOfWrapping() {
    assertTrue(KeepAliveServer.millisToNanos(10_000_000_000_000L) > 0);
    assertTrue(KeepAliveServer.millisToNanos(Long.MAX_VALUE) > 0);
  }

  @Test
  void ordinaryAndDisabledValuesAreUnchanged() {
    assertEquals(5_000_000L, KeepAliveServer.millisToNanos(5L));
    assertEquals(0L, KeepAliveServer.millisToNanos(0L));
    assertEquals(0L, KeepAliveServer.millisToNanos(-1L));
  }
}
