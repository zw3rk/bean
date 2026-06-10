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
 *   [creating tx]  ──created──▶  [UTxO: amount]  ──spending──▶  [pending tx]
 * </pre>
 *
 * <ul>
 *   <li><b>Creating transactions</b> (left) — the transactions that produced the current unspent
 *       outputs (grouped by the UTxO's creating tx id).
 *   <li><b>UTxOs</b> (centre) — the scope's current unspent outputs (amount + origin).
 *   <li><b>Pending transactions</b> (right) — mempool transactions that are now spending some of
 *       those UTxOs (amber), with an edge from each UTxO they consume.
 * </ul>
 *
 * Edges are coloured by relationship (blue = created, amber = being spent) and the diagram pans
 * inside a scroll pane. It is an alternative to the list in the Transactions view, and updates live
 * from the wallet state (UTxOs + scope) and the mempool observable (pending).
 */
final class UtxoGraphView {

  private static final double CARD_W = 230;
  private static final double CARD_H = 46;
  private static final double TX_W = 150;
  private static final double V_GAP = 14;
  private static final double COL_CREATOR_X = 24;
  private static final double COL_UTXO_X = COL_CREATOR_X + TX_W + 90;
  private static final double COL_PENDING_X = COL_UTXO_X + CARD_W + 90;
  private static final double TOP = 56;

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
    scroll.setFitToWidth(false);
    scroll.setFitToHeight(false);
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
      empty.relocate(COL_CREATOR_X, TOP);
      canvas.getChildren().add(empty);
      canvas.setPrefSize(400, 200);
      return;
    }

    // Column headers.
    addHeader("Created by", COL_CREATOR_X);
    addHeader("Unspent outputs", COL_UTXO_X);

    // Group UTxOs by their creating transaction so each producing tx clusters with its outputs.
    Map<String, List<WalletState.UtxoEntry>> byCreator = new LinkedHashMap<>();
    for (WalletState.UtxoEntry u : utxos) {
      byCreator.computeIfAbsent(u.txIdHex(), k -> new ArrayList<>()).add(u);
    }

    Map<String, Region> utxoNodes = new LinkedHashMap<>(); // key "txid#ix" -> centre node
    double y = TOP;
    for (var cluster : byCreator.entrySet()) {
      List<WalletState.UtxoEntry> group = cluster.getValue();
      double clusterTop = y;
      double clusterHeight = group.size() * (CARD_H + V_GAP);
      // Creator-tx node, vertically centred against its UTxO cluster.
      Region creator =
          txNode("tx " + shortId(cluster.getKey()), "#2563eb", "#dbeafe", cluster.getKey());
      creator.relocate(COL_CREATOR_X, clusterTop + clusterHeight / 2 - 15);
      // UTxO nodes for this cluster.
      for (WalletState.UtxoEntry u : group) {
        Region node =
            utxoNode(WalletState.formatAda(u.lovelace()), shortId(u.txIdHex()) + "#" + u.index());
        node.relocate(COL_UTXO_X, y);
        utxoNodes.put(u.txIdHex() + "#" + u.index(), node);
        // created edge: creator -> utxo
        addEdge(
            COL_CREATOR_X + TX_W,
            clusterTop + clusterHeight / 2,
            COL_UTXO_X,
            y + CARD_H / 2,
            Color.web("#93c5fd"));
        canvas.getChildren().add(node);
        y += CARD_H + V_GAP;
      }
      canvas.getChildren().add(creator);
      y += V_GAP; // gap between clusters
    }

    // Pending transactions (this scope) that spend some of our UTxOs.
    List<MempoolView.Entry> pending = new ArrayList<>();
    if (lastMempool != null) {
      for (MempoolView.Entry e : lastMempool.entries()) {
        if (relevant(e, lastState)) {
          pending.add(e);
        }
      }
    }
    if (!pending.isEmpty()) {
      addHeader("Pending", COL_PENDING_X);
      double py = TOP;
      for (MempoolView.Entry e : pending) {
        boolean incoming = e.netLovelace() >= 0;
        String net = (incoming ? "+" : "-") + WalletState.formatAda(Math.abs(e.netLovelace()));
        Region node = txNode("tx " + shortId(e.txIdHex()), "#b45309", "#fef3c7", e.txIdHex());
        ((Label) ((StackPane) node).getChildren().get(0))
            .setText("⏳ " + shortId(e.txIdHex()) + "\n" + net);
        node.relocate(COL_PENDING_X, py);
        // spending edges: each UTxO this tx consumes -> pending tx
        for (String key : e.inputs()) {
          Region from = utxoNodes.get(key);
          if (from != null) {
            addEdge(
                COL_UTXO_X + CARD_W,
                from.getLayoutY() + CARD_H / 2,
                COL_PENDING_X,
                py + 15,
                Color.web("#f59e0b"));
          }
        }
        canvas.getChildren().add(node);
        py += 56;
      }
    }

    canvas.setPrefSize(COL_PENDING_X + TX_W + 40, Math.max(y, TOP) + 40);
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

  private void addHeader(String text, double x) {
    Label h = new Label(text);
    h.setStyle("-fx-font-size: 11px; -fx-font-weight: 700; -fx-text-fill: #64748b;");
    h.relocate(x, 28);
    canvas.getChildren().add(h);
  }

  /** A UTxO node: amount (bold) over its origin (tx#ix). */
  private static Region utxoNode(String amount, String origin) {
    Label a = new Label(amount);
    a.setStyle("-fx-font-size: 13px; -fx-font-weight: bold; -fx-text-fill: #0f172a;");
    Label o = new Label(origin);
    o.setStyle("-fx-font-size: 10px; -fx-text-fill: #64748b; -fx-font-family: monospace;");
    VBox box = new VBox(2, a, o);
    box.setAlignment(Pos.CENTER_LEFT);
    box.setPadding(new Insets(6, 12, 6, 12));
    box.setPrefSize(CARD_W, CARD_H);
    box.setMaxSize(CARD_W, CARD_H);
    box.setStyle(
        "-fx-background-color: white; -fx-background-radius: 8; -fx-border-color: #cbd5e1;"
            + " -fx-border-radius: 8;");
    return box;
  }

  /** A transaction node (creating or pending): a coloured pill labelled with its short id. */
  private static Region txNode(String text, String border, String fill, String fullId) {
    Label label = new Label(text);
    label.setStyle(
        "-fx-font-size: 11px; -fx-font-family: monospace; -fx-text-fill: #0f172a;"
            + " -fx-text-alignment: center;");
    StackPane pill = new StackPane(label);
    pill.setPrefSize(TX_W, 30);
    pill.setMinSize(TX_W, 30);
    pill.setStyle(
        "-fx-background-color: "
            + fill
            + "; -fx-background-radius: 15; -fx-border-color: "
            + border
            + "; -fx-border-radius: 15; -fx-padding: 4 8;");
    Tooltip.install(pill, new Tooltip(fullId)); // StackPane is not a Control — install explicitly
    return pill;
  }

  private void addEdge(double x1, double y1, double x2, double y2, Color color) {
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
    canvas.getChildren().add(curve); // added before nodes (subsequent children paint on top)
  }

  private static String shortId(String hex) {
    return hex.length() <= 12 ? hex : hex.substring(0, 8) + "…";
  }
}
