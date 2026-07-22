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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.forkoracle.SentryChainClient.Transport;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * TDD for {@link ChainDag} — a pure, in-memory prev-hash DAG over a fetched {@link ChainSnapshot}'s
 * blocks. All fixtures here are HAND-CRAFTED (deterministic, no live-data dependency) except the
 * one test that runs the DAG over the real captured {@code chain-preview.json} fixture, per
 * CLAUDE.md's synthetic-ground-truth preference: a hand-computed scenario is easier to reason about
 * than an oracle diff.
 */
final class ChainDagTest {

  private static ChainBlock block(String hash, String prevHash, long blockNo, long slot) {
    return new ChainBlock(hash, prevHash, slot, blockNo, "pool", 0L, 1, 0L, "", "");
  }

  // ---------------------------------------------------------------------------------------------
  // Linear chain: spine == every block, tip == the highest.
  // ---------------------------------------------------------------------------------------------

  @Test
  void linearChainSpineIsEveryBlockAndTipIsHighest() {
    ChainBlock b1 = block("h1", "h0", 1, 100);
    ChainBlock b2 = block("h2", "h1", 2, 110);
    ChainBlock b3 = block("h3", "h2", 3, 120);
    ChainDag dag = ChainDag.of(List.of(b1, b2, b3));

    assertEquals(Optional.of(b3), dag.bestTip());
    assertEquals(3L, dag.bestBlockNo());
    assertEquals(Set.of("h1", "h2", "h3"), dag.canonicalSpine());
    assertTrue(dag.onSpine("h1"));
    assertTrue(dag.onSpine("h2"));
    assertTrue(dag.onSpine("h3"));
  }

  // ---------------------------------------------------------------------------------------------
  // A fork: one sibling off-spine.
  // ---------------------------------------------------------------------------------------------

  @Test
  void forkedChainKeepsOnlyTheCanonicalSiblingOnSpine() {
    ChainBlock root = block("root", "genesis", 1, 100);
    ChainBlock winnerTip = block("winner", "root", 2, 110);
    ChainBlock loserTip = block("loser", "root", 2, 105); // same blockNo, lower slot → not tip
    ChainDag dag = ChainDag.of(List.of(root, winnerTip, loserTip));

    assertEquals(Optional.of(winnerTip), dag.bestTip());
    assertTrue(dag.onSpine("root"));
    assertTrue(dag.onSpine("winner"));
    assertFalse(dag.onSpine("loser"));
  }

  // ---------------------------------------------------------------------------------------------
  // Common ancestor of two branch tips.
  // ---------------------------------------------------------------------------------------------

  @Test
  void commonAncestorOfTwoBranchTipsIsTheForkPoint() {
    ChainBlock root = block("root", "genesis", 1, 100);
    ChainBlock branchA1 = block("a1", "root", 2, 110);
    ChainBlock branchA2 = block("a2", "a1", 3, 120);
    ChainBlock branchB1 = block("b1", "root", 2, 111);
    ChainDag dag = ChainDag.of(List.of(root, branchA1, branchA2, branchB1));

    assertEquals(Optional.of("root"), dag.commonAncestor("a2", "b1"));
    // Same-hash query: the ancestor of a hash with itself is itself.
    assertEquals(Optional.of("a2"), dag.commonAncestor("a2", "a2"));
  }

  @Test
  void commonAncestorIsEmptyWhenTheBranchesShareNothingInTheWindow() {
    // Two chains whose roots are NOT in the window (dangling prevHash on both sides) — no shared
    // hash is ever reachable within the fetched window.
    ChainBlock a1 = block("a1", "outside-a", 1, 100);
    ChainBlock b1 = block("b1", "outside-b", 1, 100);
    ChainDag dag = ChainDag.of(List.of(a1, b1));

    assertEquals(Optional.empty(), dag.commonAncestor("a1", "b1"));
  }

  // ---------------------------------------------------------------------------------------------
  // Empty DAG.
  // ---------------------------------------------------------------------------------------------

  @Test
  void emptyDagHasNoTipAndBlockNoNegativeOne() {
    ChainDag dag = ChainDag.of(List.of());

    assertEquals(Optional.empty(), dag.bestTip());
    assertEquals(-1L, dag.bestBlockNo());
    assertEquals(Set.of(), dag.canonicalSpine());
    assertFalse(dag.onSpine("anything"));
    assertEquals(Optional.empty(), dag.block("anything"));
  }

  // ---------------------------------------------------------------------------------------------
  // A dangling prevHash: the spine walk stops cleanly at the window's edge.
  // ---------------------------------------------------------------------------------------------

  @Test
  void danglingPrevHashStopsTheSpineWalkCleanly() {
    // "tip"'s prevHash ("nowhere") is never in the window — the walk must include "tip" itself
    // and then stop, not throw or loop.
    ChainBlock tip = block("tip", "nowhere", 1, 100);
    ChainDag dag = ChainDag.of(List.of(tip));

    assertEquals(Optional.of(tip), dag.bestTip());
    assertEquals(Set.of("tip"), dag.canonicalSpine());
    assertTrue(dag.onSpine("tip"));
    assertFalse(dag.onSpine("nowhere"));
    assertEquals(Optional.empty(), dag.block("nowhere"));
  }

  // ---------------------------------------------------------------------------------------------
  // The real, live-captured fixture: non-empty spine ending at the max-blockNo block.
  // ---------------------------------------------------------------------------------------------

  private static final class CannedTransport implements Transport {
    private final String body;

    CannedTransport(String body) {
      this.body = body;
    }

    @Override
    public String get(URI uri, Map<String, String> headers) {
      return body;
    }
  }

  private static String loadFixture(String name) {
    try (InputStream in = ChainDagTest.class.getResourceAsStream("/forkoracle/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing test fixture: " + name);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Test
  void realFixtureYieldsANonEmptySpineEndingAtTheMaxBlockNoBlock() throws Exception {
    SentryChainClient client =
        new SentryChainClient(
            "https://sentry-api.kalxas.com",
            "Basic x",
            new CannedTransport(loadFixture("chain-preview.json")));
    ChainSnapshot snapshot = client.fetch("preview", 30);

    ChainDag dag = ChainDag.of(snapshot.blocks());

    assertFalse(dag.canonicalSpine().isEmpty());
    long expectedMaxBlockNo =
        snapshot.blocks().stream().mapToLong(ChainBlock::blockNo).max().orElseThrow();
    assertEquals(expectedMaxBlockNo, dag.bestBlockNo());
    assertTrue(dag.bestTip().isPresent());
    assertTrue(dag.onSpine(dag.bestTip().orElseThrow().hash()));
  }
}
