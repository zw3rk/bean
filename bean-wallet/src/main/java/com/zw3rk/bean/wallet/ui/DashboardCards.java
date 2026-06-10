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
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.chart.PieChart;
import javafx.scene.control.Label;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.RowConstraints;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Rectangle;

/**
 * 2×2 dashboard for the selected account: a real asset breakdown (ADA-only — native tokens aren't
 * tracked yet), the live unspent-output set, and "coming soon" placeholders for staking and native
 * tokens (no on-chain reward/asset data wired yet). Cards that show real data update from the
 * store.
 */
final class DashboardCards extends GridPane {

  private final PieChart assetChart;
  private final Label adaSlice;
  private final TableView<WalletState.UtxoEntry> utxoTable;
  private final ObservableList<WalletState.UtxoEntry> utxoData =
      FXCollections.observableArrayList();
  private final Label utxoSummary;

  DashboardCards(WalletFxStore store) {
    setPadding(new Insets(16, 24, 24, 24));
    setHgap(16);
    setVgap(16);

    ColumnConstraints col = new ColumnConstraints();
    col.setPercentWidth(50);
    getColumnConstraints().addAll(col, col);
    RowConstraints row = new RowConstraints();
    row.setPercentHeight(50);
    getRowConstraints().addAll(row, row);

    // Card 1: Asset Breakdown — real (we hold only ADA; native tokens are not tracked yet).
    VBox card1 = buildCard("Asset Breakdown");
    assetChart = new PieChart(FXCollections.observableArrayList(new PieChart.Data("ADA", 100)));
    assetChart.setLabelsVisible(false);
    assetChart.setLegendVisible(false);
    assetChart.setMaxSize(160, 160);
    VBox legend = new VBox(6);
    legend.setAlignment(Pos.CENTER_LEFT);
    adaSlice = new Label("ADA: 100%");
    adaSlice.setStyle("-fx-font-size: 12px;");
    legend.getChildren().addAll(legendRow("#0033ad", adaSlice), comingSoon("Native tokens — n/a"));
    HBox chartRow = new HBox(16, assetChart, legend);
    chartRow.setAlignment(Pos.CENTER_LEFT);
    card1.getChildren().add(chartRow);
    add(card1, 0, 0);

    // Card 2: Staking Overview — placeholder (no reward/pool data wired yet).
    VBox card2 = buildCard("Staking Overview");
    card2.getChildren().add(comingSoon("Staking summary coming soon"));
    add(card2, 1, 0);

    // Card 3: Unspent Outputs — real, from the selected account's synced UTxO set.
    VBox card3 = buildCard("Unspent Outputs");
    utxoSummary = new Label("No unspent outputs");
    utxoSummary.setStyle("-fx-font-size: 11px; -fx-text-fill: #60606a;");
    utxoTable = new TableView<>();
    utxoTable.setItems(utxoData);
    utxoTable.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY);
    utxoTable.setPrefHeight(150);
    utxoTable.setPlaceholder(new Label("No unspent outputs"));
    TableColumn<WalletState.UtxoEntry, String> txCol = new TableColumn<>("Tx");
    txCol.setCellValueFactory(
        c -> {
          String id = c.getValue().txIdHex();
          return new javafx.beans.property.SimpleStringProperty(
              (id.length() > 14 ? id.substring(0, 14) + "…" : id) + "#" + c.getValue().index());
        });
    TableColumn<WalletState.UtxoEntry, String> amtCol = new TableColumn<>("Amount");
    amtCol.setCellValueFactory(
        c ->
            new javafx.beans.property.SimpleStringProperty(
                WalletState.formatAda(c.getValue().lovelace())));
    utxoTable.getColumns().addAll(txCol, amtCol);
    card3.getChildren().addAll(utxoSummary, utxoTable);
    add(card3, 0, 1);

    // Card 4: Native Tokens — none held (we track ADA only for now).
    VBox card4 = buildCard("Native Tokens");
    card4.getChildren().add(comingSoon("No native tokens held"));
    add(card4, 1, 1);

    store.stateProperty().addListener((obs, old, s) -> updateFromState(s));
  }

  private void updateFromState(WalletState s) {
    // Scope-aware: one account's UTxOs, or the wallet/global aggregate.
    var utxos = s.displayedUtxos();
    utxoData.setAll(utxos);
    int n = utxos.size();
    utxoSummary.setText(
        n == 0
            ? "No unspent outputs"
            : n
                + (n == 1 ? " output · " : " outputs · ")
                + WalletState.formatAda(s.displayedBalance()));
  }

  private VBox buildCard(String title) {
    VBox card = new VBox(12);
    card.getStyleClass().add("dashboard-card");
    card.setPadding(new Insets(16));
    Label header = new Label(title);
    header.getStyleClass().add("card-title");
    card.getChildren().add(header);
    VBox.setVgrow(card, Priority.ALWAYS);
    return card;
  }

  private HBox legendRow(String color, Label label) {
    Rectangle rect = new Rectangle(10, 10);
    rect.setFill(Color.valueOf(color));
    HBox r = new HBox(6, rect, label);
    r.setAlignment(Pos.CENTER_LEFT);
    return r;
  }

  private Label comingSoon(String text) {
    Label l = new Label(text);
    l.setStyle("-fx-font-size: 12px; -fx-text-fill: #94a3b8; -fx-font-style: italic;");
    return l;
  }
}
