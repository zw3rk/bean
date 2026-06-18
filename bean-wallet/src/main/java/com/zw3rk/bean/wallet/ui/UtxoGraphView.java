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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionClient;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionMessage;
import com.zw3rk.bean.wallet.core.AddressBuilder;
import com.zw3rk.bean.wallet.core.Bech32;
import com.zw3rk.bean.wallet.core.BuildResult;
import com.zw3rk.bean.wallet.core.BuiltTransaction;
import com.zw3rk.bean.wallet.core.CoinSelector;
import com.zw3rk.bean.wallet.core.HdWallet;
import com.zw3rk.bean.wallet.core.Signer;
import com.zw3rk.bean.wallet.core.TransactionBuilder;
import com.zw3rk.bean.wallet.node.BeanConnection;
import com.zw3rk.bean.wallet.state.MempoolView;
import com.zw3rk.bean.wallet.state.TxHistory;
import com.zw3rk.bean.wallet.state.WalletFxStore;
import com.zw3rk.bean.wallet.state.WalletState;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import javafx.application.Platform;
import javafx.geometry.Bounds;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.Group;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.Hyperlink;
import javafx.scene.control.Label;
import javafx.scene.control.MenuItem;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextField;
import javafx.scene.control.TextInputDialog;
import javafx.scene.control.Tooltip;
import javafx.scene.input.ScrollEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.scene.shape.CubicCurveTo;
import javafx.scene.shape.MoveTo;
import javafx.scene.shape.Path;
import javafx.scene.shape.Rectangle;
import javafx.scene.shape.StrokeLineCap;
import javafx.scene.transform.Scale;

/**
 * A UTxO / transaction flow graph: a left-to-right node-link diagram of the selected scope's funds.
 *
 * <p>The geometry — which nodes exist, how they connect, and where they sit — is computed by the
 * pure {@link GraphLayout}; this class is only the JavaFX renderer. It feeds the layout three
 * sources, all scoped to the current selection:
 *
 * <ul>
 *   <li>the wallet's <b>current UTxOs</b> ({@link WalletState#displayedUtxos()});
 *   <li>the <b>followed transaction history</b> ({@link TxHistory}) — the multi-hop chains;
 *   <li>the <b>pending mempool</b> transactions ({@link MempoolView}).
 * </ul>
 *
 * Real chains (UTxO → tx → UTxO → tx …) read strictly left to right; a 🌐 network node is the
 * source of inputs whose creating tx we never followed and the sink for foreign outputs. It pans
 * inside a scroll pane and rebuilds live from all three observables.
 */
final class UtxoGraphView {

  // Edge palette: blue = a UTxO was created, amber = a UTxO is being spent.
  private static final Color EDGE_CREATED = Color.web("#93c5fd");
  private static final Color EDGE_SPENT = Color.web("#f59e0b");

  private static final HexFormat HEX = HexFormat.of();
  private static final int NETWORK = AddressBuilder.NETWORK_TESTNET;

  private final WalletFxStore store;
  private final Supplier<HdWallet> walletSupplier;
  private final String socketPath;
  // Run after a coin-control send is accepted: force an immediate sync so the node's mempool is
  // re-read promptly (paired with the optimistic insert) — shared with SendPanel's send path.
  private final Runnable onSubmitted;
  private final Pane canvas = new Pane();
  private WalletState lastState;
  private MempoolView lastMempool = MempoolView.EMPTY;
  private TxHistory lastHistory = TxHistory.EMPTY;
  // When on, edges are drawn as log-scaled flow ribbons (wider = more lovelace) — a Sankey look.
  private boolean sankey = false;
  // Layout mode. false = anchored (all current UTxOs in one column, history left, pending right);
  // true = timeline (each leaf hangs next to its tx, so a self-send chain reads as a straight spine).
  private boolean timeline = false;
  // The user's hand-sorted top→bottom order of the anchor-column cards (card ids; empty = automatic).
  // Only meaningful in anchored mode — see the drag handlers in rebuild().
  private final List<String> manualOrder = new ArrayList<>();
  // Scene-y where the current card drag began (only one card drags at a time).
  private double dragStartSceneY;
  // The scroll pane wrapping the canvas — panning is disabled while a card is dragged so the view
  // does not pan out from under the gesture.
  private ScrollPane scroll;
  // Canvas zoom (pinch / Ctrl+scroll / buttons). A Scale transform pivoted at the origin so the
  // wrapping Group reports scaled bounds and the scroll pane scrolls the zoomed content correctly.
  private final Scale zoom = new Scale(1, 1, 0, 0);
  private static final double MIN_ZOOM = 0.2;
  private static final double MAX_ZOOM = 4.0;

  // Coin control: the user's selected current UTxOs (keys "txid#ix"), and — refreshed each rebuild —
  // the spendable entry + owning account for every current UTxO shown, so a selection can be turned
  // into a transaction (manual coin selection). `selectGesture`/`cardDragged` disambiguate a
  // Cmd/Ctrl-click (select) from a plain drag (reorder) within the shared card mouse handlers.
  private final Set<String> selectedKeys = new LinkedHashSet<>();
  private final Map<String, WalletState.UtxoEntry> spendableByKey = new HashMap<>();
  private final Map<String, Integer> accountOfKey = new HashMap<>();
  private boolean selectGesture;
  private boolean cardDragged;
  // The bottom action bar shown while ≥1 UTxO is selected.
  private HBox selectionBar;
  private Label selectionSummary;
  private TextField ccToField;
  private TextField ccAmountField;
  private CheckBox ccAllChk;
  // Every UTxO of ours we have ever observed (key -> lovelace), accumulated across rebuilds and
  // never pruned. Lets a tx's already-spent input still render as a consumed node after it has left
  // the confirmed set (the follower's knownValues may not cover UTxOs created before it started).
  private final Map<String, Long> valuesSeen = new HashMap<>();

