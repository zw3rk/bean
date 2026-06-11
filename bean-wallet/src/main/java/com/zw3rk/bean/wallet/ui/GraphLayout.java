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

import com.zw3rk.bean.wallet.state.MempoolView;
import com.zw3rk.bean.wallet.state.WalletState;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure geometry for the UTxO/transaction flow graph — no JavaFX, so it is directly unit-testable.
 *
 * <p>It turns the wallet's current UTxOs, its followed on-chain transaction history, and its
 * pending mempool transactions into a directed acyclic graph of UTxO and transaction nodes:
 *
 * <pre>
 *   [our UTxO] ─spent─▶ [tx · fee] ─created─▶ [our UTxO] ─spent─▶ [⏳ tx · fee] ─▶ [our UTxO]
 *                                                                       └─created─▶ [foreign] ─▶ 🌐
 *   🌐 ─created─▶ [our UTxO]            (UTxOs whose creating tx we never followed root at 🌐)
 *   🌐 ─spent───▶ [tx]                 (foreign inputs a tx spends come from 🌐)
 * </pre>
 *
 * The layout is <b>anchored on the current UTxOs</b>: they are all pinned to one column, their
 * (spent) history lays out to the LEFT and pending activity grows to the RIGHT. History nodes —
 * everything left of, or level with, the anchor that is not itself a current UTxO — are flagged
 * {@code collapsed} so the renderer draws them as small circles (details on hover) instead of full
 * cards, keeping the chain compact. Columns come from a longest-path layering (every edge runs left
 * → right) with the anchors forced to a common column and pending transactions forced to its right;
 * within each column, rows are ordered by a few alternating barycenter sweeps (down via
 * predecessors, up via successors), keeping the ordering with the fewest crossings. With no current
 * UTxO to anchor on, it falls back to a plain left → right longest path. The caller ({@link
 * UtxoGraphView}) only renders the placed nodes and edges here.
 */
final class GraphLayout {

  // Node sizes (px).
  static final double UTXO_W = 210;
  static final double UTXO_H = 46;
  static final double TX_W = 150;
  static final double TX_H = 40;
  static final double NET_W = 96;
  static final double NET_H = 40;
  static final double CIRCLE_D = 14; // collapsed history tx — a small dot along the line
  // Spacing (px).
  static final double COL_GAP = 78; // horizontal gap between columns (room for edges)
  static final double ROW_H = 60; // vertical pitch between node rows
  static final double MARGIN = 20; // canvas padding
  static final double TOP = 52; // headroom above the first row

  private static final String NET_SRC = "net:src";
  private static final String NET_SINK = "net:sink";

  enum Kind {
    NETWORK,
    TX,
    UTXO
  }

  /** A placed node: its kind, display strings, flags, column, and pixel box. */
  record Node(
      Kind kind,
      String id,
      String fullId,
      String title,
      String caption,
      boolean foreign,
      boolean pending,
      boolean consumed,
      boolean collapsed,
      int account, // owning wallet account (-1 if unknown / not a UTxO) — for colour-coding
      int col,
      double x,
      double y,
      double w,
      double h) {}

  /**
   * A directed edge between two node ids; {@code spent} edges are amber, created edges blue. {@code
   * value} is the lovelace flowing along it (0 when unknown) — used to width-scale Sankey edges.
   * {@code label} is the {@code "txid#ix"} of the UTxO this edge <em>represents</em> when an
   * intermediate / foreign UTxO has been collapsed into the edge (empty otherwise) — shown on
   * hover.
   */
  record Edge(String fromId, String toId, boolean spent, long value, String label) {}

  /**
   * An edge with its routed polyline: {@code (xs[i], ys[i])} from the source anchor, through any
   * virtual waypoints (so a multi-column edge flows column-by-column instead of cutting across), to
   * the target anchor. Carries the logical {@link Edge} for colour / value / hover.
   */
  record RoutedEdge(Edge edge, double[] xs, double[] ys) {}

  /** The laid-out graph plus the canvas size it needs. */
  record Result(
      List<Node> nodes, List<Edge> edges, List<RoutedEdge> routes, double width, double height) {}

  /** A transaction in the graph: confirmed (history) or pending (mempool). */
  record Tx(
      String txId, long fee, boolean pending, List<String> inputs, List<MempoolView.Out> outputs) {}

