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
package com.zw3rk.bean.observability.tip;

import java.util.List;
import java.util.Map;

/**
 * Immutable version-one configuration passed to an optional tip-event sink provider.
 *
 * @param options provider-namespaced string options
 * @param producerIds configured producer identities, such as pool cold-key hashes
 * @param nodeVersion the running node's build identity
 */
public record TipEventSinkContextV1(
    Map<String, String> options, List<String> producerIds, String nodeVersion) {

  public TipEventSinkContextV1 {
    options = Map.copyOf(options == null ? Map.of() : options);
    producerIds = List.copyOf(producerIds == null ? List.of() : producerIds);
    nodeVersion = nodeVersion == null ? "unknown" : nodeVersion;
  }
}
