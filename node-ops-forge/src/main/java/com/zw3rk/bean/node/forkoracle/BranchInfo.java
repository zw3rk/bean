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
 * One side of a {@link Divergence} — a summary of the blocks a competing branch minted strictly
 * after (exclusive of) the common ancestor, up to and including its tip. Produced by {@link
 * DivergenceAnalyzer#analyze(ChainDag, String, String)}.
 *
 * @param tipHash the branch's tip hash, as passed to {@code analyze}
 * @param tipBlockNo the tip's chain height
 * @param lengthFromAnchor how many blocks lie strictly between the ancestor and the tip, inclusive
 *     of the tip — {@code 0} iff the tip IS the ancestor
 * @param poolIds the DISTINCT pool ids that issued the branch's blocks, in chain order (the
 *     ancestor's immediate child first, the tip last, deduplicated on first occurrence); empty iff
 *     {@code lengthFromAnchor == 0}
 * @param totalBodySize the summed {@link ChainBlock#bodySize()} of every block in the branch
 * @param firstSlotAfterAnchor the slot of the block immediately after the ancestor, or {@code -1}
 *     if {@code lengthFromAnchor == 0} — mirrors {@link ChainDag#bestBlockNo()}'s empty-sentinel
 *     convention rather than {@link java.util.OptionalLong}, so it composes directly with {@link
 *     BattleKind} classification (a plain {@code ==}/{@code <} check)
 */
public record BranchInfo(
    String tipHash,
    long tipBlockNo,
    int lengthFromAnchor,
    List<String> poolIds,
    long totalBodySize,
    long firstSlotAfterAnchor) {

  public BranchInfo {
    Objects.requireNonNull(tipHash, "tipHash");
    poolIds = List.copyOf(poolIds == null ? List.of() : poolIds);
  }
}