  /** One of the wallet's current unspent outputs ({@code account} = -1 if unknown). */
  record Utxo(String key, long lovelace, int account) {}

  private GraphLayout() {}

  /** Mutable holder used only while building; frozen into an immutable {@link Node}. */
  private static final class NB {
    Kind kind;
    String fullId; // tx id or utxo key (for the tooltip)
    String title;
    String caption;
    boolean foreign;
    boolean pending;
    boolean consumed; // a UTxO of ours that a tx in this view has already spent
    boolean anchor; // a current unspent UTxO — the column the whole graph is anchored on
    boolean collapsed; // history (left of the anchor): drawn as a small circle, details on hover
    boolean virtual; // a routing waypoint for a multi-column edge — not rendered as a node
    long lovelace; // utxo amount (for caption recompute)
    int account = -1; // owning account (-1 if unknown / not a current UTxO)
    int col;
  }

  /**
   * Build and lay out the graph. {@code txs} should list history (confirmed) transactions before
   * pending ones; a tx id present in both is treated as confirmed (it has left the mempool). {@code
   * knownValues} carries the lovelace of UTxOs of ours the follower has seen, so a tx's
   * already-spent inputs can be drawn as (consumed) nodes rather than collapsing into the network
   * source.
   */
  static Result of(List<Utxo> currentUtxos, List<Tx> txs, Map<String, Long> knownValues) {
    return of(currentUtxos, txs, knownValues, true, List.of());
  }