  UtxoGraphView(
      WalletFxStore store,
      Supplier<HdWallet> walletSupplier,
      String socketPath,
      Runnable onSubmitted) {
    this.store = store;
    this.walletSupplier = walletSupplier;
    this.socketPath = socketPath;
    this.onSubmitted = onSubmitted;
  }

  Region build() {
    canvas.setStyle("-fx-background-color: #f4f4f6;");
    // The canvas is scaled by `zoom`; a Group around it reports the scaled bounds so the scroll pane
    // scrollbars track the zoomed content. (A ScrollPane sizes a Group child to the child's bounds.)
    canvas.getTransforms().add(zoom);
    Group zoomGroup = new Group(canvas);
    scroll = new ScrollPane(zoomGroup);
    scroll.setPannable(true);
    scroll.setStyle("-fx-background: #f4f4f6; -fx-background-color: #f4f4f6;");
    VBox.setVgrow(scroll, Priority.ALWAYS);

    // Trackpad pinch and Ctrl/Cmd+scroll zoom; plain scroll keeps panning.
    zoomGroup.setOnZoom(
        e -> {
          setZoom(zoom.getX() * e.getZoomFactor());
          e.consume();
        });
    scroll.addEventFilter(
        ScrollEvent.SCROLL,
        e -> {
          if (e.isShortcutDown() || e.isControlDown()) {
            setZoom(zoom.getX() * (e.getDeltaY() > 0 ? 1.1 : 1 / 1.1));
            e.consume();
          }
        });

    CheckBox sankeyToggle = new CheckBox("Sankey — edge width ∝ log(value)");
    sankeyToggle.setStyle("-fx-font-size: 11px; -fx-text-fill: #475569;");
    sankeyToggle
        .selectedProperty()
        .addListener(
            (o, was, on) -> {
              sankey = on;
              rebuild();
            });

    // Layout mode: anchored (default) vs timeline. Drag-reorder only applies to the anchored view.
    CheckBox layoutToggle = new CheckBox("Timeline — spine + local payment leaves");
    layoutToggle.setStyle("-fx-font-size: 11px; -fx-text-fill: #475569;");
    layoutToggle
        .selectedProperty()
        .addListener(
            (o, was, on) -> {
              timeline = on;
              rebuild();
            });

    // Clears any hand-sorted anchor-column order (drag/drop) and reverts to automatic ordering.
    Hyperlink resetOrder = new Hyperlink("reset order");
    resetOrder.setStyle("-fx-font-size: 11px; -fx-text-fill: #64748b;");
    resetOrder.setOnAction(
        e -> {
          manualOrder.clear();
          rebuild();
        });

    // Zoom controls (also: trackpad pinch / Ctrl+scroll). Fit scales the whole graph to the window.
    Button zoomOut = zoomButton("−", () -> setZoom(zoom.getX() / 1.25));
    Button zoomReset = zoomButton("100%", () -> setZoom(1.0));
    Button zoomIn = zoomButton("+", () -> setZoom(zoom.getX() * 1.25));
    Button fit = zoomButton("Fit", this::fitToWindow);
    HBox zoomBox = new HBox(4, zoomOut, zoomReset, zoomIn, fit);
    zoomBox.setAlignment(Pos.CENTER_LEFT);

    Region spacer = new Region();
    HBox.setHgrow(spacer, Priority.ALWAYS);
    HBox toolbar = new HBox(14, sankeyToggle, layoutToggle, resetOrder, spacer, zoomBox);
    toolbar.setAlignment(Pos.CENTER_LEFT);
    toolbar.setPadding(new Insets(0, 0, 8, 2));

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
    store
        .txHistoryProperty()
        .addListener(
            (o, old, h) -> {
              lastHistory = h;
              rebuild();
            });
    // Right-click anywhere: a quick "Send selected to…" that sweeps the whole selection (− fee) to a
    // prompted address (the bottom bar covers partial amounts). Both are coin-control triggers.
    ContextMenu menu = new ContextMenu();
    MenuItem sendItem = new MenuItem("Send selected to…");
    sendItem.setOnAction(e -> promptSendSelected());
    menu.getItems().add(sendItem);
    canvas.setOnContextMenuRequested(
        e -> {
          sendItem.setDisable(selectedKeys.isEmpty());
          menu.show(canvas, e.getScreenX(), e.getScreenY());
        });

    selectionBar = buildSelectionBar();

    lastState = store.current();
    lastMempool = store.mempoolProperty().get();
    lastHistory = store.txHistoryProperty().get();
    rebuild();
    return new VBox(toolbar, scroll, selectionBar);
  }

  /** The bottom action bar: appears while ≥1 UTxO is selected; drives a coin-control send. */
  private HBox buildSelectionBar() {
    selectionSummary = new Label();
    selectionSummary.setStyle("-fx-font-size: 12px; -fx-font-weight: 600; -fx-text-fill: #0f172a;");

    ccToField = new TextField();
    ccToField.setPromptText("addr_test1… (recipient)");
    HBox.setHgrow(ccToField, Priority.ALWAYS);

    ccAllChk = new CheckBox("entire selection (− fee)");
    ccAllChk.setSelected(true);
    ccAllChk.setStyle("-fx-font-size: 11px; -fx-text-fill: #475569;");
    ccAllChk.selectedProperty().addListener((o, was, on) -> ccAmountField.setDisable(on));

    ccAmountField = new TextField();
    ccAmountField.setPromptText("ADA");
    ccAmountField.setPrefWidth(110);
    ccAmountField.setDisable(true);

    Button send = new Button("Send selected");
    send.getStyleClass().add("send-primary-btn");
    send.setOnAction(e -> onSendSelected());

    Hyperlink clear = new Hyperlink("clear");
    clear.setStyle("-fx-font-size: 11px; -fx-text-fill: #64748b;");
    clear.setOnAction(
        e -> {
          selectedKeys.clear();
          rebuild();
        });

    HBox bar =
        new HBox(12, selectionSummary, ccToField, ccAllChk, ccAmountField, send, clear);
    bar.setAlignment(Pos.CENTER_LEFT);
    bar.setPadding(new Insets(8, 10, 8, 10));
    bar.setStyle(
        "-fx-background-color: #eef2ff; -fx-border-color: #c7d2fe; -fx-border-width: 1 0 0 0;");
    bar.setVisible(false);
    bar.setManaged(false);
    return bar;
  }

