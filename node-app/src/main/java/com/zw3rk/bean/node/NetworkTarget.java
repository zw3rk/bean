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

/**
 * A Cardano network target: where to connect and which network magic to use.
 * Extracted from {@link Main} and {@link FullNodeMain} to eliminate duplication.
 */
public record NetworkTarget(String host, int port, long magic) {

  /** Resolve a named network to its default relay. */
  public static NetworkTarget resolve(String network) {
    return switch (network) {
      case "preview" -> new NetworkTarget("preview-node.play.dev.cardano.org", 3001, 2L);
      case "preprod" -> new NetworkTarget("preprod-node.play.dev.cardano.org", 3001, 1L);
      case "mainnet" -> new NetworkTarget("backbone.cardano.iog.io", 3001, 764824073L);
      default -> throw new IllegalArgumentException("unknown network: " + network);
    };
  }
}
