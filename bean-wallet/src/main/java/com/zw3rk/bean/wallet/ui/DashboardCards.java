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
import javafx.scene.control.ProgressBar;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.cell.PropertyValueFactory;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.RowConstraints;
import javafx.scene.layout.VBox;

/**
 * 2×2 dashboard card grid: Asset Breakdown doughnut, Staking Overview progress,
 * Recent Activity TableView, Native Tokens list.
 */
final class DashboardCards extends GridPane {

  private final PieChart assetChart;
  private final Label stakingCounter;
  private final ProgressBar stakingBar;
  private final TableView<ActivityRow> activityTable;
  private final ObservableList<ActivityRow> activityData = FXCollections.observableArrayList();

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

    // Card 1: Asset Breakdown
    VBox card1 = buildCard("Global Asset Breakdown");
    assetChart = new PieChart();
    assetChart.setData(FXCollections.observableArrayList(
        new PieChart.Data("ADA", 70),
        new PieChart.Data("Native Tokens", 25),
        new PieChart.Data("Other", 5)));
    assetChart.setLabelsVisible(false);
    assetChart.setLegendVisible(false);
    assetChart.setMaxSize(180, 180);

    // Legend
    VBox legend = new VBox(6);
    legend.setAlignment(Pos.CENTER_LEFT);
    legend.getChildren().addAll(
        legendRow("#0033ad", "ADA: 70%"),
        legendRow("#02a359", "Native Tokens: 25%"),
        legendRow("#94a3b8", "Other Assets: 5%"));
    HBox chartRow = new HBox(16, assetChart, legend);
    chartRow.setAlignment(Pos.CENTER);
    card1.getChildren().add(chartRow);
    add(card1, 0, 0);

    // Card 2: Staking Overview
    VBox card2 = buildCard("Staking Overview");
    stakingCounter = new Label("0 Accounts Staking");
    stakingCounter.setStyle("-fx-font-size: 13px; -fx-font-weight: 500;");
    stakingBar = new ProgressBar(0);
    stakingBar.setPrefWidth(Double.MAX_VALUE);
    stakingBar.setStyle("-fx-accent: #02a359;");
    HBox.setHgrow(stakingBar, Priority.ALWAYS);
    Label stakingSub = new Label("Current progress");
    stakingSub.setStyle("-fx-font-size: 11px; -fx-text-fill: #60606a;");
    card2.getChildren().addAll(stakingCounter, stakingBar, stakingSub);
    add(card2, 1, 0);

    // Card 3: Recent Activity
    VBox card3 = buildCard("Global Recent Activity");
    activityTable = new TableView<>();
    activityTable.setItems(activityData);
    activityTable.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY);
    activityTable.setPrefHeight(160);

    TableColumn<ActivityRow, String> typeCol = new TableColumn<>("Type");
    typeCol.setCellValueFactory(r -> r.getValue().typeProperty());
    TableColumn<ActivityRow, String> amountCol = new TableColumn<>("Amount");
    amountCol.setCellValueFactory(r -> r.getValue().amountProperty());
    TableColumn<ActivityRow, String> statusCol = new TableColumn<>("Status");
    statusCol.setCellValueFactory(r -> r.getValue().statusProperty());

    activityTable.getColumns().addAll(typeCol, amountCol, statusCol);
    card3.getChildren().add(activityTable);
    add(card3, 0, 1);

    // Card 4: Native Tokens
    VBox card4 = buildCard("Global Native Tokens");
    Label tokenPlaceholder = new Label("No native tokens found");
    tokenPlaceholder.setStyle("-fx-text-fill: #60606a; -fx-font-size: 12px;");
    card4.getChildren().add(tokenPlaceholder);
    add(card4, 1, 1);

    // Bind to state
    store.stateProperty().addListener((obs, old, s) -> updateFromState(s));
  }

  private void updateFromState(WalletState s) {
    // Update staking counter
    int walletCount = s.wallets().size();
    stakingCounter.setText(walletCount + " Accounts");
    stakingBar.setProgress(walletCount > 0 ? 0.85 : 0);

    // Update activity (placeholder)
    activityData.clear();
    if (!s.utxos().isEmpty()) {
      activityData.add(new ActivityRow("Received", "+100.00 ADA", "Confirmed"));
    }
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

  private HBox legendRow(String color, String label) {
    javafx.scene.shape.Rectangle rect = new javafx.scene.shape.Rectangle(10, 10);
    rect.setFill(javafx.scene.paint.Color.valueOf(color));
    Label lbl = new Label(label);
    lbl.setStyle("-fx-font-size: 12px;");
    return new HBox(6, rect, lbl);
  }

  /** A row in the activity table. */
  public static class ActivityRow {
    private final javafx.beans.property.SimpleStringProperty type;
    private final javafx.beans.property.SimpleStringProperty amount;
    private final javafx.beans.property.SimpleStringProperty status;

    public ActivityRow(String type, String amount, String status) {
      this.type = new javafx.beans.property.SimpleStringProperty(type);
      this.amount = new javafx.beans.property.SimpleStringProperty(amount);
      this.status = new javafx.beans.property.SimpleStringProperty(status);
    }

    public javafx.beans.property.SimpleStringProperty typeProperty() { return type; }
    public javafx.beans.property.SimpleStringProperty amountProperty() { return amount; }
    public javafx.beans.property.SimpleStringProperty statusProperty() { return status; }
  }
}
