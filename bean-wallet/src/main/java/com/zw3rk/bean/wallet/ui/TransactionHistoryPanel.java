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
import javafx.scene.layout.VBox;

/**
 * Displays the wallet's UTxO set as a table.
 */
final class TransactionHistoryPanel {

  private final WalletFxStore store;

  TransactionHistoryPanel(WalletFxStore store) {
    this.store = store;
  }

  VBox build() {
    VBox box = new VBox(12);
    box.setPadding(new Insets(24));
    box.setStyle("-fx-background-color: #f4f4f6;");

    Label title = new Label("Transactions");
    title.setStyle("-fx-font-size: 18px; -fx-font-weight: bold;");

    TableView<WalletState.UtxoEntry> table = new TableView<>();
    table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY);

    TableColumn<WalletState.UtxoEntry, String> txIdCol = new TableColumn<>("Tx ID");
    txIdCol.setCellValueFactory(c -> {
      String id = c.getValue().txIdHex();
      String shortId = id.length() > 12 ? id.substring(0, 12) + "..." : id;
      return new SimpleStringProperty(shortId);
    });

    TableColumn<WalletState.UtxoEntry, String> idxCol = new TableColumn<>("#");
    idxCol.setCellValueFactory(c -> new SimpleStringProperty(String.valueOf(c.getValue().index())));

    TableColumn<WalletState.UtxoEntry, String> amountCol = new TableColumn<>("Amount");
    amountCol.setCellValueFactory(c ->
        new SimpleStringProperty(String.format("%.6f ADA", c.getValue().lovelace() / 1_000_000.0)));

    table.getColumns().addAll(txIdCol, idxCol, amountCol);

    store.stateProperty().addListener((obs, old, s) -> {
      ObservableList<WalletState.UtxoEntry> items = FXCollections.observableArrayList();
      items.addAll(s.utxos());
      table.setItems(items);
    });

    box.getChildren().addAll(title, table);
    return box;
  }
}
