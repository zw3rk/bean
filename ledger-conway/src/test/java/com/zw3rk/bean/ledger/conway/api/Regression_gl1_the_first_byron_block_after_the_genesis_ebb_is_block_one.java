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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * GL1 (G1): at origin the fold accepts a Byron block numbered 1, the first main block after the
 * genesis EBB the projection decoder drops. The fold refused it ({@code non-contiguous block 1
 * after -1}), so a mainnet fold from genesis stopped at its first block.
 *
 * <p>The rule, ouroboros-consensus {@code 0ce94ef21} {@code
 * ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Block/EBB.hs:28}: an EBB has the
 * block number of its predecessor, so the genesis EBB is block 0 and the block after it, mainnet's
 * first main block at slot 0, is block 1. Only that block is let in: a Byron block of epoch 0 at
 * origin numbered 1. Any other number still has to follow its predecessor's.
 */
final class Regression_gl1_the_first_byron_block_after_the_genesis_ebb_is_block_one {

  // ---- fails before the fix ------------------------------------------------------------------

  /** Block 1 at origin is folded, and block 2 follows it. */
  @ParameterizedTest(name = "protocol major {0}")
  @ValueSource(ints = {0, 1})
  void aByronBlockNumberedOneIsAcceptedAtOrigin(int major) {
    ByronPrefixChain chain = new ByronPrefixChain(1L);

    chain.apply(0L, major, 0L, List.of());
    assertEquals(OptionalLong.of(1L), chain.frontier().blockNo());

    chain.apply(0L, major, 20L, List.of());
    assertEquals(OptionalLong.of(2L), chain.frontier().blockNo());
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /** Block 2 at origin is refused, and the refusal leaves the fold at origin. */
  @Test
  void aByronBlockNumberedTwoIsRefusedAtOrigin() {
    ByronPrefixChain chain = new ByronPrefixChain(2L);
    byte[] atOrigin = chain.provider().checkpoint();

    IllegalArgumentException refused =
        assertThrows(IllegalArgumentException.class, () -> chain.apply(0L, 1, 0L, List.of()));

    assertEquals("non-contiguous block 2 after -1", refused.getMessage());
    assertArrayEquals(atOrigin, chain.provider().checkpoint());
  }

  /** Block 0 at origin is folded as before. */
  @Test
  void aByronBlockNumberedZeroIsAcceptedAtOrigin() {
    ByronPrefixChain chain = new ByronPrefixChain(0L);

    chain.apply(0L, 1, 0L, List.of());

    assertEquals(OptionalLong.of(0L), chain.frontier().blockNo());
  }

  /** A Shelley block 1 at origin is no block after the genesis EBB: it is refused. */
  @Test
  void aShelleyBlockNumberedOneIsRefusedAtOrigin() {
    ByronPrefixChain chain = new ByronPrefixChain(1L);

    IllegalArgumentException refused =
        assertThrows(
            IllegalArgumentException.class,
            () -> chain.apply(1L, 2, ByronPrefixChain.SHELLEY_START, List.of()));

    assertEquals("non-contiguous block 1 after -1", refused.getMessage());
  }

  /** After the first block, block numbers follow one another: a gap of one is refused. */
  @Test
  void afterTheFirstBlockAGapIsRefused() {
    ByronPrefixChain chain = new ByronPrefixChain(0L);
    chain.apply(0L, 1, 0L, List.of());
    LedgerAccountingProvider.Block skipping = chain.block(2L, 0L, 1, 20L, List.of());

    IllegalArgumentException refused =
        assertThrows(IllegalArgumentException.class, () -> chain.apply(skipping));

    assertEquals("non-contiguous block 2 after 0", refused.getMessage());
  }
}
