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

/**
 * The pure graph layout, anchored on the current UTxOs.
 *
 * <p>Current UTxOs are full cards in one anchor column; confirmed history txs are small dots to the
 * left; pending activity grows to the right. A UTxO that sits <em>between</em> two transactions
 * (spent on-chain) or a foreign output is not a node — it is the EDGE between producer and
 * consumer, carrying its value (label) for hover.
 */
final class GraphLayoutTest {

  private static MempoolView.Out out(String key, long lovelace, boolean ours) {
    return new MempoolView.Out(key, "", lovelace, ours);
  }

  private static Map<String, GraphLayout.Node> byId(GraphLayout.Result r) {
    return r.nodes().stream().collect(Collectors.toMap(GraphLayout.Node::id, Function.identity()));
  }

  private static boolean hasEdge(GraphLayout.Result r, String from, String to) {
    return r.edges().stream().anyMatch(e -> e.fromId().equals(from) && e.toId().equals(to));
  }

  @Test
  void historyIsaChainOfTxDotsEndingInTheCurrentUtxoCard() {
    // tx aa (foreign input) -> aa#0 (ours, spent by bb) -> tx bb -> bb#0 (ours, current) + bb#1
    // (foreign). aa#0 sits between aa and bb, so it is the EDGE aa→bb, not a node.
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
            List.of(new GraphLayout.Utxo("bb#0", 4_000_000, 0)), List.of(txA, txB), Map.of());
    Map<String, GraphLayout.Node> n = byId(r);

    // Columns march left → right to the anchor: 🌐 → txA → txB → bb#0.
    assertEquals(0, n.get("net:src").col());
    assertEquals(1, n.get("tx:aa").col());
    assertEquals(2, n.get("tx:bb").col());
    assertEquals(3, n.get("utxo:bb#0").col(), "the current UTxO is the anchor");

    // History txs are dots; the current UTxO is a full card.
    assertTrue(n.get("tx:aa").collapsed() && n.get("tx:bb").collapsed(), "history txs are dots");
    assertFalse(n.get("utxo:bb#0").collapsed(), "the current UTxO is a full card");

