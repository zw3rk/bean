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
import com.zw3rk.bean.wallet.state.WalletFxStore;
import com.zw3rk.bean.wallet.state.WalletState;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.CubicCurve;

/**
 * A UTxO / transaction flow graph: a left-to-right node-link diagram of the selected scope's funds.
 *
 * <pre>
 *   🌐 ─created─▶ [tx] ─▶ [our UTxO] ─spent─▶ [⏳ tx: fee] ─▶ [our UTxO]
 *                                                  └────────▶ [foreign ⟶ external]
 *   🌐 ────────────────────────────────────────▶ [⏳ tx]  (foreign inputs)
 * </pre>
 *
 * <ul>
 *   <li><b>🌐 Network</b> — the outside world: sources of foreign inputs, and the origin of the
 *       transactions that created our current UTxOs (their history is not loaded yet).
 *   <li><b>Creating tx → our UTxO</b> — the current unspent outputs grouped by the transaction that
 *       produced them.
 *   <li><b>Pending tx (amber, with fee)</b> — mempool transactions spending our UTxOs; an edge from
 *       each of our UTxOs it consumes (and from 🌐 for any foreign input), and an edge to each
 *       output it produces (ours in green, foreign in orange).
 * </ul>
 *
 * It is an alternative to the list in the Transactions view, pans inside a scroll pane, and updates
 * live from the wallet state (UTxOs + scope) and the mempool observable (pending). Multi-hop
 * history (UTxO → tx → UTxO → tx …) arrives once the wallet follows the chain.
 */
final class UtxoGraphView {

  private static final double CARD_W = 210;
  private static final double CARD_H = 46;
  private static final double TX_W = 150;
  private static final double TX_H = 34;
  private static final double NET_W = 96;
  private static final double V_GAP = 14;
  private static final double NET_X = 16;
  private static final double CREATOR_X = 150;
  private static final double UTXO_X = 350;
  private static final double PENDING_X = 640;
  private static final double OUT_X = 880;
  private static final double TOP = 56;

  // Palette.
  private static final Color EDGE_CREATED = Color.web("#93c5fd"); // blue — created by
  private static final Color EDGE_SPENT = Color.web("#f59e0b"); // amber — being spent

  private final WalletFxStore store;
  private final Pane canvas = new Pane();
  private WalletState lastState;
  private MempoolView lastMempool = MempoolView.EMPTY;

  UtxoGraphView(WalletFxStore store) {
    this.store = store;
  }

  ScrollPane build() {
    canvas.setStyle("-fx-background-color: #f4f4f6;");
    ScrollPane scroll = new ScrollPane(canvas);
    scroll.setPannable(true);
    scroll.setStyle("-fx-background: #f4f4f6; -fx-background-color: #f4f4f6;");

    store
        .stateProperty()
        .addListener(
            (o, old, s) -> {
              lastState = s;
              rebuild();
            });
    store
        .mempoolProperty()
        .addListener(
            (o, old, m) -> {
              lastMempool = m;
              rebuild();
            });
    lastState = store.current();
    lastMempool = store.mempoolProperty().get();
    rebuild();
    return scroll;
  }

