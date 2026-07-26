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
package com.zw3rk.bean.node.pooltool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.observability.tip.TipEventSinkContextV1;
import com.zw3rk.bean.observability.tip.TipEventSinkProviderV1;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import org.junit.jupiter.api.Test;

final class PoolToolTipEventSinkProviderTest {

  @Test
  void serviceLoaderFindsThePoolToolProvider() {
    List<TipEventSinkProviderV1> providers =
        ServiceLoader.load(TipEventSinkProviderV1.class).stream()
            .map(ServiceLoader.Provider::get)
            .toList();

    assertTrue(
        providers.stream().anyMatch(provider -> provider.id().equals("pooltool")),
        providers::toString);
  }

  @Test
  void absentKeyOrProducerIdentityCreatesNoSink() {
    PoolToolTipEventSinkProvider provider = new PoolToolTipEventSinkProvider();

    assertEquals(
        List.of(), provider.open(new TipEventSinkContextV1(Map.of(), List.of("pool"), "version")));
    assertEquals(
        List.of(),
        provider.open(
            new TipEventSinkContextV1(
                Map.of(PoolToolTipEventSinkProvider.API_KEY_OPTION, "key"), List.of(), "version")));
  }
}
