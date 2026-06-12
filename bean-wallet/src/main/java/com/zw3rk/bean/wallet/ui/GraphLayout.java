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
 * Two placements share one idea — a <b>straight spine</b> (the network source + the confirmed-tx
 * backbone pinned to one row, so a self-send chain reads as a single flat line; spent change
 * collapses into the spine edges):
 *
 * <ul>
 *   <li><b>{@link #placeRailroad} (the graph view)</b> — every current UTxO is pushed to one
 *       far-right column, its created-edge branching out to it (the "railroad sidings"). Cards stack
 *       centred on the spine, ordered by their creating tx's column (a crossing-free nested fan)
 *       unless the user drag-reorders them. Pending activity grows to the right of that column.
 *   <li><b>{@link #placeTimeline}</b> — each leaf hangs locally, one column right of its producing
 *       tx, offset above/below the spine.
 * </ul>
 *
 * History transactions are flagged {@code collapsed} so the renderer draws them as small circles
 * (details on hover) instead of full cards. Columns come from a longest-path layering (every edge
 * runs left → right); edges route directly (a single curve, no waypoints). The caller ({@link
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
   * An edge with its routed polyline: {@code (xs[0], ys[0])} is the source right-centre and {@code
   * (xs[n-1], ys[n-1])} the target left-centre (currently always a direct two-point route, which the
   * renderer draws as one smooth curve). Carries the logical {@link Edge} for colour / value / hover.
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
        ? placeRailroad(nodes, edges, manualOrder)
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

  /**
   * The graph / railroad layout: a straight horizontal spine with the current UTxOs pushed to a
   * single far-right column. The network source + confirmed-tx backbone is pinned to one centre row,
   * so the spent-chain reads as one flat line (spent change collapses into the spine edges); every
   * current UTxO is a card in the anchor column, and its created-edge branches out to it. Cards stack
   * centred on the spine, ordered (by default) by the column of their creating tx — which nests the
   * branch fan crossing-free; a user's drag {@code manualOrder} overrides that. Pending activity
   * grows to the right of the card column; the foreign-output sink drops below. Edges route directly
   * (a single smooth curve source → target), so there are no waypoints to braid the spine.
   */
  private static Result placeRailroad(
      LinkedHashMap<String, NB> nodes, List<Edge> edges, List<String> manualOrder) {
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

    // Topological order (Kahn) — predecessors before successors.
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

    // Longest path → the deepest current UTxO fixes the single far-right card column.
    Map<String, Integer> lp = new HashMap<>();
    for (String id : nodes.keySet()) {
      lp.put(id, 0);
    }
    for (String v : topo) {
      for (String w : succ.get(v)) {
        lp.put(w, Math.max(lp.get(w), lp.get(v) + 1));
      }
    }
    boolean anyAnchor = false;
    int anchorCol = 0;
    for (Map.Entry<String, NB> e : nodes.entrySet()) {
      if (e.getValue().anchor) {
        anyAnchor = true;
        anchorCol = Math.max(anchorCol, lp.get(e.getKey()));
      }
    }

    // Columns: anchors (current UTxOs) → the one far-right column; pending grows to its right;
    // everything else (the spine) sits at its longest-path depth.
    int maxCol = 0;
    for (String v : topo) {
      NB nb = nodes.get(v);
      int base = lp.get(v);
      for (String u : preds.get(v)) {
        base = Math.max(base, nodes.get(u).col + 1);
      }
      if (anyAnchor && nb.anchor) {
        nb.col = anchorCol;
      } else if (anyAnchor && nb.pending) {
        nb.col = Math.max(base, anchorCol + 1);
      } else {
        nb.col = base;
      }
      maxCol = Math.max(maxCol, nb.col);
    }

    // Rows. The spine — the network source plus the confirmed transactions — is pinned to row 0: a
    // single straight horizontal line (the railroad main line).
    Map<String, Double> row = new HashMap<>();
    for (Map.Entry<String, NB> e : nodes.entrySet()) {
      NB nb = e.getValue();
      boolean spine =
          (nb.kind == Kind.NETWORK && e.getKey().equals(NET_SRC))
              || (nb.kind == Kind.TX && !nb.pending);
      if (spine) {
        row.put(e.getKey(), 0.0);
      }
    }

    // Current UTxO cards (the anchor column) stack vertically, CENTRED on the spine, ordered by the
    // column of their creating tx (a crossing-free nested fan) unless the user has dragged them.
    List<String> cards = new ArrayList<>();
    for (Map.Entry<String, NB> e : nodes.entrySet()) {
      NB nb = e.getValue();
      if (nb.kind == Kind.UTXO && !nb.pending) {
        cards.add(e.getKey());
      }
    }
    Map<String, Integer> producerCol = new HashMap<>();
    for (String c : cards) {
      int pc = 0;
      for (String u : preds.get(c)) {
        pc = nodes.get(u).col; // a card has exactly one producer
      }
      producerCol.put(c, pc);
    }
    if (!manualOrder.isEmpty()) {
      // Honour the user's drag order, top to bottom.
      Map<String, Integer> rank = new HashMap<>();
      for (int i = 0; i < manualOrder.size(); i++) {
        rank.put(manualOrder.get(i), i);
      }
      cards.sort(Comparator.comparingInt(id -> rank.getOrDefault(id, Integer.MAX_VALUE)));
      for (int i = 0; i < cards.size(); i++) {
        row.put(cards.get(i), i - (cards.size() - 1) / 2.0);
      }
    } else {
      // Automatic: nest the branch fan crossing-free on BOTH sides of the spine. A branch leaves the
      // spine at its producer's column, so for the fan not to cross, the cards nearest the spine must
      // come from the RIGHTMOST producers and the farthest from the leftmost (the network). Hence
      // order by producer column DESCENDING and fan outward, alternating up/down from the centre.
      // (Ordering ascending — earliest at top — nests above the spine but crosses below it.)
      cards.sort(Comparator.comparingInt(producerCol::get).reversed());
      for (int i = 0; i < cards.size(); i++) {
        int step = (i + 1) / 2;
        row.put(cards.get(i), i % 2 == 0 ? (double) step : (double) -step);
      }
    }

    // Remaining nodes (a pending tx and its outputs) follow the mean row of their already-placed
    // inputs, in topological order; the foreign-output sink drops below everything.
    for (String v : topo) {
      if (row.containsKey(v) || v.equals(NET_SINK)) {
        continue;
      }
      double sum = 0;
      int n = 0;
      for (String u : preds.get(v)) {
        Double r = row.get(u);
        if (r != null) {
          sum += r;
          n++;
        }
      }
      row.put(v, n == 0 ? 0.0 : sum / n);
    }
    if (nodes.containsKey(NET_SINK)) {
      double max = 0;
      for (double r : row.values()) {
        max = Math.max(max, r);
      }
      row.put(NET_SINK, max + 1);
    }

    double minRow = 0;
    double maxRow = 0;
    for (double r : row.values()) {
      minRow = Math.min(minRow, r);
      maxRow = Math.max(maxRow, r);
    }

    // Column widths (per-column max) → x offsets.
    double[] colW = new double[maxCol + 1];
    for (String id : nodes.keySet()) {
      colW[nodes.get(id).col] = Math.max(colW[nodes.get(id).col], width(nodes.get(id)));
    }
    double[] colX = new double[maxCol + 1];
    double cursor = MARGIN;
    for (int c = 0; c <= maxCol; c++) {
      colX[c] = cursor;
      cursor += colW[c] + COL_GAP;
    }
    double totalW = cursor - COL_GAP + MARGIN;
    double totalH = TOP + (maxRow - minRow + 1) * ROW_H + MARGIN;

    // Position: centred in its column; row mapped to a fixed y so the spine (row 0) is one line.
    Map<String, double[]> box = new HashMap<>();
    List<Node> placed = new ArrayList<>();
    for (String id : nodes.keySet()) {
      NB nb = nodes.get(id);
      int c = nb.col;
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

    // Routes: a direct curve from the source right-centre to the target left-centre.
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

  private static double width(NB nb) {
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
