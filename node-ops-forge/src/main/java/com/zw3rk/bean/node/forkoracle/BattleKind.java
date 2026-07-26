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

/**
 * The header-level "why" behind a {@link Divergence} — {@link DivergenceAnalyzer#analyze}
 * classifies this from the two competing branches' FIRST block minted after their common ancestor.
 * This is necessarily header-level (slot + issuer only): a real tx-content diff would need a {@code
 * BlockFetch}, out of scope by design (see {@code
 * lode/plan/network-fork-visibility-and-adoption.md} Phase 3's scoping finding).
 */
public enum BattleKind {
  /**
   * Both branches' first post-ancestor block was minted for the SAME {@code slot} — a genuine
   * VRF/slot collision: two leaders were simultaneously eligible for one slot.
   */
  SLOT_BATTLE,

  /**
   * The branches' first post-ancestor blocks were minted in DIFFERENT slots — a propagation/height
   * race (one branch's block simply reached more of the network first), not a slot collision.
   */
  HEIGHT_RACE,

  /**
   * At least one branch has no block after the ancestor (that side's "tip" IS the ancestor itself),
   * so there is nothing to compare.
   */
  UNKNOWN
}
