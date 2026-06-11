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
package com.zw3rk.bean.wallet.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.wallet.state.MempoolView;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** The pure graph layout: longest-path columns, network roots/sinks, and a balanced canvas. */
final class GraphLayoutTest {

  private static MempoolView.Out out(String key, long lovelace, boolean ours) {
    return new MempoolView.Out(key, "", lovelace, ours);
  }

  private static Map<String, GraphLayout.Node> byId(GraphLayout.Result r) {
    return r.nodes().stream().collect(Collectors.toMap(GraphLayout.Node::id, Function.identity()));
  }

  @Test
  void laysOutAMultiHopChainLeftToRight() {
    // tx aa (foreign input) -> aa#0 (ours) -> spent by tx bb -> bb#0 (ours, current) + bb#1
    // (foreign)
    GraphLayout.Tx txA =
        new GraphLayout.Tx(
            "aa", 200_000, false, List.of("ext#0"), List.of(out("aa#0", 5_000_000, true)));
    GraphLayout.Tx txB =
        new GraphLayout.Tx(
            "bb",
            170_000,
            false,
            List.of("aa#0"),
            List.of(out("bb#0", 4_000_000, true), out("bb#1", 800_000, false)));
    GraphLayout.Result r =
        GraphLayout.of(
            List.of(new GraphLayout.Utxo("bb#0", 4_000_000)), List.of(txA, txB), Map.of());

    Map<String, GraphLayout.Node> n = byId(r);
    // The chain marches strictly rightwards: 🌐 → txA → aa#0 → txB → bb#0.
    assertEquals(0, n.get("net:src").col(), "network source is the leftmost column");
    assertEquals(1, n.get("tx:aa").col());
    assertEquals(2, n.get("utxo:aa#0").col());
    assertEquals(3, n.get("tx:bb").col());
    assertEquals(4, n.get("utxo:bb#0").col(), "the current UTxO sits at the end of the chain");
    // The foreign output leaves the wallet into a network sink.
    assertTrue(n.containsKey("net:sink"), "foreign output flows to a network sink");
    assertTrue(n.get("net:sink").col() > n.get("utxo:bb#1").col(), "sink is to the right of it");

    // Edge semantics: inputs are 'spent' (amber), outputs are 'created' (blue).
    assertTrue(
        r.edges().stream()
            .anyMatch(e -> e.fromId().equals("utxo:aa#0") && e.toId().equals("tx:bb") && e.spent()),
        "spending aa#0 into tx bb is a spent edge");
    assertTrue(
        r.edges().stream()
            .anyMatch(
                e -> e.fromId().equals("tx:bb") && e.toId().equals("utxo:bb#0") && !e.spent()),
        "tx bb creating bb#0 is a created edge");
    assertTrue(r.width() > 0 && r.height() > 0, "canvas is sized");

    // The current UTxO is a full node; its (spent) history collapses to circles.
    assertFalse(n.get("utxo:bb#0").collapsed(), "the current UTxO stays a full node");
    assertTrue(n.get("tx:aa").collapsed(), "an upstream spent tx collapses to a circle");
    assertTrue(n.get("utxo:aa#0").collapsed(), "an intermediate spent UTxO collapses to a circle");
  }

  @Test
  void allCurrentUtxosShareTheAnchorColumnRegardlessOfHistoryDepth() {
    // One current UTxO with no history (roots at the network) and one at the end of a 2-hop chain.
    GraphLayout.Tx t1 =
        new GraphLayout.Tx("a1", 0, false, List.of("ext#0"), List.of(out("a1#0", 6_000_000, true)));
    GraphLayout.Tx t2 =
        new GraphLayout.Tx("a2", 0, false, List.of("a1#0"), List.of(out("a2#0", 5_900_000, true)));
    GraphLayout.Result r =
        GraphLayout.of(
            List.of(
                new GraphLayout.Utxo("sh#0", 5_000_000), new GraphLayout.Utxo("a2#0", 5_900_000)),
            List.of(t1, t2),
            Map.of());
    Map<String, GraphLayout.Node> n = byId(r);

    int deep = n.get("utxo:a2#0").col();
    int shallow = n.get("utxo:sh#0").col();
    assertEquals(deep, shallow, "every current UTxO sits in the same anchor column");
    assertTrue(n.get("tx:a1").col() < deep, "history lays out to the LEFT of the anchor column");
    assertTrue(n.get("tx:a1").collapsed() && n.get("utxo:a1#0").collapsed(), "history collapses");
    assertFalse(n.get("utxo:a2#0").collapsed(), "current UTxOs are not collapsed");
    assertFalse(n.get("utxo:sh#0").collapsed(), "current UTxOs are not collapsed");
  }