  /**
   * @param anchored {@code true} pins all current UTxOs to one column (history left, pending right);
   *     {@code false} is the timeline layout — leaves stay at their natural column next to their tx.
   * @param manualOrder card ids ({@code "utxo:key"}) the user has dragged into a fixed top-to-bottom
   *     order for the anchor column (empty = automatic ordering); only used in anchored mode.
   */
  static Result of(
      List<Utxo> currentUtxos,
      List<Tx> txs,
      Map<String, Long> knownValues,
      boolean anchored,
      List<String> manualOrder) {
    // Per-UTxO facts: who produced it, who consumes it, its value, whether it is ours.
    Map<String, String> producer =
        new HashMap<>(); // utxo key -> producer node id (tx:.. / net:src)
    Map<String, String> consumer = new HashMap<>(); // utxo key -> consuming tx node id (or absent)
    Map<String, Long> value = new HashMap<>();
    Map<String, Boolean> ours = new HashMap<>();
    Set<String> producedByPending = new HashSet<>();
    Set<String> consumedByConfirmed = new HashSet<>();
    Set<String> currentKeys = new HashSet<>();
    Map<String, Integer> accountByKey = new HashMap<>(); // current UTxO key -> owning account
    LinkedHashSet<String> keys = new LinkedHashSet<>(); // every UTxO key, in a stable order

    for (Tx t : txs) {
      String txId = "tx:" + t.txId();
      for (MempoolView.Out o : t.outputs()) {
        keys.add(o.key());
        producer.put(o.key(), txId);
        value.put(o.key(), o.lovelace());
        ours.put(o.key(), o.ours());
        if (t.pending()) {
          producedByPending.add(o.key());
        }
      }
      for (String inKey : t.inputs()) {
        keys.add(inKey);
        consumer.put(inKey, txId);
        if (!t.pending()) {
          consumedByConfirmed.add(inKey);
        }
      }
    }
    for (Utxo u : currentUtxos) {
      keys.add(u.key());
      currentKeys.add(u.key());
      accountByKey.put(u.key(), u.account());
      value.put(u.key(), u.lovelace());
      ours.put(u.key(), true);
    }
    for (String k : keys) {
      value.putIfAbsent(k, knownValues.getOrDefault(k, 0L));
      ours.putIfAbsent(k, knownValues.containsKey(k)); // the follower's known values are our UTxOs
      producer.putIfAbsent(k, NET_SRC); // no producing tx in view -> from the outside
    }

    // A UTxO is a CARD when it is a confirmed unspent UTxO of ours (the anchor column) or an
    // unspent
    // pending output of ours. Otherwise it is the EDGE between its producer and consumer — an
    // already-spent intermediate, or a foreign output leaving the wallet — with its value on hover.
    Set<String> cards = new HashSet<>();
    for (String k : keys) {
      boolean isOurs = Boolean.TRUE.equals(ours.get(k));
      boolean confirmedUnspent = !producedByPending.contains(k) && !consumedByConfirmed.contains(k);
      boolean pendingOutput = producedByPending.contains(k) && !consumer.containsKey(k);
      if (isOurs && (confirmedUnspent || pendingOutput)) {
        cards.add(k);
      }
    }

    // Nodes: a small dot per confirmed (history) tx, a full pill per pending tx, a card per card
    // UTxO.
    LinkedHashMap<String, NB> nodes = new LinkedHashMap<>();
    for (Tx t : txs) {
      nodes.computeIfAbsent(
          "tx:" + t.txId(),
          x -> {
            NB nb = new NB();
            nb.kind = Kind.TX;
            nb.fullId = t.txId();
            nb.pending = t.pending();
            nb.collapsed = !t.pending(); // confirmed history tx -> dot; pending -> full pill
            nb.title = (t.pending() ? "⏳ " : "") + "tx " + shortId(t.txId());
            nb.caption = "fee " + WalletState.formatAda(t.fee());
            return nb;
          });
    }
    for (String k : keys) {
      if (!cards.contains(k)) {
        continue;
      }
      NB nb = nodes.computeIfAbsent("utxo:" + k, x -> new NB());
      nb.kind = Kind.UTXO;
      nb.fullId = k;
      nb.lovelace = value.get(k);
      nb.foreign = false;
      nb.pending = producedByPending.contains(k);
      nb.anchor = !producedByPending.contains(k); // confirmed unspent -> the anchor column
      nb.account = accountByKey.getOrDefault(k, -1);
      nb.title = WalletState.formatAda(value.get(k));
      nb.caption = currentKeys.contains(k) ? shortId(k) : "to you";
    }

    // Edges: each UTxO links its producer to its consumer; a card keeps its node, everything else
    // collapses into the edge (its value carried for hover + Sankey width).
    List<Edge> edges = new ArrayList<>();
    boolean needNetSrc = false;
    boolean needNetSink = false;
    for (String k : keys) {
      String p = producer.get(k);
      String c = consumer.get(k); // null when unspent
      long v = value.get(k);
      if (NET_SRC.equals(p)) {
        needNetSrc = true;
      }
      if (cards.contains(k)) {
        String uid = "utxo:" + k;
        edges.add(new Edge(p, uid, false, v, "")); // producer ─created─▶ card
        if (c != null) {
          edges.add(new Edge(uid, c, true, v, "")); // a (pending) tx spends this current UTxO
        }
      } else if (c != null) {
        edges.add(new Edge(p, c, true, v, k)); // intermediate / foreign input: the UTxO IS the edge
      } else if (anchored) {
        needNetSink = true;
        edges.add(new Edge(p, NET_SINK, true, v, k)); // a foreign output leaving the wallet
      } else {
        // Timeline mode: a foreign output is a LOCAL leaf next to its producing tx (a small dot,
        // value + destination on hover) rather than a long edge to one shared far-right sink — that
        // shared sink is what fans every payment across the whole graph in the anchored layout.
        String leafId = "leaf:" + k;
        NB leaf = new NB();
        leaf.kind = Kind.UTXO;
        leaf.fullId = k;
        leaf.foreign = true;
        leaf.collapsed = true; // small dot; details on hover
        leaf.lovelace = v;
        leaf.title = WalletState.formatAda(v);
        leaf.caption = "to others";
        nodes.put(leafId, leaf);
        edges.add(new Edge(p, leafId, true, v, k));
      }
    }

    if (needNetSrc) {
      nodes.put(NET_SRC, networkNB());
    }
    if (needNetSink) {
      nodes.put(NET_SINK, networkNB());
    }
    if (nodes.isEmpty()) {
      return new Result(List.of(), List.of(), List.of(), 0, 0);
    }

    return anchored
        ? place(nodes, edges, anchored, manualOrder)
        : placeTimeline(nodes, edges);
  }

  private static NB networkNB() {
    NB nb = new NB();
    nb.kind = Kind.NETWORK;
    nb.fullId = "the network";
    nb.title = "🌐";
    nb.caption = "Network";
    return nb;
  }

