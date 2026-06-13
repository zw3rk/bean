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

import com.zw3rk.bean.wallet.core.HdWallet;
import com.zw3rk.bean.wallet.state.MempoolView;
import com.zw3rk.bean.wallet.state.TxHistory;
import com.zw3rk.bean.wallet.state.WalletFxStore;
import com.zw3rk.bean.wallet.state.WalletState;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;

/**
 * Transactions view, scoped to the current selection (one account / one wallet aggregated /
 * global). It aggregates two things:
 *
 * <ul>
 *   <li><b>Pending</b> — mempool transactions that touch this scope (decoded over LocalTxMonitor
 *       and classified by the sync engine), shown as receiving/sending with their net value and "0
 *       confirmations".
 *   <li><b>Confirmed</b> — the scope's current unspent outputs (we track the UTxO set, not a full
 *       per-transaction history yet), shown as confirmed "received" rows.
 * </ul>
 *
 * Pending entries appear first and clear as the node confirms them in a block. Updates live from
 * both the wallet state (confirmed UTxOs + scope) and the mempool observable (pending).
 */
final class TransactionHistoryPanel {

  private final WalletFxStore store;
  private final Supplier<HdWallet> walletSupplier;
  private final String socketPath;
  private final Runnable onSubmitted;
  private final ObservableList<Row> all = FXCollections.observableArrayList();
  private final ObservableList<Row> shown = FXCollections.observableArrayList();
  private String filter = "";
  private WalletState lastState;
  private MempoolView lastMempool = MempoolView.EMPTY;
  private TxHistory lastHistory = TxHistory.EMPTY;

  /** A unified transaction row: either a pending mempool tx or a confirmed unspent output. */
  private record Row(String type, String reference, String amount, String status, String search) {}

  TransactionHistoryPanel(
      WalletFxStore store,
      Supplier<HdWallet> walletSupplier,
      String socketPath,
      Runnable onSubmitted) {
    this.store = store;
    this.walletSupplier = walletSupplier;
    this.socketPath = socketPath;
    this.onSubmitted = onSubmitted;
  }

  VBox build() {
    VBox box = new VBox(12);
    box.setPadding(new Insets(24));
    box.setStyle("-fx-background-color: #f4f4f6;");

    Label title = new Label("Transactions");
    title.setStyle("-fx-font-size: 18px; -fx-font-weight: bold;");

    Label note =
        new Label(
            "Pending (mempool) and confirmed transactions for this view. Pending entries clear as"
                + " the node confirms them. Confirmed rows are the current unspent outputs — full"
                + " per-transaction history is coming soon.");
    note.setStyle("-fx-font-size: 11px; -fx-text-fill: #60606a;");
    note.setWrapText(true);

    TextField search = new TextField();
    search.setPromptText("Search by tx id or address…");
    search
        .textProperty()
        .addListener(
            (o, a, b) -> {
              filter = b == null ? "" : b.trim().toLowerCase();
              applyFilter();
            });
    HBox searchRow = new HBox(search);
    HBox.setHgrow(search, Priority.ALWAYS);

    TableView<Row> table = new TableView<>();
    table.setItems(shown);
    table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY);
    table.setPlaceholder(new Label("No transactions for this view"));
    VBox.setVgrow(table, Priority.ALWAYS);

    TableColumn<Row, String> typeCol = new TableColumn<>("Type");
    typeCol.setCellValueFactory(c -> new SimpleStringProperty(c.getValue().type()));
    TableColumn<Row, String> refCol = new TableColumn<>("Transaction");
    refCol.setCellValueFactory(c -> new SimpleStringProperty(c.getValue().reference()));
    TableColumn<Row, String> amountCol = new TableColumn<>("Amount");
    amountCol.setCellValueFactory(c -> new SimpleStringProperty(c.getValue().amount()));
    TableColumn<Row, String> statusCol = new TableColumn<>("Status");
    statusCol.setCellValueFactory(c -> new SimpleStringProperty(c.getValue().status()));
    table.getColumns().addAll(typeCol, refCol, amountCol, statusCol);

    store
        .stateProperty()
        .addListener(
            (obs, old, s) -> {
              lastState = s;
              rebuild();
            });
    store
        .mempoolProperty()
        .addListener(
            (obs, old, m) -> {
              lastMempool = m;
              rebuild();
            });
    store
        .txHistoryProperty()
        .addListener(
            (obs, old, h) -> {
              lastHistory = h;
              rebuild();
            });
    lastState = store.current();
    lastMempool = store.mempoolProperty().get();
    lastHistory = store.txHistoryProperty().get();
    rebuild();

