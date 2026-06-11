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
 * within a column, nodes are ordered by their predecessors' average row (a barycenter pass) to
 * reduce crossings. With no current UTxO to anchor on, it falls back to a plain left → right
 * longest path. The caller ({@link UtxoGraphView}) only renders the placed nodes and edges here.
 */
final class GraphLayout {

  // Node sizes (px).
  static final double UTXO_W = 210;
  static final double UTXO_H = 46;
  static final double TX_W = 150;
  static final double TX_H = 40;
  static final double NET_W = 96;
  static final double NET_H = 40;
  static final double CIRCLE_D = 20; // collapsed history node (spent tx / spent output)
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
      int col,
      double x,
      double y,
      double w,
      double h) {}

  /**
   * A directed edge between two node ids; {@code spent} edges are amber, created edges blue. {@code
   * value} is the lovelace flowing along it (0 when unknown, e.g. a foreign input amount we never
   * observed) — used to width-scale edges in the Sankey rendering.
   */
  record Edge(String fromId, String toId, boolean spent, long value) {}

  /** The laid-out graph plus the canvas size it needs. */
  record Result(List<Node> nodes, List<Edge> edges, double width, double height) {}

  /** A transaction in the graph: confirmed (history) or pending (mempool). */
  record Tx(
      String txId, long fee, boolean pending, List<String> inputs, List<MempoolView.Out> outputs) {}

  /** One of the wallet's current unspent outputs. */
  record Utxo(String key, long lovelace) {}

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
    LinkedHashMap<String, NB> nodes = new LinkedHashMap<>();
    List<Edge> edges = new ArrayList<>();

    Set<String> producedByTx = new HashSet<>(); // utxo keys created by a tx we know
    Set<String> consumedByTx = new HashSet<>(); // utxo keys spent by a tx we know
    Set<String> producedByPendingTx =
        new HashSet<>(); // outputs of pending txs — pending, not anchor
    Set<String> consumedByConfirmedTx = new HashSet<>(); // spent on-chain — mid-history, not anchor

    // 1. Transaction nodes + their output UTxO nodes (tx ─created─▶ output).
    for (Tx t : txs) {
      String txId = "tx:" + t.txId();
      nodes.computeIfAbsent(
          txId,
          k -> {
            NB nb = new NB();
            nb.kind = Kind.TX;
            nb.fullId = t.txId();
            nb.pending = t.pending();
            nb.title = (t.pending() ? "⏳ " : "") + "tx " + shortId(t.txId());
            nb.caption = "fee " + WalletState.formatAda(t.fee());
            return nb;
          });
      List<MempoolView.Out> outs = t.outputs();
      for (int i = 0; i < outs.size(); i++) {
        MempoolView.Out o = outs.get(i);
        String uid = "utxo:" + o.key();
        producedByTx.add(o.key());
        if (t.pending()) {
          producedByPendingTx.add(o.key());
        }
        NB nb = nodes.computeIfAbsent(uid, k -> new NB());
        nb.kind = Kind.UTXO;
        nb.fullId = o.key();
        nb.lovelace = o.lovelace();
        nb.foreign = !o.ours();
        nb.pending = t.pending();
        nb.title = WalletState.formatAda(o.lovelace());
        nb.caption = o.ours() ? "to you" : "external";
        edges.add(new Edge(txId, uid, false, o.lovelace())); // created
      }
    }

    // 2. Current UTxOs (always ours): ensure a node and prefer the identifying txid#ix caption.
    for (Utxo u : currentUtxos) {
      String uid = "utxo:" + u.key();
      NB nb = nodes.computeIfAbsent(uid, k -> new NB());
      nb.kind = Kind.UTXO;
      nb.fullId = u.key();
      nb.lovelace = u.lovelace();
      nb.foreign = false;
      nb.title = WalletState.formatAda(u.lovelace());
      nb.caption = shortId(u.key());
    }

    // 3. Inputs. A UTxO we already have a node for (a current UTxO or another tx's output) is spent
    // straight into the tx. An input that is ours but already spent (so it left the unspent set) is
    // materialised as a consumed node rooted at the network. Anything else is a foreign input.
    boolean needNetSrc = false;
    for (Tx t : txs) {
      String txId = "tx:" + t.txId();
      for (String inKey : t.inputs()) {
        consumedByTx.add(inKey);
        if (!t.pending()) {
          consumedByConfirmedTx.add(inKey);
        }
        String uid = "utxo:" + inKey;
        if (nodes.containsKey(uid)) {
          edges.add(new Edge(uid, txId, true, nodes.get(uid).lovelace)); // spent
          continue;
        }
        Long known = knownValues.get(inKey);
        if (known != null) {
          long value = known;
          NB nb = new NB();
          nb.kind = Kind.UTXO;
          nb.fullId = inKey;
          nb.lovelace = value;
          nb.consumed = true;
          nb.title = WalletState.formatAda(value);
          nb.caption = "spent · " + shortId(inKey);
          nodes.put(uid, nb);
          needNetSrc = true;
          edges.add(new Edge(NET_SRC, uid, false, value)); // its own creator was not followed
          edges.add(new Edge(uid, txId, true, value)); // spent into this tx
        } else {
          needNetSrc = true;
          edges.add(new Edge(NET_SRC, txId, true, 0)); // foreign input (amount unknown to us)
        }
      }
    }

    // 4. Current UTxOs whose creating tx we never followed root at the network.
    for (Utxo u : currentUtxos) {
      if (!producedByTx.contains(u.key())) {
        needNetSrc = true;
        edges.add(
            new Edge(NET_SRC, "utxo:" + u.key(), false, u.lovelace())); // created by the outside
      }
    }

    // 5. Foreign outputs that nothing in our view spends flow out to the network sink.
    boolean needNetSink = false;
    for (Map.Entry<String, NB> e : nodes.entrySet()) {
      NB nb = e.getValue();
      if (nb.kind == Kind.UTXO && nb.foreign && !consumedByTx.contains(nb.fullId)) {
        needNetSink = true;
        edges.add(new Edge(e.getKey(), NET_SINK, true, nb.lovelace)); // leaves the wallet
      }
    }

    // Anchor = every CONFIRMED unspent UTxO of ours: an ours output not produced by a pending tx
    // and not yet consumed on-chain. A pending tx spending it does NOT disqualify it (it is still
    // confirmed-unspent) — so all such UTxOs share one column even when the node's available-UTxO
    // query has already dropped the ones a pending tx spends. Pending outputs stay to the right.
    for (NB nb : nodes.values()) {
      if (nb.kind == Kind.UTXO
          && !nb.foreign
          && !producedByPendingTx.contains(nb.fullId)
          && !consumedByConfirmedTx.contains(nb.fullId)) {
        nb.anchor = true;
      }
    }

    if (needNetSrc) {
      nodes.put(NET_SRC, networkNB());
    }
    if (needNetSink) {
      nodes.put(NET_SINK, networkNB());
    }
    if (nodes.isEmpty()) {
      return new Result(List.of(), List.of(), 0, 0);
    }

    return place(nodes, edges);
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
  private static Result place(LinkedHashMap<String, NB> nodes, List<Edge> edges) {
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
      if (anyAnchor && nb.anchor) {
        nb.col = anchorCol;
      } else if (anyAnchor && nb.pending) {
        nb.col = Math.max(base, anchorCol + 1);
      } else {
        nb.col = base;
      }
      maxCol = Math.max(maxCol, nb.col);
    }

    // Collapse history — everything left of (or level with) the anchor that is not itself a current
    // UTxO — into a small circle (details on hover). Network and pending nodes stay full-size.
    for (NB nb : nodes.values()) {
      nb.collapsed = anyAnchor && nb.kind != Kind.NETWORK && !nb.anchor && nb.col <= anchorCol;
    }

    // Group node ids by column, preserving insertion order, then order each column by the average
    // row of its predecessors (barycenter) to reduce crossings.
    List<List<String>> byCol = new ArrayList<>();
    for (int c = 0; c <= maxCol; c++) {
      byCol.add(new ArrayList<>());
    }
    for (String id : nodes.keySet()) {
      byCol.get(nodes.get(id).col).add(id);
    }
    Map<String, Double> row = new HashMap<>();
    for (int c = 0; c <= maxCol; c++) {
      List<String> col = byCol.get(c);
      if (c > 0) {
        Map<String, Integer> insertion = new HashMap<>();
        for (int i = 0; i < col.size(); i++) {
          insertion.put(col.get(i), i);
        }
        col.sort(
            Comparator.<String>comparingDouble(id -> barycenter(id, preds.get(id), row, insertion))
                .thenComparingInt(insertion::get));
      }
      for (int i = 0; i < col.size(); i++) {
        row.put(col.get(i), (double) i);
      }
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

    // Freeze into immutable placed nodes (centre each node in its column, each column vertically).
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
                c,
                x,
                y,
                w,
                h));
      }
    }
    return new Result(placed, List.copyOf(edges), totalW, totalH);
  }

  /** Mean assigned row of a node's predecessors (those in earlier columns are already placed). */
  private static double barycenter(
      String id, List<String> ps, Map<String, Double> row, Map<String, Integer> insertion) {
    double sum = 0;
    int n = 0;
    for (String p : ps) {
      Double r = row.get(p);
      if (r != null) {
        sum += r;
        n++;
      }
    }
    return n == 0 ? insertion.get(id) : sum / n;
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
