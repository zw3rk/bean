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
import com.zw3rk.bean.observability.tip.TipEventSinkV1;
import java.util.List;

/** Bitgongjakso PoolTool implementation of the neutral adopted-tip sink service. */
public final class PoolToolTipEventSinkProvider implements TipEventSinkProviderV1 {

  public static final String ID = "pooltool";
  public static final String API_KEY_OPTION = "pooltool.api-key";
  public static final String NODE_ID_OPTION = "pooltool.node-id";
  public static final String PLATFORM_OPTION = "pooltool.platform";

  @Override
  public String id() {
    return ID;
  }

  @Override
  public List<TipEventSinkV1> open(TipEventSinkContextV1 context) {
    String apiKey = context.options().get(API_KEY_OPTION);
    if (apiKey == null || apiKey.isBlank() || context.producerIds().isEmpty()) {
      return List.of();
    }
    String nodeId = context.options().getOrDefault(NODE_ID_OPTION, "");
    String platform = context.options().getOrDefault(PLATFORM_OPTION, "bean");
    return context.producerIds().stream()
        .map(
            poolId -> {
              PoolToolReporter reporter =
                  PoolToolReporter.create(apiKey, poolId, nodeId, platform, context.nodeVersion());
              return (TipEventSinkV1)
                  event ->
                      reporter.report(
                          event.blockNo(), event.slot(), event.hash(), event.adoptedAtMillis());
            })
        .toList();
  }
}
