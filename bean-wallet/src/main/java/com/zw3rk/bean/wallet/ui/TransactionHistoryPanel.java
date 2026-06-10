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

import com.zw3rk.bean.wallet.state.WalletFxStore;
import com.zw3rk.bean.wallet.state.WalletState;
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.scene.control.Label;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;

/**
 * Transactions view. We track the UTxO set, not a per-transaction history, so this shows the
 * selected account's unspent outputs styled as confirmed "received" rows (with a search box). A
 * note flags that full transaction history needs chain tracking. Updates live from the store.
 */
final class TransactionHistoryPanel {

  private final WalletFxStore store;
  private final ObservableList<WalletState.UtxoEntry> all = FXCollections.observableArrayList();
  private final ObservableList<WalletState.UtxoEntry> shown = FXCollections.observableArrayList();
  private String filter = "";

  TransactionHistoryPanel(WalletFxStore store) {
    this.store = store;
  }

  VBox build() {
    VBox box = new VBox(12);
    box.setPadding(new Insets(24));
    box.setStyle("-fx-background-color: #f4f4f6;");

    Label title = new Label("Transactions");
    title.setStyle("-fx-font-size: 18px; -fx-font-weight: bold;");

    Label note = new Label("Showing unspent outputs — full transaction history is coming soon.");
    note.setStyle("-fx-font-size: 11px; -fx-text-fill: #60606a;");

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

    TableView<WalletState.UtxoEntry> table = new TableView<>();
    table.setItems(shown);
    table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY);
    table.setPlaceholder(new Label("No unspent outputs for this account"));
    VBox.setVgrow(table, Priority.ALWAYS);

    TableColumn<WalletState.UtxoEntry, String> typeCol = new TableColumn<>("Type");
    typeCol.setCellValueFactory(c -> new SimpleStringProperty("⬇ Received"));
    TableColumn<WalletState.UtxoEntry, String> txCol = new TableColumn<>("Tx (id#ix)");
    txCol.setCellValueFactory(
        c -> {
          String id = c.getValue().txIdHex();
          return new SimpleStringProperty(
              (id.length() > 16 ? id.substring(0, 16) + "…" : id) + "#" + c.getValue().index());
        });
    TableColumn<WalletState.UtxoEntry, String> amountCol = new TableColumn<>("Amount");
    amountCol.setCellValueFactory(
        c -> new SimpleStringProperty("+" + WalletState.formatAda(c.getValue().lovelace())));
    TableColumn<WalletState.UtxoEntry, String> statusCol = new TableColumn<>("Status");
    statusCol.setCellValueFactory(c -> new SimpleStringProperty("✓ Unspent"));

    table.getColumns().addAll(typeCol, txCol, amountCol, statusCol);

    store
        .stateProperty()
        .addListener(
            (obs, old, s) -> {
              all.setAll(s.displayedUtxos()); // scope-aware: account or wallet/global aggregate
              applyFilter();
            });

    box.getChildren().addAll(title, note, searchRow, table);
    return box;
  }

  private void applyFilter() {
    if (filter.isEmpty()) {
      shown.setAll(all);
      return;
    }
    shown.setAll(
        all.stream()
            .filter(
                u ->
                    u.txIdHex().toLowerCase().contains(filter)
                        || (u.address() != null && u.address().toLowerCase().contains(filter)))
            .toList());
  }
}