  /** Recompute the node positions + edges for the current scope. */
  private void rebuild() {
    canvas.getChildren().clear();
    if (lastState == null) {
      return;
    }
    List<WalletState.UtxoEntry> utxos = new ArrayList<>(lastState.displayedUtxos());
    if (utxos.isEmpty()) {
      Label empty = new Label("No unspent outputs in this view");
      empty.setStyle("-fx-text-fill: #94a3b8; -fx-font-size: 13px;");
      empty.relocate(CREATOR_X, TOP);
      canvas.getChildren().add(empty);
      canvas.setPrefSize(420, 160);
      return;
    }

    header("🌐 Network", NET_X);
    header("Created by", CREATOR_X);
    header("Your UTxOs", UTXO_X);

    // Our current UTxOs, grouped by the transaction that created them.
    Map<String, List<WalletState.UtxoEntry>> byCreator = new LinkedHashMap<>();
    for (WalletState.UtxoEntry u : utxos) {
      byCreator.computeIfAbsent(u.txIdHex(), k -> new ArrayList<>()).add(u);
    }

    Map<String, Double> utxoY = new LinkedHashMap<>(); // our UTxO key -> vertical centre
    List<Double> creatorMids = new ArrayList<>(); // each creating-tx node's vertical centre
    double y = TOP;
    double firstCreatorMid = -1;
    double lastCreatorMid = TOP;
    for (var cluster : byCreator.entrySet()) {
      List<WalletState.UtxoEntry> group = cluster.getValue();
      double clusterTop = y;
      double clusterHeight = group.size() * (CARD_H + V_GAP);
      double mid = clusterTop + clusterHeight / 2;
      if (firstCreatorMid < 0) {
        firstCreatorMid = mid;
      }
      lastCreatorMid = mid;
      creatorMids.add(mid);
      Region creator =
          txNode("tx " + shortId(cluster.getKey()), "#2563eb", "#dbeafe", cluster.getKey());
      creator.relocate(CREATOR_X, mid - TX_H / 2);
      // 🌐 -> creating tx (its inputs/history are not loaded; treat as from the network).
      for (WalletState.UtxoEntry u : group) {
        Region node =
            utxoNode(
                WalletState.formatAda(u.lovelace()), shortId(u.txIdHex()) + "#" + u.index(), false);
        node.relocate(UTXO_X, y);
        utxoY.put(u.txIdHex() + "#" + u.index(), y + CARD_H / 2);
        edge(CREATOR_X + TX_W, mid, UTXO_X, y + CARD_H / 2, EDGE_CREATED);
        canvas.getChildren().add(node);
        y += CARD_H + V_GAP;
      }
      canvas.getChildren().add(creator);
      y += V_GAP;
    }

    // Network node (left): the origin of the creating transactions (history not loaded) and of any
    // foreign inputs the pending transactions spend.
    double netMid = (firstCreatorMid + lastCreatorMid) / 2;
    Region network = networkNode();
    network.relocate(NET_X, netMid - 20);
    for (double cm : creatorMids) {
      // edge into the creating-tx column, arriving at the creating-tx node's own centre
      edge(NET_X + NET_W, netMid, CREATOR_X, cm, EDGE_CREATED);
    }
    canvas.getChildren().add(network);

    // Pending transactions in this scope, spending our UTxOs.
    List<MempoolView.Entry> pending = new ArrayList<>();
    if (lastMempool != null) {
      for (MempoolView.Entry e : lastMempool.entries()) {
        if (relevant(e, lastState)) {
          pending.add(e);
        }
      }
    }
    double maxY = y;
    if (!pending.isEmpty()) {
      header("Pending", PENDING_X);
      header("Outputs", OUT_X);
      double py = TOP;
      for (MempoolView.Entry e : pending) {
        Region tx = txNode("⏳ " + shortId(e.txIdHex()), "#b45309", "#fef3c7", e.txIdHex());
        ((Label) ((StackPane) tx).getChildren().get(0))
            .setText("⏳ " + shortId(e.txIdHex()) + "\nfee " + WalletState.formatAda(e.fee()));
        tx.setPrefHeight(40);
        // Centre the tx on the average height of the our-UTxO inputs it spends, so the input edges
        // run roughly horizontal; keep it monotonic so successive pending txs never overlap.
        double inSum = 0;
        int inN = 0;
        for (String key : e.inputs()) {
          Double fromY = utxoY.get(key);
          if (fromY != null) {
            inSum += fromY;
            inN++;
          }
        }
        double txTop = Math.max(py, (inN > 0 ? inSum / inN : py + 20) - 20);
        tx.relocate(PENDING_X, txTop);
        double txMid = txTop + 20;
        // Inputs: our UTxOs -> tx (amber); foreign inputs -> 🌐 -> tx.
        for (String key : e.inputs()) {
          Double fromY = utxoY.get(key);
          if (fromY != null) {
            edge(UTXO_X + CARD_W, fromY, PENDING_X, txMid, EDGE_SPENT);
          } else {
            edge(NET_X + NET_W, netMid, PENDING_X, txMid, EDGE_SPENT); // foreign input from network
          }
        }
        // Outputs: ours (green) / foreign (orange), tx -> output. Centre the output stack on the tx
        // so the output edges fan out symmetrically above and below it.
        double stackH = e.outputs().size() * (CARD_H + V_GAP) - V_GAP;
        double oy = Math.max(TOP, txMid - stackH / 2);
        for (MempoolView.Out out : e.outputs()) {
          Region node =
              utxoNode(
                  WalletState.formatAda(out.lovelace()),
                  out.ours() ? "to you" : "external",
                  !out.ours());
          node.relocate(OUT_X, oy);
          edge(PENDING_X + TX_W, txMid, OUT_X, oy + CARD_H / 2, EDGE_SPENT);
          canvas.getChildren().add(node);
          oy += CARD_H + V_GAP;
        }
        canvas.getChildren().add(tx);
        py = Math.max(oy, txMid + 20 + V_GAP);
      }
      maxY = Math.max(maxY, py);
    }

    canvas.setPrefSize(OUT_X + CARD_W + 40, Math.max(maxY, TOP) + 40);
  }

