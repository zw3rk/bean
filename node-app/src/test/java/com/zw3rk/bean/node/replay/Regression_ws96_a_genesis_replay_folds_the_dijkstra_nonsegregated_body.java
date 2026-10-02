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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerState;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * WS96 (a) — {@link GenesisStakingReplay}'s block fold ({@link MultiEraStakingReplay}) could not
 * read a CIP-176 <b>non-segregated</b> Dijkstra body. {@code SegwitBlock.transactionBodies()} fed
 * the WHOLE one-element {@code block_body} (the deployed-on-magic-164 w36 shape {@code
 * [[*block_transaction], leios_certificate/nil, peras_certificate/nil]}) through {@code
 * TxPartGrammar.items} as if it were an array of {@code transaction_body} items: each of its 3
 * top-level fields was then handed to {@code ConwayTx#decodeBody} as a "transaction body" and
 * refused ("expected major type 5 but found major type 4" for the {@code transactions} array, "...
 * 7" for the two {@code nil} certificate slots) — so a real Dijkstra block folded ZERO of its
 * actual transactions and recorded 3 σ-fold drops instead of the block's real stake effects (WS94
 * report §2, the three {@code σ DIVERGENCE: staking-replay dropped a transaction} lines logged for
 * block 86463).
 *
 * <p>Fixed by reusing the SAME reader the live follow path uses for this exact shape ({@code
 * ConwayShapedBody.of} → {@code ConwayBlockBody#decodeNonSegregated}, the Dijkstra decoder version
 * 12 — WS75's RecD-quirk-aware {@code TxPartGrammar} + WS84's indefinite-transactions-array fix —
 * both already proven against this same chain by {@code
 * Regression_ws92_conway_era_boundary_uses_conway_epoch_order}, which folds this very block through
 * the live {@code LedgerStateTracker}) instead of the segregated-only {@code TxPartGrammar.items}
 * path.
 *
 * <p>Real magic-164 data: block 4255 (slot 86463), the first Dijkstra block — the same fixture
 * {@link Regression_ws94_genesis_replay_uses_the_eras_epoch_order} already folds. That test does
 * not catch this: none of its assertions depend on block 86463's transactions (OWNER is untouched
 * by them), so it passed green with every one of them silently dropped.
 */
final class Regression_ws96_a_genesis_replay_folds_the_dijkstra_nonsegregated_body {

  private static final HexFormat HEX = HexFormat.of();

  @Test
  void aRealDijkstraBlockFoldsWithNoSigmaFoldDrops() {
    LedgerState state = new LedgerState();

    MultiEraStakingReplay.applyBlock(state, block(86_463L));

    assertTrue(
        state.sigmaFoldCensus().clean(),
        () ->
            "expected every real transaction of block 86463 to fold cleanly, but "
                + state.sigmaFoldCensus().total()
                + " were dropped: "
                + state.sigmaFoldCensus().lastReason());
  }

  /** Real magic-164 blocks, verbatim from the oracle node's ImmutableDB (the WS94 resource). */
  private static byte[] block(long slot) {
    try (var in =
        Regression_ws96_a_genesis_replay_folds_the_dijkstra_nonsegregated_body.class
            .getResourceAsStream("/leios/ws94-magic164-epoch-boundary-blocks.txt")) {
      for (String line :
          new String(
                  java.util.Objects.requireNonNull(in).readAllBytes(),
                  java.nio.charset.StandardCharsets.US_ASCII)
              .split("\n")) {
        if (line.startsWith(slot + " ")) {
          return HEX.parseHex(line.substring(line.indexOf(' ') + 1).strip());
        }
      }
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
    throw new IllegalStateException("no block at slot " + slot + " in the resource");
  }
}