  /** Assign columns (longest path), order rows (barycenter), and compute pixel boxes. */
  private static Result place(
      LinkedHashMap<String, NB> nodes,
      List<Edge> edges,
      boolean anchored,
      List<String> manualOrder) {
    // Adjacency + indegree.
    Map<String, List<String>> succ = new HashMap<>();
    Map<String, Integer> indeg = new HashMap<>();
    Map<String, List<String>> preds = new HashMap<>();
    for (String id : nodes.keySet()) {
      succ.put(id, new ArrayList<>());
      preds.put(id, new ArrayList<>());
      indeg.put(id, 0);
    }
    for (Edge e : edges) {
      succ.get(e.fromId()).add(e.toId());
      preds.get(e.toId()).add(e.fromId());
      indeg.merge(e.toId(), 1, Integer::sum);
    }

    // Topological order (Kahn) — the graph is a DAG by construction.
    List<String> topo = new ArrayList<>();
    Deque<String> queue = new ArrayDeque<>();
    Map<String, Integer> remaining = new HashMap<>(indeg);
    for (String id : nodes.keySet()) {
      if (remaining.get(id) == 0) {
        queue.add(id);
      }
    }
    while (!queue.isEmpty()) {
      String v = queue.poll();
      topo.add(v);
      for (String w : succ.get(v)) {
        if (remaining.merge(w, -1, Integer::sum) == 0) {
          queue.add(w);
        }
      }
    }
    for (String id : nodes.keySet()) {
      if (!topo.contains(id)) {
        topo.add(id); // defensive: a cycle would leave nodes out (shouldn't happen)
      }
    }

    // Longest path from the sources — a valid layering where every edge runs left → right.
    Map<String, Integer> lp = new HashMap<>();
    for (String id : nodes.keySet()) {
      lp.put(id, 0);
    }
    for (String v : topo) {
      for (String w : succ.get(v)) {
        lp.put(w, Math.max(lp.get(w), lp.get(v) + 1));
      }
    }

    // Anchor the layout on the current UTxOs: pin them all to ONE column (the deepest anchor's
    // natural depth), so their history collapses to the LEFT and pending activity grows to the
    // RIGHT. With no current UTxO to anchor on, fall back to the plain left → right longest path.
    boolean anyAnchor = false;
    int anchorCol = 0;
    for (Map.Entry<String, NB> e : nodes.entrySet()) {
      if (e.getValue().anchor) {
        anyAnchor = true;
        anchorCol = Math.max(anchorCol, lp.get(e.getKey()));
      }
    }

    // col(v): anchors → anchorCol; otherwise a valid layering (≥ each predecessor + 1, ≥ its own
    // longest path), with pending transactions forced to the right of the anchor column. Processed
    // in topological order so every predecessor's column is already final.
    int maxCol = 0;
    for (String v : topo) {
      NB nb = nodes.get(v);
      int base = lp.get(v);
      for (String u : preds.get(v)) {
        base = Math.max(base, nodes.get(u).col + 1);
      }
      if (anchored && anyAnchor && nb.anchor) {
        nb.col = anchorCol;
      } else if (anchored && anyAnchor && nb.pending) {
        nb.col = Math.max(base, anchorCol + 1);
      } else {
        // Timeline mode (or no anchor): a node sits at its natural longest-path column — every leaf
        // hangs right next to its producing tx, so a self-send chain reads as a straight spine.
        nb.col = base;
      }
      maxCol = Math.max(maxCol, nb.col);
    }

    // (collapsed is set in of(): confirmed history txs are dots, everything else full-size.)

    // Insert virtual waypoints for edges spanning more than one column, and build a routing graph
    // (real + virtual nodes, every routing edge between ADJACENT columns) — so a long edge flows
    // column-by-column instead of cutting across, and the crossing reduction below counts it
    // exactly.
    Map<String, List<String>> rsucc = new HashMap<>();
    Map<String, List<String>> rpreds = new HashMap<>();
    for (String id : nodes.keySet()) {
      rsucc.put(id, new ArrayList<>());
      rpreds.put(id, new ArrayList<>());
    }
    List<String[]> routeEdges = new ArrayList<>(); // {from, to}, all adjacent-column
    Map<Integer, List<String>> waypoints = new HashMap<>(); // logical edge index -> virtual chain
    for (int i = 0; i < edges.size(); i++) {
      Edge e = edges.get(i);
      int cu = nodes.get(e.fromId()).col;
      int cv = nodes.get(e.toId()).col;
      if (cv <= cu + 1) {
        rsucc.get(e.fromId()).add(e.toId());
        rpreds.get(e.toId()).add(e.fromId());
        routeEdges.add(new String[] {e.fromId(), e.toId()});
        continue;
      }
      String prev = e.fromId();
      List<String> chain = new ArrayList<>();
      for (int c = cu + 1; c < cv; c++) {
        String vn = "vn:" + i + ":" + c;
        NB vnb = new NB();
        vnb.virtual = true;
        vnb.col = c;
        nodes.put(vn, vnb);
        rsucc.put(vn, new ArrayList<>());
        rpreds.put(vn, new ArrayList<>());
        rsucc.get(prev).add(vn);
        rpreds.get(vn).add(prev);
        routeEdges.add(new String[] {prev, vn});
        chain.add(vn);
        prev = vn;
      }
      rsucc.get(prev).add(e.toId());
      rpreds.get(e.toId()).add(prev);
      routeEdges.add(new String[] {prev, e.toId()});
      waypoints.put(i, chain);
    }

    // Group node ids (real + virtual) by column (insertion order as the starting point).
    List<List<String>> byCol = new ArrayList<>();
    for (int c = 0; c <= maxCol; c++) {
      byCol.add(new ArrayList<>());
    }
    for (String id : nodes.keySet()) {
      byCol.get(nodes.get(id).col).add(id);
    }

    // Crossing reduction over the routing graph: alternating barycenter sweeps (down via routing
    // predecessors, up via successors), keeping the ordering with the fewest crossings.
    Map<String, Integer> nodeCol = new HashMap<>();
    for (Map.Entry<String, NB> en : nodes.entrySet()) {
      nodeCol.put(en.getKey(), en.getValue().col);
    }
    Map<String, Integer> posn = new HashMap<>();
    reindex(byCol, posn);
    List<List<String>> best = copyColumns(byCol);
    int bestCrossings = countCrossings(routeEdges, nodeCol, posn);
    for (int round = 0; round < 16; round++) {
      if (round % 2 == 0) {
        for (int c = 1; c <= maxCol; c++) {
          orderColumn(byCol.get(c), rpreds, posn);
        }
      } else {
        for (int c = maxCol - 1; c >= 0; c--) {
          orderColumn(byCol.get(c), rsucc, posn);
        }
      }
      reindex(byCol, posn);
      int crossings = countCrossings(routeEdges, nodeCol, posn);
      if (crossings < bestCrossings) {
        bestCrossings = crossings;
        best = copyColumns(byCol);
      }
    }
    byCol = best;

    // Honour a user's drag-reordered anchor column (anchored mode only): pin the listed cards to the
    // given top-to-bottom order, overriding the crossing-reduction sweep so the user can hand-sort
    // the current UTxOs; cards not listed keep their swept relative order, appended after.
    if (anchored && anyAnchor && !manualOrder.isEmpty() && anchorCol <= maxCol) {
      Map<String, Integer> rank = new HashMap<>();
      for (int i = 0; i < manualOrder.size(); i++) {
        rank.put(manualOrder.get(i), i);
      }
      byCol
          .get(anchorCol)
          .sort(Comparator.comparingInt(id -> rank.getOrDefault(id, Integer.MAX_VALUE)));
    }

    // Column widths (per-column max) → x offsets; canvas height from the tallest column.
    double[] colW = new double[maxCol + 1];
    int maxRows = 0;
    for (int c = 0; c <= maxCol; c++) {
      maxRows = Math.max(maxRows, byCol.get(c).size());
      for (String id : byCol.get(c)) {
        colW[c] = Math.max(colW[c], width(nodes.get(id)));
      }
    }
    double[] colX = new double[maxCol + 1];
    double cursor = MARGIN;
    for (int c = 0; c <= maxCol; c++) {
      colX[c] = cursor;
      cursor += colW[c] + COL_GAP;
    }
    double totalW = cursor - COL_GAP + MARGIN;
    double midY = TOP + maxRows * ROW_H / 2.0;
    double totalH = TOP + maxRows * ROW_H + MARGIN;

    // Position every node (centred in its column, each column centred vertically). Freeze the real
    // ones into the Node list; remember every box (incl. virtual waypoints) for edge routing.
    Map<String, double[]> box = new HashMap<>(); // id -> {x, y, w, h}
    List<Node> placed = new ArrayList<>();
    for (int c = 0; c <= maxCol; c++) {
      List<String> col = byCol.get(c);
      int n = col.size();
      for (int i = 0; i < n; i++) {
        String id = col.get(i);
        NB nb = nodes.get(id);
        double w = width(nb);
        double h = height(nb);
        double x = colX[c] + (colW[c] - w) / 2;
        double y = midY + (i - (n - 1) / 2.0) * ROW_H - h / 2;
        box.put(id, new double[] {x, y, w, h});
        if (!nb.virtual) {
          placed.add(
              new Node(
                  nb.kind,
                  id,
                  nb.fullId,
                  nb.title,
                  nb.caption,
                  nb.foreign,
                  nb.pending,
                  nb.consumed,
                  nb.collapsed,
                  nb.account,
                  c,
                  x,
                  y,
                  w,
                  h));
        }
      }
    }

    // Route each logical edge: source right-centre → virtual waypoint centres → target left-centre.
    List<RoutedEdge> routes = new ArrayList<>();
    for (int i = 0; i < edges.size(); i++) {
      Edge e = edges.get(i);
      double[] a = box.get(e.fromId());
      double[] b = box.get(e.toId());
      if (a == null || b == null) {
        continue;
      }
      List<Double> xs = new ArrayList<>();
      List<Double> ys = new ArrayList<>();
      xs.add(a[0] + a[2]);
      ys.add(a[1] + a[3] / 2);
      for (String vn : waypoints.getOrDefault(i, List.of())) {
        double[] p = box.get(vn);
        xs.add(p[0] + p[2] / 2);
        ys.add(p[1] + p[3] / 2);
      }
      xs.add(b[0]);
      ys.add(b[1] + b[3] / 2);
      double[] xa = new double[xs.size()];
      double[] ya = new double[ys.size()];
      for (int k = 0; k < xs.size(); k++) {
        xa[k] = xs.get(k);
        ya[k] = ys.get(k);
      }
      routes.add(new RoutedEdge(e, xa, ya));
    }
    return new Result(placed, List.copyOf(edges), routes, totalW, totalH);
  }

