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

import java.util.Objects;

/**
 * The result of {@link DivergenceAnalyzer#analyze(ChainDag, String, String)} — WHERE two competing
 * tips split from a common ancestor (the {@code anchor*} fields), the shape of each branch, and the
 * header-level verdict on WHY they split ({@link #battle()}).
 *
 * @param anchorHash the common ancestor's hash — the fork point
 * @param anchorBlockNo the common ancestor's chain height
 * @param anchorSlot the common ancestor's slot
 * @param branchA the first tip's branch, as passed to {@code analyze}
 * @param branchB the second tip's branch
 * @param battle the classification of the two branches' first post-ancestor blocks
 */
public record Divergence(
    String anchorHash,
    long anchorBlockNo,
    long anchorSlot,
    BranchInfo branchA,
    BranchInfo branchB,
    BattleKind battle) {

  public Divergence {
    Objects.requireNonNull(anchorHash, "anchorHash");
    Objects.requireNonNull(branchA, "branchA");
    Objects.requireNonNull(branchB, "branchB");
    Objects.requireNonNull(battle, "battle");
  }
}