    // The intermediate UTxO aa#0 is NOT a node — it is the edge aa → bb, labelled with its key.
    assertFalse(n.containsKey("utxo:aa#0"), "an intermediate UTxO collapses into the edge");
    assertTrue(
        r.edges().stream()
            .anyMatch(
                e ->
                    e.fromId().equals("tx:aa")
                        && e.toId().equals("tx:bb")
                        && e.spent()
                        && e.label().equals("aa#0")),
        "the spent intermediate UTxO is the labelled edge between the two txs");
    assertTrue(hasEdge(r, "tx:bb", "utxo:bb#0"), "tx bb creates the current UTxO card");
    assertTrue(n.containsKey("net:sink") && hasEdge(r, "tx:bb", "net:sink"), "bb#1 leaves to 🌐");
    assertTrue(r.width() > 0 && r.height() > 0, "canvas is sized");
  }

  @Test
  void allCurrentUtxosShareTheAnchorColumnRegardlessOfHistoryDepth() {
    GraphLayout.Tx t1 =
        new GraphLayout.Tx("a1", 0, false, List.of("ext#0"), List.of(out("a1#0", 6_000_000, true)));
    GraphLayout.Tx t2 =
        new GraphLayout.Tx("a2", 0, false, List.of("a1#0"), List.of(out("a2#0", 5_900_000, true)));
    GraphLayout.Result r =
        GraphLayout.of(
            List.of(
                new GraphLayout.Utxo("sh#0", 5_000_000, 0),
                new GraphLayout.Utxo("a2#0", 5_900_000, 1)),
            List.of(t1, t2),
            Map.of());
    Map<String, GraphLayout.Node> n = byId(r);

    assertEquals(
        n.get("utxo:a2#0").col(),
        n.get("utxo:sh#0").col(),
        "every current UTxO sits in the same anchor column");
    assertTrue(n.get("tx:a1").col() < n.get("utxo:a2#0").col(), "history is to the LEFT");
    assertFalse(n.containsKey("utxo:a1#0"), "the intermediate UTxO a1#0 is an edge, not a node");
    assertTrue(n.get("tx:a1").collapsed() && n.get("tx:a2").collapsed(), "history txs are dots");
  }

  @Test
  void aBranchToTheFarRightColumnIsaDirectRoute() {
    // sh#0 has no history (🌐 → sh#0) but the deep a2#0 chain pins the card column far right, so the
    // 🌐 → sh#0 branch spans multiple columns — the railroad routes it directly (one curve), not
    // through waypoints.
    GraphLayout.Tx t1 =
        new GraphLayout.Tx("a1", 0, false, List.of("ext#0"), List.of(out("a1#0", 6_000_000, true)));
    GraphLayout.Tx t2 =
        new GraphLayout.Tx("a2", 0, false, List.of("a1#0"), List.of(out("a2#0", 5_900_000, true)));
    GraphLayout.Result r =
        GraphLayout.of(
            List.of(
                new GraphLayout.Utxo("sh#0", 5_000_000, 0),
                new GraphLayout.Utxo("a2#0", 5_900_000, 1)),
            List.of(t1, t2),
            Map.of());

    GraphLayout.RoutedEdge branch =
        r.routes().stream()
            .filter(
                re -> re.edge().fromId().equals("net:src") && re.edge().toId().equals("utxo:sh#0"))
            .findFirst()
            .orElseThrow();
    assertEquals(2, branch.xs().length, "a branch routes directly source → target (no waypoints)");
    assertEquals(branch.xs().length, branch.ys().length, "every point has an x and a y");
  }

  @Test
  void aConfirmedUtxoSpentOnlyByaPendingTxStillSharesTheAnchorColumn() {
    // h1 (confirmed) produces an ours output NOT in currentUtxos (a pending tx spends it, so the
    // node's available query drops it); it must still be a card in the anchor column.
    GraphLayout.Tx h1 =
        new GraphLayout.Tx("h1", 0, false, List.of("ext#0"), List.of(out("h1#0", 9_000_000, true)));
    GraphLayout.Tx pp =
        new GraphLayout.Tx(
            "pp", 165_985, true, List.of("h1#0"), List.of(out("pp#0", 8_800_000, true)));
    GraphLayout.Result r =
        GraphLayout.of(
            List.of(new GraphLayout.Utxo("cur#0", 5_000_000, 0)), List.of(h1, pp), Map.of());
    Map<String, GraphLayout.Node> n = byId(r);

    assertTrue(n.containsKey("utxo:h1#0"), "a confirmed UTxO a pending tx spends stays a card");
    assertFalse(n.get("utxo:h1#0").collapsed(), "and is a full card, not a dot");
    assertEquals(
        n.get("utxo:cur#0").col(),
        n.get("utxo:h1#0").col(),
        "confirmed UTxOs share the anchor column even when a pending tx spends them");
    assertTrue(
        n.get("tx:pp").col() > n.get("utxo:h1#0").col(), "the pending spender is to the right");
  }

  @Test
  void pendingActivityGrowsToTheRightOfTheAnchor() {
    GraphLayout.Tx pending =
        new GraphLayout.Tx(
            "pp",
            165_985,
            true,
            List.of("cur#0"),
            List.of(out("pp#0", 2_000_000, false), out("pp#1", 2_800_000, true)));
    GraphLayout.Result r =
        GraphLayout.of(
            List.of(new GraphLayout.Utxo("cur#0", 5_000_000, 0)), List.of(pending), Map.of());
    Map<String, GraphLayout.Node> n = byId(r);

    int anchor = n.get("utxo:cur#0").col();
    assertTrue(n.get("tx:pp").col() > anchor, "a pending tx grows to the RIGHT of the anchor");
    assertTrue(n.get("utxo:pp#1").col() > anchor, "its ours output is a card further right");
    assertFalse(n.get("tx:pp").collapsed(), "a pending tx stays a full pill, not a dot");
  }

  @Test
  void aSpentInputBecomesTheLabelledEdgeIntoTheTx() {
    // dd spends a UTxO of ours (value known to the follower) that has left the unspent set: it is
    // the edge 🌐 → dd, labelled with its key, NOT a node.
    GraphLayout.Tx tx =
        new GraphLayout.Tx(
            "dd", 150_000, false, List.of("xx#0"), List.of(out("dd#0", 9_000_000, true)));
    GraphLayout.Result r =
        GraphLayout.of(
            List.of(new GraphLayout.Utxo("dd#0", 9_000_000, 0)),
            List.of(tx),
            Map.of("xx#0", 9_200_000L));
    Map<String, GraphLayout.Node> n = byId(r);

    assertFalse(n.containsKey("utxo:xx#0"), "the spent input is the edge, not a node");
    assertTrue(
        r.edges().stream()
            .anyMatch(
                e ->
                    e.fromId().equals("net:src")
                        && e.toId().equals("tx:dd")
                        && e.spent()
                        && e.label().equals("xx#0")
                        && e.value() == 9_200_000L),
        "the spent input is the labelled, valued edge into the tx");
    assertTrue(hasEdge(r, "tx:dd", "utxo:dd#0"), "dd creates the current UTxO card");
  }

  @Test
  void aCurrentUtxoWithNoKnownHistoryRootsAtTheNetwork() {
    GraphLayout.Result r =
        GraphLayout.of(List.of(new GraphLayout.Utxo("cc#0", 10_000_000, 0)), List.of(), Map.of());
    Map<String, GraphLayout.Node> n = byId(r);

    assertEquals(0, n.get("net:src").col());
    assertEquals(1, n.get("utxo:cc#0").col(), "a UTxO with no followed creator hangs off 🌐");
    assertEquals(2, r.nodes().size(), "just the network node and the UTxO card");
    assertTrue(hasEdge(r, "net:src", "utxo:cc#0"), "rooted at the network");
  }

  @Test
  void timelineLayoutLeavesCurrentUtxosAtTheirNaturalColumn() {
    // The same chain as the anchored test, but timeline mode (anchored=false): instead of pinning
    // every current UTxO to one column, each sits at the end of its own chain — sh#0 (no history)
    // hangs right off the network, a2#0 sits three columns deep.
    GraphLayout.Tx t1 =
        new GraphLayout.Tx("a1", 0, false, List.of("ext#0"), List.of(out("a1#0", 6_000_000, true)));
    GraphLayout.Tx t2 =
        new GraphLayout.Tx("a2", 0, false, List.of("a1#0"), List.of(out("a2#0", 5_900_000, true)));
    GraphLayout.Result r =
        GraphLayout.of(
            List.of(
                new GraphLayout.Utxo("sh#0", 5_000_000, 0),
                new GraphLayout.Utxo("a2#0", 5_900_000, 1)),
            List.of(t1, t2),
            Map.of(),
            false,
            List.of());
    Map<String, GraphLayout.Node> n = byId(r);

    assertEquals(1, n.get("utxo:sh#0").col(), "a historyless UTxO hangs right off the network");
    assertEquals(3, n.get("utxo:a2#0").col(), "a deep UTxO sits at the end of its chain");
    assertTrue(
        n.get("utxo:sh#0").col() != n.get("utxo:a2#0").col(),
        "timeline does NOT pin every current UTxO to one column");
  }

  private static double centreY(GraphLayout.Node node) {
    return node.y() + node.h() / 2;
  }

  @Test
  void railroadSpineIsaStraightHorizontalLine() {
    // The same self-send chain in the default (graph/railroad) layout: the network + tx backbone is
    // one flat centre line, and every current UTxO is pushed to a single far-right column.
    GraphLayout.Tx t1 =
        new GraphLayout.Tx(
            "t1",
            0,
            false,
            List.of("ext#0"),
            List.of(out("a#0", 5_000_000, true), out("chg1", 4_000_000, true)));
    GraphLayout.Tx t2 =
        new GraphLayout.Tx(
            "t2",
            0,
            false,
            List.of("chg1"),
            List.of(out("b#0", 2_000_000, true), out("chg2", 1_900_000, true)));
    GraphLayout.Tx t3 =
        new GraphLayout.Tx("t3", 0, false, List.of("chg2"), List.of(out("c#0", 1_800_000, true)));
    GraphLayout.Result r =
        GraphLayout.of(
            List.of(
                new GraphLayout.Utxo("a#0", 5_000_000, 0),
                new GraphLayout.Utxo("b#0", 2_000_000, 0),
                new GraphLayout.Utxo("c#0", 1_800_000, 0)),
            List.of(t1, t2, t3),
            Map.of());
    Map<String, GraphLayout.Node> n = byId(r);

    double spine = centreY(n.get("net:src"));
    assertEquals(spine, centreY(n.get("tx:t1")), 0.001, "tx1 sits on the spine centre line");
    assertEquals(spine, centreY(n.get("tx:t2")), 0.001, "tx2 sits on the spine centre line");
    assertEquals(spine, centreY(n.get("tx:t3")), 0.001, "the backbone is one straight line");
    int col = n.get("utxo:a#0").col();
    assertEquals(col, n.get("utxo:b#0").col(), "all current UTxOs share the far-right column");
    assertEquals(col, n.get("utxo:c#0").col());
    assertTrue(col > n.get("tx:t3").col(), "the card column is to the right of the spine");
  }

  @Test
  void railroadNestsTheBranchFanByCreatingTxColumn() {
    // With no manual drag, the branch fan nests crossing-free on BOTH sides of the spine: the UTxO
    // from the latest (rightmost) tx sits nearest the spine centre and earlier ones fan outward,
    // alternating above/below — so no two branches cross. (Ordering all on one side crosses below.)
    GraphLayout.Tx t1 =
        new GraphLayout.Tx(
            "t1",
            0,
            false,
            List.of("ext#0"),
            List.of(out("a#0", 5_000_000, true), out("chg1", 4_000_000, true)));
    GraphLayout.Tx t2 =
        new GraphLayout.Tx(
            "t2",
            0,
            false,
            List.of("chg1"),
            List.of(out("b#0", 2_000_000, true), out("chg2", 1_900_000, true)));
    GraphLayout.Tx t3 =
        new GraphLayout.Tx("t3", 0, false, List.of("chg2"), List.of(out("c#0", 1_800_000, true)));
    GraphLayout.Result r =
        GraphLayout.of(
            List.of(
                new GraphLayout.Utxo("a#0", 5_000_000, 0),
                new GraphLayout.Utxo("b#0", 2_000_000, 0),
                new GraphLayout.Utxo("c#0", 1_800_000, 0)),
            List.of(t1, t2, t3),
            Map.of());
    Map<String, GraphLayout.Node> n = byId(r);

    double spine = centreY(n.get("net:src"));
    double dA = Math.abs(centreY(n.get("utxo:a#0")) - spine); // made by t1 (leftmost) → farthest
    double dB = Math.abs(centreY(n.get("utxo:b#0")) - spine);
    double dC = Math.abs(centreY(n.get("utxo:c#0")) - spine); // made by t3 (rightmost) → nearest
    assertTrue(dC < dA && dC < dB, "the latest-tx UTxO sits nearest the spine centre");
    assertTrue(
        (centreY(n.get("utxo:a#0")) - spine) * (centreY(n.get("utxo:b#0")) - spine) < 0,
        "the fan alternates above/below the spine");
  }

  @Test
  void timelineSpineIsaStraightLine() {
    // A self-send chain: each tx spends the previous change and keeps a current UTxO. In the timeline
    // the network + tx backbone must all sit on one centre line (the change UTxOs collapse to the
    // spine edges; the kept UTxOs branch off locally), so the spine is perfectly straight.
    GraphLayout.Tx t1 =
        new GraphLayout.Tx(
            "t1",
            0,
            false,
            List.of("ext#0"),
            List.of(out("a#0", 5_000_000, true), out("chg1", 4_000_000, true)));
    GraphLayout.Tx t2 =
        new GraphLayout.Tx(
            "t2",
            0,
            false,
            List.of("chg1"),
            List.of(out("b#0", 2_000_000, true), out("chg2", 1_900_000, true)));
    GraphLayout.Tx t3 =
        new GraphLayout.Tx("t3", 0, false, List.of("chg2"), List.of(out("c#0", 1_800_000, true)));
    GraphLayout.Result r =
        GraphLayout.of(
            List.of(
                new GraphLayout.Utxo("a#0", 5_000_000, 0),
                new GraphLayout.Utxo("b#0", 2_000_000, 0),
                new GraphLayout.Utxo("c#0", 1_800_000, 0)),
            List.of(t1, t2, t3),
            Map.of(),
            false,
            List.of());
    Map<String, GraphLayout.Node> n = byId(r);

    double spine = centreY(n.get("net:src"));
    assertEquals(spine, centreY(n.get("tx:t1")), 0.001, "tx1 sits on the spine centre line");
    assertEquals(spine, centreY(n.get("tx:t2")), 0.001, "tx2 sits on the spine centre line");
    assertEquals(
        spine, centreY(n.get("tx:t3")), 0.001, "the whole tx backbone is one straight line");
    assertFalse(n.containsKey("utxo:chg1"), "spent change collapses into the spine edge");
  }

  @Test
  void timelineMakesEachForeignPaymentaLocalLeafNotaSharedSink() {
    // dd pays dd#1 to someone else. In the anchored layout that foreign output is a long edge to one
    // shared far-right 🌐 sink; in the timeline it is its own small leaf in the column next to dd.
    GraphLayout.Tx tx =
        new GraphLayout.Tx(
            "dd",
            150_000,
            false,
            List.of("ext#0"),
            List.of(out("dd#0", 4_000_000, true), out("dd#1", 1_000_000, false)));
    GraphLayout.Result r =
        GraphLayout.of(
            List.of(new GraphLayout.Utxo("dd#0", 4_000_000, 0)),
            List.of(tx),
            Map.of(),
            false,
            List.of());
    Map<String, GraphLayout.Node> n = byId(r);

    assertFalse(n.containsKey("net:sink"), "the timeline has no shared far-right sink");
    assertTrue(n.containsKey("leaf:dd#1"), "the foreign payment is its own local leaf node");
    assertEquals(
        n.get("tx:dd").col() + 1,
        n.get("leaf:dd#1").col(),
        "the payment leaf sits in the column right next to its tx");
    assertTrue(
        n.get("leaf:dd#1").collapsed() && n.get("leaf:dd#1").foreign(),
        "rendered as a small foreign dot, details on hover");
  }

  @Test
  void aDraggedManualOrderPinsTheAnchorColumnOrder() {
    // Three independent current UTxOs all land in the anchor column; a user drag-order pins their
    // vertical order to c3, c1, c2 (top → bottom), overriding the crossing-reduction sweep.
    GraphLayout.Result r =
        GraphLayout.of(
            List.of(
                new GraphLayout.Utxo("c1", 1_000_000, 0),
                new GraphLayout.Utxo("c2", 2_000_000, 0),
                new GraphLayout.Utxo("c3", 3_000_000, 0)),
            List.of(),
            Map.of(),
            true,
            List.of("utxo:c3", "utxo:c1", "utxo:c2"));
    Map<String, GraphLayout.Node> n = byId(r);

    assertEquals(
        n.get("utxo:c1").col(), n.get("utxo:c2").col(), "all current UTxOs share the anchor column");
    assertEquals(n.get("utxo:c1").col(), n.get("utxo:c3").col());
    assertTrue(n.get("utxo:c3").y() < n.get("utxo:c1").y(), "manual order: c3 is pinned above c1");
    assertTrue(n.get("utxo:c1").y() < n.get("utxo:c2").y(), "manual order: c1 is pinned above c2");
  }

  @Test
  void emptyInputProducesAnEmptyGraph() {
    GraphLayout.Result r = GraphLayout.of(List.of(), List.of(), Map.of());
    assertTrue(r.nodes().isEmpty(), "no UTxOs and no transactions => empty graph");
  }
}