  /**
   * The timeline layout: a straight spine with local branches. The network + transaction backbone is
   * pinned to ONE row (a single self-send chain therefore reads as one straight horizontal line),
   * and every leaf — a current-UTxO card or a foreign-payment dot — hangs one column to the right of
   * its producing tx, offset above/below the spine. There are no long edges (every leaf is adjacent
   * to its producer), so nothing crosses the spine and there are no routing waypoints to braid it.
   */
  private static Result placeTimeline(LinkedHashMap<String, NB> nodes, List<Edge> edges) {
    // Adjacency.
    Map<String, List<String>> succ = new HashMap<>();
    Map<String, List<String>> preds = new HashMap<>();
    for (String id : nodes.keySet()) {
      succ.put(id, new ArrayList<>());
      preds.put(id, new ArrayList<>());
    }
    for (Edge e : edges) {
      succ.get(e.fromId()).add(e.toId());
      preds.get(e.toId()).add(e.fromId());
    }

    // Topological order (Kahn) — predecessors before successors, so a node's row can build on theirs.
    Map<String, Integer> indeg = new HashMap<>();
    for (String id : nodes.keySet()) {
      indeg.put(id, preds.get(id).size());
    }
    List<String> topo = new ArrayList<>();
    Deque<String> queue = new ArrayDeque<>();
    for (String id : nodes.keySet()) {
      if (indeg.get(id) == 0) {
        queue.add(id);
      }
    }
    while (!queue.isEmpty()) {
      String v = queue.poll();
      topo.add(v);
      for (String w : succ.get(v)) {
        if (indeg.merge(w, -1, Integer::sum) == 0) {
          queue.add(w);
        }
      }
    }
    for (String id : nodes.keySet()) {
      if (!topo.contains(id)) {
        topo.add(id); // defensive: a cycle (shouldn't happen) would otherwise drop nodes
      }
    }

    // Columns: longest path — every leaf hangs exactly one column right of its producer.
    Map<String, Integer> col = new HashMap<>();
    for (String id : nodes.keySet()) {
      col.put(id, 0);
    }
    int maxCol = 0;
    for (String v : topo) {
      for (String w : succ.get(v)) {
        col.put(w, Math.max(col.get(w), col.get(v) + 1));
      }
      maxCol = Math.max(maxCol, col.get(v));
    }

    // Rows. Pass 1 pins the spine (network + tx nodes): each tx inherits the row of a spine
    // predecessor (the change it spends), so a single chain stays on one line; ties stack outward.
    Map<String, Integer> row = new HashMap<>();
    Map<Integer, Set<Integer>> used = new HashMap<>();
    for (int c = 0; c <= maxCol; c++) {
      used.put(c, new HashSet<>());
    }
    for (String v : topo) {
      NB nb = nodes.get(v);
      if (nb.kind != Kind.TX && nb.kind != Kind.NETWORK) {
        continue;
      }
      int inherited = 0;
      for (String u : preds.get(v)) {
        NB pn = nodes.get(u);
        if (pn.kind == Kind.TX || pn.kind == Kind.NETWORK) {
          inherited = row.getOrDefault(u, 0);
          break;
        }
      }
      int r = nearestFreeRow(used.get(col.get(v)), inherited, true);
      row.put(v, r);
      used.get(col.get(v)).add(r);
    }
    // Pass 2: leaves hang offset from their producer's row, toward the side picked by column parity
    // (so a chain of single leaves zig-zags evenly above and below the spine rather than piling up).
    for (String v : topo) {
      NB nb = nodes.get(v);
      if (nb.kind == Kind.TX || nb.kind == Kind.NETWORK) {
        continue;
      }
      int c = col.get(v);
      int producerRow = 0;
      for (String u : preds.get(v)) {
        producerRow = row.getOrDefault(u, 0);
        break;
      }
      int r = nearestFreeRow(used.get(c), producerRow, c % 2 == 0);
      row.put(v, r);
      used.get(c).add(r);
    }

    int minRow = 0;
    int maxRow = 0;
    for (int r : row.values()) {
      minRow = Math.min(minRow, r);
      maxRow = Math.max(maxRow, r);
    }

    // Column widths (per-column max) → x offsets, exactly as the anchored layout.
    double[] colW = new double[maxCol + 1];
    for (String id : nodes.keySet()) {
      colW[col.get(id)] = Math.max(colW[col.get(id)], width(nodes.get(id)));
    }
    double[] colX = new double[maxCol + 1];
    double cursor = MARGIN;
    for (int c = 0; c <= maxCol; c++) {
      colX[c] = cursor;
      cursor += colW[c] + COL_GAP;
    }
    double totalW = cursor - COL_GAP + MARGIN;
    double totalH = TOP + (maxRow - minRow + 1) * ROW_H + MARGIN;

    // Position every node: centred in its column, its row mapped to a fixed y (the spine — row 0 —
    // lands at the same centre line in every column, so edges along it are perfectly straight).
    Map<String, double[]> box = new HashMap<>();
    List<Node> placed = new ArrayList<>();
    for (String id : nodes.keySet()) {
      NB nb = nodes.get(id);
      int c = col.get(id);
      double w = width(nb);
      double h = height(nb);
      double x = colX[c] + (colW[c] - w) / 2;
      double y = TOP + (row.get(id) - minRow) * ROW_H + (ROW_H - h) / 2;
      box.put(id, new double[] {x, y, w, h});
      placed.add(
          new Node(
              nb.kind, id, nb.fullId, nb.title, nb.caption, nb.foreign, nb.pending, nb.consumed,
              nb.collapsed, nb.account, c, x, y, w, h));
    }

    // Routes are straight: source right-centre → target left-centre (no waypoints in the timeline).
    List<RoutedEdge> routes = new ArrayList<>();
    for (Edge e : edges) {
      double[] a = box.get(e.fromId());
      double[] b = box.get(e.toId());
      if (a == null || b == null) {
        continue;
      }
      double[] xs = {a[0] + a[2], b[0]};
      double[] ys = {a[1] + a[3] / 2, b[1] + b[3] / 2};
      routes.add(new RoutedEdge(e, xs, ys));
    }
    return new Result(placed, List.copyOf(edges), routes, totalW, totalH);
  }

