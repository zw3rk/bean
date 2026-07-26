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

import com.zw3rk.bean.observability.tip.TipEventSinkContextV1;
import com.zw3rk.bean.observability.tip.TipEventSinkProviderV1;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;

/** Executable proof that one optional provider JAR is discoverable on a retained-node classpath. */
public final class PoolToolProviderClasspathSmokeMain {

  public static final String SUCCESS = "POOLTOOL_PROVIDER_CLASSPATH_OK";

  private PoolToolProviderClasspathSmokeMain() {}

  public static void main(String[] args) {
    List<TipEventSinkProviderV1> providers =
        ServiceLoader.load(TipEventSinkProviderV1.class).stream()
            .map(ServiceLoader.Provider::get)
            .filter(provider -> provider.id().equals(PoolToolTipEventSinkProvider.ID))
            .toList();
    if (providers.size() != 1) {
      throw new IllegalStateException("expected exactly one PoolTool provider: " + providers);
    }
    if (!providers
        .getFirst()
        .open(new TipEventSinkContextV1(Map.of(), List.of("pool"), "smoke"))
        .isEmpty()) {
      throw new IllegalStateException("disabled PoolTool provider unexpectedly opened a sink");
    }
    System.out.println(SUCCESS);
  }
}
