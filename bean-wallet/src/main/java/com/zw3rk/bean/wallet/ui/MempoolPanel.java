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
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.scene.control.Label;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;

/**
 * The node's live mempool ("Pending" view): the transactions bean holds and is diffusing to the
 * network, read over N2C LocalTxMonitor each sync. Shows the used/total byte budget and a row per
 * pending transaction (id, on-wire size, total output value). Entries clear as blocks confirm them
 * (the node prunes its mempool on adoption). Updates live from the store's mempool observable.
 */
final class MempoolPanel {

  private final WalletFxStore store;
  private final ObservableList<MempoolView.Entry> rows = FXCollections.observableArrayList();
  private Label summary;

  MempoolPanel(WalletFxStore store) {
    this.store = store;
  }

  VBox build() {
    VBox box = new VBox(12);
    box.setPadding(new Insets(24));
    box.setStyle("-fx-background-color: #f4f4f6;");

    Label title = new Label("Pending Transactions");
    title.setStyle("-fx-font-size: 18px; -fx-font-weight: bold;");

    Label note =
        new Label(
            "Transactions the node holds and is diffusing to the network — they clear from here as"
                + " they are confirmed in a block.");
    note.setStyle("-fx-font-size: 11px; -fx-text-fill: #60606a;");
    note.setWrapText(true);

    summary = new Label("Mempool empty");
    summary.setStyle("-fx-font-size: 12px; -fx-text-fill: #475569; -fx-font-weight: 600;");

    TableView<MempoolView.Entry> table = new TableView<>();
    table.setItems(rows);
    table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY);
    table.setPlaceholder(new Label("No pending transactions — the mempool is empty"));
    VBox.setVgrow(table, Priority.ALWAYS);

    TableColumn<MempoolView.Entry, String> txCol = new TableColumn<>("Transaction id");
    txCol.setCellValueFactory(c -> new SimpleStringProperty(c.getValue().txIdHex()));
    TableColumn<MempoolView.Entry, String> sizeCol = new TableColumn<>("Size");
    sizeCol.setCellValueFactory(c -> new SimpleStringProperty(c.getValue().sizeBytes() + " B"));
    TableColumn<MempoolView.Entry, String> outCol = new TableColumn<>("Total output");
    outCol.setCellValueFactory(
        c -> new SimpleStringProperty(WalletState.formatAda(c.getValue().totalOutputLovelace())));
    table.getColumns().addAll(txCol, sizeCol, outCol);

    store.mempoolProperty().addListener((obs, old, m) -> update(m));
    update(store.mempoolProperty().get());

    box.getChildren().addAll(title, note, summary, table);
    return box;
  }

  private void update(MempoolView m) {
    rows.setAll(m.entries());
    summary.setText(
        m.count() == 0
            ? "Mempool empty · 0 / " + m.capacityBytes() + " bytes"
            : m.count()
                + (m.count() == 1 ? " pending · " : " pending · ")
                + m.sizeBytes()
                + " / "
                + m.capacityBytes()
                + " bytes");
  }
}