  /**
   * The free row nearest {@code start} in a column, searching outward; {@code preferAbove} tries the
   * smaller (upper) row first at each distance. {@code start} itself is returned when free.
   */
  private static int nearestFreeRow(Set<Integer> used, int start, boolean preferAbove) {
    if (!used.contains(start)) {
      return start;
    }
    for (int d = 1; d < 4096; d++) {
      int first = preferAbove ? start - d : start + d;
      int second = preferAbove ? start + d : start - d;
      if (!used.contains(first)) {
        return first;
      }
      if (!used.contains(second)) {
        return second;
      }
    }
    return start; // unreachable for any realistic graph
  }

  /** Record each node's index within its column. */
  private static void reindex(List<List<String>> byCol, Map<String, Integer> pos) {
    pos.clear();
    for (List<String> col : byCol) {
      for (int i = 0; i < col.size(); i++) {
        pos.put(col.get(i), i);
      }
    }
  }

  /**
   * Order a column by the MEDIAN index of each node's neighbours (the Eades–Wormald median
   * heuristic — fewer crossings than the mean); a node with no neighbours holds its position.
   */
  private static void orderColumn(
      List<String> col, Map<String, List<String>> adj, Map<String, Integer> pos) {
    Map<String, Double> key = new HashMap<>();
    for (String id : col) {
      List<Integer> ns = new ArrayList<>();
      for (String nb : adj.get(id)) {
        Integer p = pos.get(nb);
        if (p != null) {
          ns.add(p);
        }
      }
      if (ns.isEmpty()) {
        key.put(id, pos.get(id).doubleValue());
        continue;
      }
      Collections.sort(ns);
      int m = ns.size();
      key.put(id, m % 2 == 1 ? ns.get(m / 2) : (ns.get(m / 2 - 1) + ns.get(m / 2)) / 2.0);
    }
    col.sort(Comparator.comparingDouble(key::get)); // stable: ties keep their relative order
  }

