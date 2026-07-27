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
package com.zw3rk.bean.sentry.protocol;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

final class SentryInboundProviderFacadeTest {

  @Test
  void productionInboundOwnsOnlyTheProviderFacade() {
    assertTrue(
        Arrays.stream(SentryInbound.class.getDeclaredFields())
            .map(field -> field.getType().getName())
            .noneMatch(
                name ->
                    name.startsWith("com.zw3rk.bean.network.protocols.relay.")
                        || name.startsWith("com.zw3rk.bean.network.protocols.leios.demo.")),
        "SentryInbound must not retain RelayServer or pre-freeze Leios implementation objects");
    assertTrue(
        Arrays.stream(SentryInbound.class.getDeclaredFields())
            .map(field -> field.getType().getName())
            .anyMatch(
                name ->
                    name.equals("com.zw3rk.bean.network.protocols.api.N2nResponderSession")));
  }
}