  @Test
  void aConfirmedUtxoSpentOnlyByaPendingTxStillSharesTheAnchorColumn() {
    // h1 (confirmed) produces an ours output NOT in currentUtxos (the node's available query drops
    // it because a pending tx spends it); pp (pending) spends it. It must still anchor — same
    // column
    // as a plain current UTxO — and the pending spender sits to its right.
    GraphLayout.Tx h1 =
        new GraphLayout.Tx("h1", 0, false, List.of("ext#0"), List.of(out("h1#0", 9_000_000, true)));
    GraphLayout.Tx pp =
        new GraphLayout.Tx(
            "pp", 165_985, true, List.of("h1#0"), List.of(out("pp#0", 8_800_000, true)));
    GraphLayout.Result r =
        GraphLayout.of(
            List.of(new GraphLayout.Utxo("cur#0", 5_000_000)), List.of(h1, pp), Map.of());
    Map<String, GraphLayout.Node> n = byId(r);

    assertFalse(n.get("utxo:h1#0").collapsed(), "a confirmed UTxO is a full anchor, not collapsed");
    assertEquals(
        n.get("utxo:cur#0").col(),
        n.get("utxo:h1#0").col(),
        "confirmed UTxOs share the anchor column even when a pending tx spends them");
    assertTrue(
        n.get("tx:pp").col() > n.get("utxo:h1#0").col(), "the pending spender is to the right");
  }

  @Test
  void pendingActivityGrowsToTheRightOfTheAnchor() {
    // A current UTxO spent by a pending tx → the pending tx + its outputs sit right of the anchor.
    GraphLayout.Tx pending =
        new GraphLayout.Tx(
            "pp",
            165_985,
            true,
            List.of("cur#0"),
            List.of(out("pp#0", 2_000_000, false), out("pp#1", 2_800_000, true)));
    GraphLayout.Result r =
        GraphLayout.of(
            List.of(new GraphLayout.Utxo("cur#0", 5_000_000)), List.of(pending), Map.of());
    Map<String, GraphLayout.Node> n = byId(r);

    int anchor = n.get("utxo:cur#0").col();
    assertTrue(n.get("tx:pp").col() > anchor, "a pending tx grows to the RIGHT of the anchor");
    assertTrue(n.get("utxo:pp#1").col() > anchor, "its outputs grow further right");
    assertFalse(n.get("tx:pp").collapsed(), "pending nodes stay full-size, not collapsed");
    assertFalse(n.get("utxo:pp#1").collapsed(), "pending outputs stay full-size");
  }

  @Test
  void aSpentInputIsDrawnAsAConsumedNodeNotCollapsedIntoTheNetwork() {
    // A followed tx spends a UTxO of ours that has already left the unspent set; we still know its
    // value (the follower saw it), so it must appear as a consumed node feeding the tx.
    GraphLayout.Tx tx =
        new GraphLayout.Tx(
            "dd", 150_000, false, List.of("xx#0"), List.of(out("dd#0", 9_000_000, true)));
    GraphLayout.Result r =
        GraphLayout.of(
            List.of(new GraphLayout.Utxo("dd#0", 9_000_000)),
            List.of(tx),
            Map.of("xx#0", 9_200_000L));
    Map<String, GraphLayout.Node> n = byId(r);

    GraphLayout.Node spent = n.get("utxo:xx#0");
    assertTrue(spent != null && spent.consumed(), "the spent input is a consumed UTxO node");
    assertEquals(1, spent.col(), "rooted at the network (its own creator was not followed)");
    assertTrue(
        r.edges().stream()
            .anyMatch(e -> e.fromId().equals("utxo:xx#0") && e.toId().equals("tx:dd") && e.spent()),
        "the consumed UTxO is spent into the tx");
  }

  @Test
  void aCurrentUtxoWithNoKnownHistoryRootsAtTheNetwork() {
    GraphLayout.Result r =
        GraphLayout.of(List.of(new GraphLayout.Utxo("cc#0", 10_000_000)), List.of(), Map.of());
    Map<String, GraphLayout.Node> n = byId(r);

    assertEquals(0, n.get("net:src").col());
    assertEquals(
        1, n.get("utxo:cc#0").col(), "a UTxO with no followed creator hangs off the network");
    assertEquals(2, r.nodes().size(), "just the network node and the UTxO");
    assertTrue(
        r.edges().stream()
            .anyMatch(e -> e.fromId().equals("net:src") && e.toId().equals("utxo:cc#0")),
        "rooted at the network");
  }

  @Test
  void emptyInputProducesAnEmptyGraph() {
    GraphLayout.Result r = GraphLayout.of(List.of(), List.of(), Map.of());
    assertTrue(r.nodes().isEmpty(), "no UTxOs and no transactions => empty graph");
  }
}
