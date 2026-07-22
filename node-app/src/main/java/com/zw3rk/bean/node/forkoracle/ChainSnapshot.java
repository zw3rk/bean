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
package com.zw3rk.bean.node.forkoracle;

import java.util.List;
import java.util.Objects;

/**
 * The parsed response of {@code GET /v1/chain?network=<net>&minutes=<n>} — the sentry fleet's
 * passive fork oracle's windowed view of recently observed blocks and forks. Produced by {@link
 * SentryChainClient#fetch(String, int)}; feed {@link #blocks()} to {@link ChainDag#of(List)} to
 * answer spine-membership / common-ancestor questions.
 *
 * @param network the network name the snapshot was requested for (e.g. {@code preview})
 * @param settleDepth the oracle's settle depth (blocks this deep are considered final)
 * @param blocks the observed blocks in the window, oldest-observed first (server order preserved)
 * @param forks the observed fork branches in the window
 */
public record ChainSnapshot(
    String network, int settleDepth, List<ChainBlock> blocks, List<ForkBranch> forks) {

  public ChainSnapshot {
    Objects.requireNonNull(network, "network");
    blocks = List.copyOf(blocks == null ? List.of() : blocks);
    forks = List.copyOf(forks == null ? List.of() : forks);
  }
}