  /**
   * Total crossings between adjacent columns of the routing graph (the count the sweeps minimise).
   */
  private static int countCrossings(
      List<String[]> routeEdges, Map<String, Integer> nodeCol, Map<String, Integer> pos) {
    Map<Integer, List<int[]>> byLayer = new HashMap<>();
    for (String[] e : routeEdges) {
      Integer cu = nodeCol.get(e[0]);
      Integer cv = nodeCol.get(e[1]);
      if (cu == null || cv == null || cv != cu + 1) {
        continue; // routing edges are adjacent by construction; guard defensively
      }
      byLayer
          .computeIfAbsent(cu, k -> new ArrayList<>())
          .add(new int[] {pos.get(e[0]), pos.get(e[1])});
    }
    int total = 0;
    for (List<int[]> es : byLayer.values()) {
      es.sort((a, b) -> a[0] != b[0] ? Integer.compare(a[0], b[0]) : Integer.compare(a[1], b[1]));
      for (int i = 0; i < es.size(); i++) {
        for (int j = i + 1; j < es.size(); j++) {
          if (es.get(i)[1] > es.get(j)[1]) {
            total++;
          }
        }
      }
    }
    return total;
  }

  private static List<List<String>> copyColumns(List<List<String>> byCol) {
    List<List<String>> copy = new ArrayList<>();
    for (List<String> col : byCol) {
      copy.add(new ArrayList<>(col));
    }
    return copy;
  }

  private static double width(NB nb) {
    if (nb.virtual) {
      return 0;
    }
    if (nb.collapsed) {
      return CIRCLE_D;
    }
    return switch (nb.kind) {
      case UTXO -> UTXO_W;
      case TX -> TX_W;
      case NETWORK -> NET_W;
    };
  }

  private static double height(NB nb) {
    if (nb.virtual) {
      return 0;
    }
    if (nb.collapsed) {
      return CIRCLE_D;
    }
    return switch (nb.kind) {
      case UTXO -> UTXO_H;
      case TX -> TX_H;
      case NETWORK -> NET_H;
    };
  }

  /**
   * Short hex id: the first 8 nibbles of the (possibly {@code txid#ix}) string, then an ellipsis.
   */
  static String shortId(String hexOrKey) {
    int hash = hexOrKey.indexOf('#');
    String hex = hash < 0 ? hexOrKey : hexOrKey.substring(0, hash);
    String tail = hash < 0 ? "" : hexOrKey.substring(hash);
    return (hex.length() <= 10 ? hex : hex.substring(0, 8) + "…") + tail;
  }
}
