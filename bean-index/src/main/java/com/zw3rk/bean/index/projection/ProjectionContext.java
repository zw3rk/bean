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
package com.zw3rk.bean.index.projection;

import com.zw3rk.bean.index.QueryIndex;
import java.util.Objects;
import java.util.Optional;

/** Minimal shared context for projections that need network and optional index access. */
public record ProjectionContext(String network, Optional<QueryIndex> index) {

  public ProjectionContext {
    if (network == null || network.isBlank()) {
      throw new IllegalArgumentException("network must be non-empty");
    }
    index = Objects.requireNonNull(index, "index");
  }

  public static ProjectionContext of(String network) {
    return new ProjectionContext(network, Optional.empty());
  }

  public static ProjectionContext of(String network, QueryIndex index) {
    return new ProjectionContext(network, Optional.of(Objects.requireNonNull(index, "index")));
  }
}