  private boolean relevant(MempoolView.Entry e, WalletState s) {
    if (!e.mine()) {
      return false;
    }
    if (s.scope() == WalletState.Scope.ACCOUNT) {
      return e.accounts().contains(s.activeAccount());
    }
    return true;
  }

  private void header(String text, double x) {
    Label h = new Label(text);
    h.setStyle("-fx-font-size: 11px; -fx-font-weight: 700; -fx-text-fill: #64748b;");
    h.relocate(x, 28);
    canvas.getChildren().add(h);
  }

  /** A UTxO node: amount (bold) over a small caption. {@code foreign} tints it orange. */
  private static Region utxoNode(String amount, String caption, boolean foreign) {
    Label a = new Label(amount);
    a.setStyle("-fx-font-size: 13px; -fx-font-weight: bold; -fx-text-fill: #0f172a;");
    Label o = new Label(caption);
    o.setStyle("-fx-font-size: 10px; -fx-text-fill: #64748b; -fx-font-family: monospace;");
    VBox box = new VBox(2, a, o);
    box.setAlignment(Pos.CENTER_LEFT);
    box.setPadding(new Insets(6, 12, 6, 12));
    box.setPrefSize(CARD_W, CARD_H);
    box.setMaxSize(CARD_W, CARD_H);
    String border = foreign ? "#fb923c" : "#cbd5e1";
    String bg = foreign ? "#fff7ed" : "white";
    box.setStyle(
        "-fx-background-color: "
            + bg
            + "; -fx-background-radius: 8; -fx-border-color: "
            + border
            + "; -fx-border-radius: 8;");
    return box;
  }

  /** The 🌐 network node — the outside world (foreign sources + unloaded history). */
  private static Region networkNode() {
    Label l = new Label("🌐\nNetwork");
    l.setStyle("-fx-font-size: 12px; -fx-text-alignment: center; -fx-text-fill: #475569;");
    StackPane n = new StackPane(l);
    n.setPrefSize(NET_W, 40);
    n.setStyle(
        "-fx-background-color: #e2e8f0; -fx-background-radius: 10; -fx-border-color: #94a3b8;"
            + " -fx-border-radius: 10;");
    return n;
  }

  /** A transaction node (creating or pending): a coloured pill labelled with its short id. */
  private static Region txNode(String text, String border, String fill, String fullId) {
    Label label = new Label(text);
    label.setStyle(
        "-fx-font-size: 11px; -fx-font-family: monospace; -fx-text-fill: #0f172a;"
            + " -fx-text-alignment: center;");
    StackPane pill = new StackPane(label);
    pill.setPrefSize(TX_W, TX_H);
    pill.setMinSize(TX_W, TX_H);
    pill.setStyle(
        "-fx-background-color: "
            + fill
            + "; -fx-background-radius: 12; -fx-border-color: "
            + border
            + "; -fx-border-radius: 12; -fx-padding: 4 8;");
    Tooltip.install(pill, new Tooltip(fullId));
    return pill;
  }

  private void edge(double x1, double y1, double x2, double y2, Color color) {
    CubicCurve curve = new CubicCurve();
    curve.setStartX(x1);
    curve.setStartY(y1);
    curve.setControlX1((x1 + x2) / 2);
    curve.setControlY1(y1);
    curve.setControlX2((x1 + x2) / 2);
    curve.setControlY2(y2);
    curve.setEndX(x2);
    curve.setEndY(y2);
    curve.setStroke(color);
    curve.setStrokeWidth(1.6);
    curve.setFill(null);
    canvas.getChildren().add(curve); // added before nodes -> painted underneath
  }

  private static String shortId(String hex) {
    return hex.length() <= 10 ? hex : hex.substring(0, 8) + "…";
  }
}