    // List content (search + table) and the alternative graph view, swapped by a header toggle.
    VBox listContent = new VBox(12, searchRow, table);
    VBox.setVgrow(listContent, Priority.ALWAYS);
    Region graphContent =
        new UtxoGraphView(store, walletSupplier, socketPath, onSubmitted).build();
    graphContent.setVisible(false);
    graphContent.setManaged(false);
    StackPane content = new StackPane(listContent, graphContent);
    VBox.setVgrow(content, Priority.ALWAYS);

    ToggleGroup viewToggle = new ToggleGroup();
    ToggleButton listBtn = segButton("≣ List", viewToggle);
    ToggleButton graphBtn = segButton("⧉ Graph", viewToggle);
    listBtn.setSelected(true);
    viewToggle
        .selectedToggleProperty()
        .addListener(
            (o, old, sel) -> {
              if (sel == null) {
                ((ToggleButton) old).setSelected(true); // keep exactly one view selected
                return;
              }
              boolean graph = sel == graphBtn;
              graphContent.setVisible(graph);
              graphContent.setManaged(graph);
              listContent.setVisible(!graph);
              listContent.setManaged(!graph);
            });

    HBox spacer = new HBox();
    HBox.setHgrow(spacer, Priority.ALWAYS);
    HBox header = new HBox(8, title, spacer, listBtn, graphBtn);
    header.setAlignment(Pos.CENTER_LEFT);

    box.getChildren().addAll(header, note, content);
    return box;
  }

  /** A small segmented toggle button (List / Graph). */
  private static ToggleButton segButton(String text, ToggleGroup group) {
    ToggleButton b = new ToggleButton(text);
    b.setToggleGroup(group);
    b.setStyle("-fx-font-size: 11px; -fx-background-radius: 6; -fx-padding: 3 10;");
    return b;
  }

  /** Rebuild the merged rows (pending first, then confirmed) for the current scope. */
  private void rebuild() {
    if (lastState == null) {
      return;
    }
    List<Row> rows = new ArrayList<>();
    // Pending transactions that touch this scope (most recent activity, shown on top).
    if (lastMempool != null) {
      for (MempoolView.Entry e : lastMempool.entries()) {
        if (!relevant(e, lastState)) {
          continue;
        }
        boolean incoming = e.netLovelace() >= 0;
        String amount = (incoming ? "+" : "-") + WalletState.formatAda(Math.abs(e.netLovelace()));
        rows.add(
            new Row(
                incoming ? "⏳ Receiving" : "⏳ Sending",
                e.txIdHex(),
                amount,
                "⏳ Pending · 0 conf",
                e.txIdHex()));
      }
    }
    // Confirmation depth per tx id we have followed on-chain (tip block − inclusion block).
    Map<String, Integer> confByTxId = new HashMap<>();
    if (lastHistory != null) {
      for (TxHistory.Tx t : lastHistory.txs()) {
        confByTxId.put(t.txId(), lastHistory.confirmations(t));
      }
    }

    // Confirmed unspent outputs in this scope. Show the live confirmation depth for outputs whose
    // creating transaction we have followed; older outputs (created before we started following)
    // are
    // just "Confirmed".
    for (WalletState.UtxoEntry u : lastState.displayedUtxos()) {
      String addr = u.address() == null ? "" : u.address();
      Integer conf = confByTxId.get(u.txIdHex());
      String status =
          conf != null
              ? "✓ " + conf + (conf == 1 ? " confirmation" : " confirmations")
              : "✓ Confirmed";
      rows.add(
          new Row(
              "⬇ Received",
              u.txIdHex() + "#" + u.index(),
              "+" + WalletState.formatAda(u.lovelace()),
              status,
              u.txIdHex() + " " + addr));
    }
    all.setAll(rows);
    applyFilter();
  }

  /** Whether a mempool transaction is relevant to the current scope (account / wallet / global). */
  private static boolean relevant(MempoolView.Entry e, WalletState s) {
    if (!e.mine()) {
      return false;
    }
    // Account scope filters by the involved accounts; wallet/global show every tx that is ours
    // (the mempool is classified against the active wallet).
    if (s.scope() == WalletState.Scope.ACCOUNT) {
      return e.accounts().contains(s.activeAccount());
    }
    return true;
  }

  private void applyFilter() {
    if (filter.isEmpty()) {
      shown.setAll(all);
      return;
    }
    shown.setAll(all.stream().filter(r -> r.search().toLowerCase().contains(filter)).toList());
  }
}