  private static Button zoomButton(String text, Runnable action) {
    Button b = new Button(text);
    b.setStyle("-fx-font-size: 11px; -fx-padding: 1 7; -fx-background-radius: 4;");
    b.setFocusTraversable(false);
    b.setOnAction(e -> action.run());
    return b;
  }

  /** Set the canvas zoom (clamped to [MIN_ZOOM, MAX_ZOOM]), keeping the viewport centre fixed. */
  private void setZoom(double target) {
    double s1 = Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, target));
    double s0 = zoom.getX();
    if (Math.abs(s1 - s0) < 1e-9) {
      return;
    }
    Bounds vp = scroll.getViewportBounds();
    double contentW = canvas.getWidth();
    double contentH = canvas.getHeight();
    // The content point (pre-scale) currently shown at the viewport centre — kept fixed across zoom.
    double cx =
        (scroll.getHvalue() * Math.max(0, contentW * s0 - vp.getWidth()) + vp.getWidth() / 2) / s0;
    double cy =
        (scroll.getVvalue() * Math.max(0, contentH * s0 - vp.getHeight()) + vp.getHeight() / 2) / s0;
    zoom.setX(s1);
    zoom.setY(s1);
    scroll.layout(); // recompute the scrollable range at the new scale before re-centring
    double scrollableW = Math.max(1e-9, contentW * s1 - vp.getWidth());
    double scrollableH = Math.max(1e-9, contentH * s1 - vp.getHeight());
    scroll.setHvalue((cx * s1 - vp.getWidth() / 2) / scrollableW);
    scroll.setVvalue((cy * s1 - vp.getHeight() / 2) / scrollableH);
  }

  /** Scale the whole graph to fit the viewport, then scroll to the top-left. */
  private void fitToWindow() {
    Bounds vp = scroll.getViewportBounds();
    double contentW = canvas.getWidth();
    double contentH = canvas.getHeight();
    if (contentW <= 0 || contentH <= 0 || vp.getWidth() <= 0) {
      return;
    }
    setZoom(Math.min(vp.getWidth() / contentW, vp.getHeight() / contentH));
    scroll.setHvalue(0);
    scroll.setVvalue(0);
  }

  /** Gather the scoped sources, lay them out, and (re)draw the canvas. */
  private void rebuild() {
    canvas.getChildren().clear();
    if (lastState == null) {
      return;
    }

    // Map each UTxO to its owning account (across this wallet's accounts) for colour-coding.
    Map<String, Integer> accountByKey = new HashMap<>();
    for (int a = 0; a < WalletState.ACCOUNTS_PER_WALLET; a++) {
      for (WalletState.UtxoEntry u : lastState.account(a).utxos()) {
        accountByKey.put(u.txIdHex() + "#" + u.index(), a);
      }
    }
    // Current unspent outputs in this scope, tagged with their account. Snapshot the spendable entry
    // + owning account per key so a selection can be turned into a coin-control transaction.
    List<GraphLayout.Utxo> utxos = new ArrayList<>();
    spendableByKey.clear();
    accountOfKey.clear();
    for (WalletState.UtxoEntry u : lastState.displayedUtxos()) {
      String key = u.txIdHex() + "#" + u.index();
      utxos.add(new GraphLayout.Utxo(key, u.lovelace(), accountByKey.getOrDefault(key, -1)));
      spendableByKey.put(key, u);
      accountOfKey.put(key, accountByKey.getOrDefault(key, lastState.activeAccount()));
    }

    // Followed history first (confirmed), then pending mempool txs not yet confirmed.
    List<GraphLayout.Tx> txs = new ArrayList<>();
    Set<String> historyIds = new HashSet<>();
    if (lastHistory != null) {
      for (TxHistory.Tx t : lastHistory.txs()) {
        if (inScope(t.accounts())) {
          historyIds.add(t.txId());
          txs.add(new GraphLayout.Tx(t.txId(), t.fee(), false, t.inputs(), t.outputs()));
        }
      }
    }
    if (lastMempool != null) {
      for (MempoolView.Entry e : lastMempool.entries()) {
        if (relevant(e) && !historyIds.contains(e.txIdHex())) {
          txs.add(new GraphLayout.Tx(e.txIdHex(), e.fee(), true, e.inputs(), e.outputs()));
        }
      }
    }

    if (utxos.isEmpty() && txs.isEmpty()) {
      Label empty = new Label("No unspent outputs in this view");
      empty.setStyle("-fx-text-fill: #94a3b8; -fx-font-size: 13px;");
      empty.relocate(GraphLayout.MARGIN, GraphLayout.TOP);
      canvas.getChildren().add(empty);
      canvas.setPrefSize(420, 160);
      refreshSelectionBar();
      return;
    }

    // Remember the value of every UTxO of ours we can see now (current set + our tx outputs), so a
    // tx's already-spent inputs still render as consumed nodes once they leave the confirmed set.
    for (GraphLayout.Utxo u : utxos) {
      valuesSeen.put(u.key(), u.lovelace());
    }
    for (GraphLayout.Tx t : txs) {
      for (MempoolView.Out o : t.outputs()) {
        if (o.ours()) {
          valuesSeen.put(o.key(), o.lovelace());
        }
      }
    }
    Map<String, Long> knownValues = new HashMap<>(valuesSeen);
    if (lastHistory != null) {
      knownValues.putAll(lastHistory.knownValues());
    }
    GraphLayout.Result g = GraphLayout.of(utxos, txs, knownValues, !timeline, manualOrder);

    // Index the placed nodes; in the anchored view the current-UTxO cards (one shared column) are
    // drag-reorderable, so note their ids and bind the edges touching each card — dragging a card
    // then drags its edges with it (live), and on drop we re-sort the column.
    Map<String, GraphLayout.Node> nodeById = new HashMap<>();
    for (GraphLayout.Node n : g.nodes()) {
      nodeById.put(n.id(), n);
    }
    Set<String> anchorIds = new HashSet<>();
    if (!timeline) {
      for (GraphLayout.Node n : g.nodes()) {
        if (n.kind() == GraphLayout.Kind.UTXO && !n.collapsed() && !n.pending()) {
          anchorIds.add(n.id());
        }
      }
    }
    Map<String, List<EdgeBinding>> cardEdges = new HashMap<>();

    // Edges first so they paint beneath the nodes; each follows its routed polyline (through any
    // virtual waypoints) so multi-column edges flow column-by-column rather than cutting across.
    for (GraphLayout.RoutedEdge r : g.routes()) {
      GraphLayout.Edge e = r.edge();
      Color base = e.spent() ? EDGE_SPENT : EDGE_CREATED;
      double width = sankey ? sankeyWidth(e.value()) : 1.6;
      // Semi-transparent ribbons in Sankey mode so overlapping flows stay readable.
      Color color = sankey ? base.deriveColor(0, 1, 1, 0.55) : base;
      // A UTxO collapsed into this edge shows its id + value on hover.
      String hover =
          e.label().isEmpty() ? null : e.label() + "  ·  " + WalletState.formatAda(e.value());
      Path path = edgePath(r.xs(), r.ys(), color, width, hover);
      // If this edge touches a draggable anchor card, remember the card-side endpoint so the drag
      // handler can redraw the curve live (the other end is fixed — its producer/consumer node).
      double[] xs = r.xs();
      double[] ys = r.ys();
      if (anchorIds.contains(e.toId())) {
        GraphLayout.Node card = nodeById.get(e.toId());
        cardEdges
            .computeIfAbsent(e.toId(), k -> new ArrayList<>())
            .add(new EdgeBinding(path, false, xs[0], ys[0], card.x()));
      } else if (anchorIds.contains(e.fromId())) {
        GraphLayout.Node card = nodeById.get(e.fromId());
        cardEdges
            .computeIfAbsent(e.fromId(), k -> new ArrayList<>())
            .add(
                new EdgeBinding(
                    path, true, xs[xs.length - 1], ys[ys.length - 1], card.x() + card.w()));
      }
    }

    // Nodes. History (collapsed) renders as a small circle with details on hover; the current-UTxO
    // column and pending activity render as full cards/pills; the network as a globe. Anchor cards
    // are wired draggable once the whole column is on the canvas.
    List<GraphLayout.Node> anchorNodes = new ArrayList<>();
    List<Region> anchorRegions = new ArrayList<>();
    for (GraphLayout.Node n : g.nodes()) {
      Region r =
          n.collapsed()
              ? circleNode(n)
              : switch (n.kind()) {
                case NETWORK -> networkNode();
                case TX -> txPill(n);
                case UTXO -> utxoCard(n, selectedKeys.contains(n.fullId()));
              };
      r.relocate(n.x(), n.y());
      canvas.getChildren().add(r);
      if (anchorIds.contains(n.id())) {
        anchorNodes.add(n);
        anchorRegions.add(r);
      }
      // Current UTxO cards are selectable (Cmd/Ctrl-click) for coin control, and — in the anchored
      // view — drag-reorderable; both share one set of mouse handlers to disambiguate the gestures.
      if (spendableByKey.containsKey(n.fullId())) {
        wireCard(
            r,
            n,
            anchorIds.contains(n.id()),
            cardEdges.getOrDefault(n.id(), List.of()),
            anchorNodes,
            anchorRegions);
      }
    }

    legend();
    canvas.setPrefSize(Math.max(g.width(), 420), Math.max(g.height(), 160));
    refreshSelectionBar();
  }

  /** Whether a history transaction is in the current scope (account / wallet / global). */
  private boolean inScope(Set<Integer> accounts) {
    if (lastState.scope() == WalletState.Scope.ACCOUNT) {
      return accounts.contains(lastState.activeAccount());
    }
    return true;
  }

  /** Whether a mempool transaction is relevant to the current scope. */
  private boolean relevant(MempoolView.Entry e) {
    if (!e.mine()) {
      return false;
    }
    if (lastState.scope() == WalletState.Scope.ACCOUNT) {
      return e.accounts().contains(lastState.activeAccount());
    }
    return true;
  }

  /** A redraw recipe for one edge touching a draggable card: the card-side endpoint moves with it. */
  private record EdgeBinding(
      Path path, boolean cardIsSource, double otherX, double otherY, double cardX) {}

  /**
   * Wire a current-UTxO card's mouse handlers, which serve two gestures, disambiguated on press:
   *
   * <ul>
   *   <li><b>Cmd/Ctrl-click</b> toggles the card's coin-control selection; a plain click selects
   *       only it. The selection drives the bottom action bar.
   *   <li>When {@code draggable} (the anchored view's anchor column), a plain <b>drag</b> reorders
   *       the column: the card follows the cursor vertically, its bound edges are redrawn live (the
   *       far end is fixed), and on release the new top→bottom order is pinned into {@link
   *       #manualOrder}. Panning is suspended for the gesture so the scroll pane doesn't drift.
   * </ul>
   *
   * {@code nodes}/{@code regions} are the live anchor-card lists (fully populated by release time).
   */
  private void wireCard(
      Region card,
      GraphLayout.Node node,
      boolean draggable,
      List<EdgeBinding> bindings,
      List<GraphLayout.Node> nodes,
      List<Region> regions) {
    card.setCursor(draggable ? Cursor.OPEN_HAND : Cursor.HAND);
    card.setOnMousePressed(
        e -> {
          selectGesture = e.isShortcutDown() || e.isControlDown();
          cardDragged = false;
          dragStartSceneY = e.getSceneY();
          if (!selectGesture && draggable) {
            card.setCursor(Cursor.CLOSED_HAND);
            card.toFront();
            if (scroll != null) {
              scroll.setPannable(false);
            }
          }
          e.consume();
        });
    card.setOnMouseDragged(
        e -> {
          if (selectGesture || !draggable) {
            return; // a selection gesture (or a non-draggable card) never reorders
          }
          cardDragged = true;
          // Scene pixels → canvas-local pixels (the card lives in the scaled canvas).
          double dy = (e.getSceneY() - dragStartSceneY) / zoom.getX();
          card.setTranslateY(dy);
          double cardCentreY = node.y() + dy + node.h() / 2;
          for (EdgeBinding b : bindings) {
            if (b.cardIsSource()) {
              setCurve(b.path(), b.cardX(), cardCentreY, b.otherX(), b.otherY());
            } else {
              setCurve(b.path(), b.otherX(), b.otherY(), b.cardX(), cardCentreY);
            }
          }
          e.consume();
        });
    card.setOnMouseReleased(
        e -> {
          if (scroll != null) {
            scroll.setPannable(true);
          }
          e.consume();
          if (selectGesture) {
            toggleSelected(node.fullId()); // Cmd/Ctrl-click → add/remove from the selection
            return;
          }
          card.setCursor(draggable ? Cursor.OPEN_HAND : Cursor.HAND);
          if (!draggable || !cardDragged) {
            selectOnly(node.fullId()); // a plain click selects just this card
            return;
          }
          // A drag: pin the new top→bottom order of the anchor cards by their dragged centre-y.
          Map<String, Double> centreY = new HashMap<>();
          for (int i = 0; i < nodes.size(); i++) {
            GraphLayout.Node m = nodes.get(i);
            centreY.put(m.id(), m.y() + regions.get(i).getTranslateY() + m.h() / 2);
          }
          List<GraphLayout.Node> sorted = new ArrayList<>(nodes);
          sorted.sort(Comparator.comparingDouble(m -> centreY.get(m.id())));
          manualOrder.clear();
          for (GraphLayout.Node m : sorted) {
            manualOrder.add(m.id());
          }
          rebuild(); // re-lays out with the pinned order and re-routes the edges
        });
  }

  // --- coin control: selection → transaction --------------------------------------------------

  private void toggleSelected(String key) {
    if (!selectedKeys.add(key)) {
      selectedKeys.remove(key);
    }
    rebuild();
  }

  private void selectOnly(String key) {
    selectedKeys.clear();
    selectedKeys.add(key);
    rebuild();
  }

  /** Update the bottom action bar from the current selection (pruned to UTxOs still present). */
  private void refreshSelectionBar() {
    if (selectionBar == null) {
      return;
    }
    selectedKeys.retainAll(spendableByKey.keySet()); // drop any selected UTxO that has been spent
    boolean any = !selectedKeys.isEmpty();
    selectionBar.setVisible(any);
    selectionBar.setManaged(any);
    if (!any) {
      return;
    }
    long total = 0;
    Set<Integer> accounts = new TreeSet<>();
    for (String key : selectedKeys) {
      total += spendableByKey.get(key).lovelace();
      Integer a = accountOfKey.get(key);
      if (a != null) {
        accounts.add(a);
      }
    }
    String accts =
        accounts.size() > 1 ? "  ·  " + accounts.size() + " accounts" : "";
    selectionSummary.setText(
        selectedKeys.size()
            + (selectedKeys.size() == 1 ? " UTxO" : " UTxOs")
            + "  ·  "
            + WalletState.formatAda(total)
            + accts);
  }

  /** The bottom-bar Send button: validate the form, then build/sign/submit the selected inputs. */
  private void onSendSelected() {
    String to = ccToField.getText().trim();
    if (to.isEmpty()) {
      alert(Alert.AlertType.WARNING, "Enter a recipient", "Enter a recipient address first.");
      return;
    }
    boolean sendAll = ccAllChk.isSelected();
    Long amount = null;
    if (!sendAll) {
      try {
        amount = (long) (Double.parseDouble(ccAmountField.getText().trim()) * 1_000_000L);
      } catch (NumberFormatException ex) {
        alert(Alert.AlertType.WARNING, "Invalid amount", "Enter an amount in ADA, or tick send-all.");
        return;
      }
      if (amount <= 0) {
        alert(Alert.AlertType.WARNING, "Invalid amount", "The amount must be greater than zero.");
        return;
      }
    }
    coinControlSend(to, amount, sendAll);
  }

  /** The right-click quick path: prompt for an address and sweep the whole selection (− fee) to it. */
  private void promptSendSelected() {
    if (selectedKeys.isEmpty()) {
      return;
    }
    TextInputDialog dialog = new TextInputDialog(ccToField == null ? "" : ccToField.getText().trim());
    dialog.setTitle("Send selected UTxOs");
    dialog.setHeaderText(
        "Send all " + selectedKeys.size() + " selected UTxO(s) (minus fee) to:");
    dialog.setContentText("Address:");
    dialog.getDialogPane().setMinWidth(520);
    dialog.showAndWait().ifPresent(addr -> coinControlSend(addr.trim(), null, true));
  }

  /**
   * Build a transaction spending EXACTLY the selected UTxOs (manual coin selection, possibly across
   * accounts), confirm it, then sign + submit on a virtual thread and reflect it in the mempool.
   * {@code amountLovelace} is ignored when {@code sendAll} (recipient gets the inputs minus fee).
   */
  private void coinControlSend(String toAddr, Long amountLovelace, boolean sendAll) {
    HdWallet wallet = walletSupplier.get();
    if (wallet == null) {
      alert(Alert.AlertType.WARNING, "No wallet", "Import or unlock a wallet first.");
      return;
    }
    Bech32.Bech32Data toDecoded = Bech32.decode(toAddr);
    if (toDecoded == null) {
      alert(Alert.AlertType.WARNING, "Invalid address", "That recipient address is not valid.");
      return;
    }
    List<CoinSelector.Utxo> inputs = new ArrayList<>();
    Map<String, Integer> accountByTxIn = new HashMap<>();
    Set<Integer> accounts = new TreeSet<>();
    for (String key : selectedKeys) {
      WalletState.UtxoEntry u = spendableByKey.get(key);
      if (u == null) {
        continue;
      }
      byte[] addr =
          (u.address() != null && !u.address().isEmpty()) ? HEX.parseHex(u.address()) : null;
      inputs.add(new CoinSelector.Utxo(HEX.parseHex(u.txIdHex()), u.index(), u.lovelace(), addr));
      int acct = accountOfKey.getOrDefault(key, store.current().activeAccount());
      accountByTxIn.put(u.txIdHex() + "#" + u.index(), acct);
      accounts.add(acct);
    }
    if (inputs.isEmpty()) {
      alert(Alert.AlertType.WARNING, "Nothing selected", "Select at least one UTxO to spend.");
      return;
    }
    int changeAccount = store.current().activeAccount();
    byte[] changeAddr =
        Bech32.decode(
                AddressBuilder.buildEnterpriseAddress(
                    wallet.paymentKeyHash(changeAccount, HdWallet.ROLE_INTERNAL, 0), NETWORK))
            .data();
    long amount = sendAll ? 0 : amountLovelace;
    BuildResult result =
        TransactionBuilder.buildExplicit(
            inputs,
            toDecoded.data(),
            amount,
            changeAddr,
            sendAll,
            TransactionBuilder.DEFAULT_MIN_FEE_A,
            TransactionBuilder.DEFAULT_MIN_FEE_B,
            System.currentTimeMillis() / 1000 + 7200);
    if (!(result instanceof BuildResult.Built ok)) {
      alert(
          Alert.AlertType.WARNING,
          "Couldn't build the transaction",
          switch (result) {
            case BuildResult.DustChange d ->
                "The change would be dust (below 1 ADA). Tick send-all, raise the amount, or"
                    + " select fewer inputs.";
            case BuildResult.FeeDidNotConverge f ->
                "Could not compute a stable network fee for that selection — adjust the amount or"
                    + " the inputs.";
            default ->
                "The selected inputs can't cover that amount plus the fee. Tick send-all, lower the"
                    + " amount, or change the selection.";
          });
      return;
    }
    BuiltTransaction built = ok.transaction();

    long sent = sendAll ? built.totalInput() - built.fee() : amount;
    Alert confirm = new Alert(Alert.AlertType.CONFIRMATION);
    confirm.setTitle("Send selected UTxOs");
    confirm.setHeaderText(
        "Spend " + inputs.size() + " UTxO(s) from " + accounts.size() + " account(s)?");
    confirm.setContentText(
        "To:\n"
            + toAddr
            + "\n\nSend:          "
            + WalletState.formatAda(sent)
            + "\nNetwork fee:   "
            + WalletState.formatAda(built.fee())
            + "\nChange:        "
            + WalletState.formatAda(built.change()));
    confirm.getDialogPane().setMinWidth(540);
    ButtonType sendType = new ButtonType("Confirm & Send", ButtonBar.ButtonData.OK_DONE);
    confirm.getButtonTypes().setAll(sendType, ButtonType.CANCEL);
    var choice = confirm.showAndWait();
    if (choice.isEmpty() || choice.get() != sendType) {
      return;
    }
    submitCoinControl(built, wallet, accountByTxIn, accounts, toDecoded.data(), changeAddr, sent);
  }

  /** Sign + submit a coin-control transaction (network I/O off the FX thread), then reflect it. */
  private void submitCoinControl(
      BuiltTransaction built,
      HdWallet wallet,
      Map<String, Integer> accountByTxIn,
      Set<Integer> accounts,
      byte[] recipient,
      byte[] changeAddr,
      long sent) {
    Thread.startVirtualThread(
        () -> {
          try {
            byte[] signed = Signer.sign(built, wallet, accountByTxIn, NETWORK);
            byte[] txId = Blake2b.hash256(built.bodyCbor());
            // Console-only (for cross-checking a reject against a stock node, e.g. `cardano-cli
            // transaction view`): the full signed tx CBOR and the txid.
            System.out.println("[coin-control] signed tx (hex): " + HEX.formatHex(signed));
            System.out.println("[coin-control] tx id: " + HEX.formatHex(txId));
            byte[] genTx =
                new CborWriter()
                    .writeArrayHeader(2)
                    .writeUInt(6)
                    .writeEncoded(signed)
                    .toByteArray();
            try (BeanConnection conn = BeanConnection.connect(java.nio.file.Path.of(socketPath), 2)) {
              LocalTxSubmissionMessage msg =
                  LocalTxSubmissionClient.submit(conn.submitChannel(), genTx);
              String txIdHex = HEX.formatHex(txId);
              Platform.runLater(
                  () -> {
                    if (msg instanceof LocalTxSubmissionMessage.AcceptTx) {
                      System.out.println("[coin-control] accepted: " + txIdHex);
                      reflectPending(built, txId, recipient, changeAddr, accounts, sent);
                      selectedKeys.clear();
                      rebuild();
                      alert(
                          Alert.AlertType.INFORMATION,
                          "Transaction submitted",
                          "Sent " + WalletState.formatAda(sent) + "\n\nTx id:\n" + txIdHex);
                    } else if (msg instanceof LocalTxSubmissionMessage.RejectTx rej) {
                      // Decode the era error so the rejection is diagnosable (shared with SendPanel).
                      String detail = SendPanel.describeReject(rej.reason());
                      System.out.println("[coin-control] rejected: " + detail);
                      alert(
                          Alert.AlertType.ERROR,
                          "Transaction rejected",
                          "The node rejected this transaction:\n\n" + detail);
                    } else {
                      alert(Alert.AlertType.ERROR, "Not accepted", String.valueOf(msg));
                    }
                  });
            }
          } catch (Exception ex) {
            Platform.runLater(
                () ->
                    alert(Alert.AlertType.ERROR, "Send failed", String.valueOf(ex.getMessage())));
          }
        });
  }

  /** Optimistically insert the just-accepted coin-control tx into the mempool view (FX thread). */
  private void reflectPending(
      BuiltTransaction built,
      byte[] txId,
      byte[] recipient,
      byte[] changeAddr,
      Set<Integer> accounts,
      long sent) {
    MempoolView.Entry entry = SendPanel.pendingEntry(txId, built, recipient, changeAddr, accounts, sent);
    MempoolView current = store.mempoolProperty().get();
    List<MempoolView.Entry> entries =
        new ArrayList<>(current != null ? current.entries() : List.of());
    entries.removeIf(e -> e.txIdHex().equals(entry.txIdHex())); // idempotent with a later poll
    entries.add(entry);
    long capacity = current != null ? current.capacityBytes() : 0;
    long size = (current != null ? current.sizeBytes() : 0) + entry.sizeBytes();
    store.setMempool(new MempoolView(capacity, size, entries));
    onSubmitted.run(); // force a sync so the node's actual mempool reconciles the entry
  }

  private static void alert(Alert.AlertType type, String title, String body) {
    Alert a = new Alert(type);
    a.setTitle(title);
    a.setHeaderText(title);
    a.setContentText(body);
    a.getDialogPane().setMinWidth(520);
    a.showAndWait();
  }

  // --- node renderers -------------------------------------------------------------------------

  /**
   * A collapsed history node — a small circle (spent tx in the tx colour, spent output in the
   * spent/foreign colour) with its full details on hover. Keeps the chain's shape and the UTxO
   * nature visible without the cards eating horizontal space.
   */
  private static Region circleNode(GraphLayout.Node node) {
    boolean tx = node.kind() == GraphLayout.Kind.TX;
    String fill;
    String stroke;
    if (tx) {
      fill = node.pending() ? "#fef3c7" : "#dbeafe";
      stroke = node.pending() ? "#b45309" : "#2563eb";
    } else {
      fill = node.foreign() ? "#fff7ed" : "#f1f5f9";
      stroke = node.foreign() ? "#fb923c" : "#94a3b8";
    }
    Circle dot = new Circle(GraphLayout.CIRCLE_D / 2);
    dot.setStyle("-fx-fill: " + fill + "; -fx-stroke: " + stroke + "; -fx-stroke-width: 1.5;");
    StackPane n = new StackPane(dot);
    n.setPrefSize(GraphLayout.CIRCLE_D, GraphLayout.CIRCLE_D);
    String detail =
        (tx ? "tx " : "")
            + node.fullId()
            + "\n"
            + node.title()
            + (node.caption().isEmpty() ? "" : "  ·  " + node.caption());
    Tooltip.install(n, new Tooltip(detail));
    return n;
  }

  /** The 🌐 network node — the outside world (foreign sources + unfollowed history). */
  private static Region networkNode() {
    Label l = new Label("🌐\nNetwork");
    l.setStyle("-fx-font-size: 12px; -fx-text-alignment: center; -fx-text-fill: #475569;");
    StackPane n = new StackPane(l);
    n.setPrefSize(GraphLayout.NET_W, GraphLayout.NET_H);
    n.setStyle(
        "-fx-background-color: #e2e8f0; -fx-background-radius: 10; -fx-border-color: #94a3b8;"
            + " -fx-border-radius: 10;");
    return n;
  }

  /** A transaction pill: id line over a "fee …" line; amber when pending, blue when confirmed. */
  private static Region txPill(GraphLayout.Node node) {
    Label title = new Label(node.title());
    title.setStyle("-fx-font-size: 11px; -fx-font-family: monospace; -fx-text-fill: #0f172a;");
    Label caption = new Label(node.caption());
    caption.setStyle("-fx-font-size: 9px; -fx-font-family: monospace; -fx-text-fill: #475569;");
    VBox box = new VBox(1, title, caption);
    box.setAlignment(Pos.CENTER);
    box.setPrefSize(node.w(), node.h());
    box.setMaxSize(node.w(), node.h());
    String border = node.pending() ? "#b45309" : "#2563eb";
    String fill = node.pending() ? "#fef3c7" : "#dbeafe";
    box.setStyle(
        "-fx-background-color: "
            + fill
            + "; -fx-background-radius: 12; -fx-border-color: "
            + border
            + "; -fx-border-radius: 12; -fx-padding: 2 8;");
    Tooltip.install(box, new Tooltip(node.fullId()));
    return box;
  }

  /**
   * A UTxO card: amount (bold) over a caption, tinted by its owning account. When {@code selected}
   * (coin control) it gets a bold indigo border so the chosen inputs stand out.
   */
  private static Region utxoCard(GraphLayout.Node node, boolean selected) {
    Label amount = new Label(node.title());
    amount.setStyle("-fx-font-size: 13px; -fx-font-weight: bold; -fx-text-fill: #0f172a;");
    Label caption = new Label(node.caption());
    caption.setStyle("-fx-font-size: 10px; -fx-text-fill: #64748b; -fx-font-family: monospace;");
    VBox box = new VBox(2, amount, caption);
    box.setAlignment(Pos.CENTER_LEFT);
    box.setPadding(new Insets(6, 12, 6, 12));
    box.setPrefSize(node.w(), node.h());
    box.setMaxSize(node.w(), node.h());
    // Tint each card by its owning account (procedural colour); a UTxO of unknown account is plain.
    String bg = node.account() >= 0 ? accountColor(node.account(), 0.16, 1.0) : "white";
    String border =
        selected ? "#4338ca" : (node.account() >= 0 ? accountColor(node.account(), 0.5, 0.78) : "#cbd5e1");
    box.setStyle(
        "-fx-background-color: "
            + bg
            + "; -fx-background-radius: 8; -fx-border-color: "
            + border
            + "; -fx-border-radius: 8; -fx-border-width: "
            + (selected ? "2.5" : "1")
            + ";");
    Tooltip.install(box, new Tooltip(node.fullId()));
    return box;
  }

  /**
   * A procedural per-account tint: a golden-angle hue at the given saturation/brightness, as hex.
   */
  private static String accountColor(int account, double saturation, double brightness) {
    Color c = Color.hsb((account * 137.508) % 360.0, saturation, brightness);
    return String.format(
        "#%02x%02x%02x",
        (int) Math.round(c.getRed() * 255),
        (int) Math.round(c.getGreen() * 255),
        (int) Math.round(c.getBlue() * 255));
  }

  /** A compact legend in the top-left corner explaining the colours and the 🌐 node. */
  private void legend() {
    HBox row = new HBox(14, swatch(EDGE_CREATED, "created"), swatch(EDGE_SPENT, "spent"));
    for (int a = 0; a < WalletState.ACCOUNTS_PER_WALLET; a++) {
      row.getChildren()
          .add(
              chip(
                  accountColor(a, 0.16, 1.0),
                  accountColor(a, 0.5, 0.78),
                  false,
                  "acct " + (a + 1)));
    }
    row.getChildren().add(tag("● spent history (hover)"));
    row.getChildren().add(tag("🌐 outside the wallet"));
    row.setAlignment(Pos.CENTER_LEFT);
    row.relocate(GraphLayout.MARGIN, 8);
    canvas.getChildren().add(row);
  }

  private static HBox swatch(Color color, String text) {
    Rectangle line = new Rectangle(18, 3, color);
    line.setArcWidth(3);
    line.setArcHeight(3);
    HBox h = new HBox(5, line, tag(text));
    h.setAlignment(Pos.CENTER_LEFT);
    return h;
  }

  private static HBox chip(String bg, String border, boolean dashed, String text) {
    Region box = new Region();
    box.setPrefSize(14, 10);
    box.setStyle(
        "-fx-background-color: "
            + bg
            + "; -fx-border-color: "
            + border
            + "; -fx-background-radius: 3; -fx-border-radius: 3;"
            + (dashed ? " -fx-border-style: dashed;" : ""));
    HBox h = new HBox(5, box, tag(text));
    h.setAlignment(Pos.CENTER_LEFT);
    return h;
  }

  private static Label tag(String text) {
    Label l = new Label(text);
    l.setStyle("-fx-font-size: 10px; -fx-text-fill: #64748b;");
    return l;
  }

  /** Draws an edge and returns its visible {@link Path} (so a dragged card can redraw it live). */
  private Path edgePath(double[] xs, double[] ys, Color color, double width, String hover) {
    // Draw one clean curve straight from source to target (the waypoints did their job ordering the
    // columns to cut crossings; routing the visible line through them just adds swoopy detours).
    int n = xs.length;
    Path path = directCurve(xs[0], ys[0], xs[n - 1], ys[n - 1]);
    path.setStroke(color);
    path.setStrokeWidth(width);
    path.setFill(null);
    path.setStrokeLineCap(StrokeLineCap.ROUND);
    canvas.getChildren().add(path); // added before nodes -> painted underneath
    if (hover != null) {
      // A wide, transparent companion path gives the thin edge a hoverable hit area for its UTxO.
      Path hit = directCurve(xs[0], ys[0], xs[n - 1], ys[n - 1]);
      hit.setStroke(Color.TRANSPARENT);
      hit.setStrokeWidth(Math.max(width, 12));
      hit.setFill(null);
      Tooltip.install(hit, new Tooltip(hover));
      canvas.getChildren().add(hit);
    }
    return path;
  }

  /** One smooth horizontal-tangent cubic from source to target (a clean flow-diagram curve). */
  private static Path directCurve(double x1, double y1, double x2, double y2) {
    Path p = new Path();
    setCurve(p, x1, y1, x2, y2);
    return p;
  }

  /** (Re)set a path to a single horizontal-tangent cubic between two points — used live on drag. */
  private static void setCurve(Path p, double x1, double y1, double x2, double y2) {
    double cx = (x1 + x2) / 2;
    p.getElements().setAll(new MoveTo(x1, y1), new CubicCurveTo(cx, y1, cx, y2, x2, y2));
  }

  /**
   * Log-scaled stroke width for a flow of {@code lovelace}. Logarithmic so that wallets spanning
   * test amounts (a few ADA) and whole stakes (millions) stay legible in one view; clamped to a
   * sensible band. An unknown amount (0) renders at the minimum width.
   */
  private static double sankeyWidth(long lovelace) {
    if (lovelace <= 0) {
      return 2.0;
    }
    double ada = lovelace / 1_000_000.0;
    double w = 2.0 + 5.0 * Math.log10(1.0 + ada);
    return Math.max(2.0, Math.min(36.0, w));
  }
}
