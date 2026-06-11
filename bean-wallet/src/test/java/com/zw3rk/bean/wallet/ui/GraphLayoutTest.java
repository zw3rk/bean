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
