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

import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;

/**
 * Top hero banner with gradient background, Cardano star icon, and aggregate balance display.
 * Binds to WalletFxStore for live data.
 */
final class HeroBanner extends HBox {

  private final Label balanceAda;
  private final Label balanceUsd;
  private final Circle[] statusDots;

  HeroBanner() {
    getStyleClass().add("hero-banner");
    setAlignment(Pos.CENTER_LEFT);
    setPadding(new Insets(24));
    HBox.setHgrow(this, Priority.ALWAYS);

    // Left: icon + title + status
    VBox left = new VBox(6);
    left.setAlignment(Pos.CENTER_LEFT);

    Label title = new Label("Global Portfolio Summary");
    title.getStyleClass().add("hero-title");

    HBox statusRow = new HBox(6);
    statusRow.setAlignment(Pos.CENTER_LEFT);
    Label statusLabel = new Label("Multi-account status");
    statusLabel.getStyleClass().add("hero-subtitle");

    statusDots = new Circle[5];
    for (int i = 0; i < 5; i++) {
      statusDots[i] = new Circle(4);
      statusDots[i].getStyleClass().add(i < 4 ? "status-dot-active" : "status-dot-inactive");
      statusRow.getChildren().add(statusDots[i]);
    }

    left.getChildren().addAll(title,
        new HBox(6, statusLabel, statusRow));

    // Right: balance
    VBox right = new VBox(4);
    right.setAlignment(Pos.TOP_RIGHT);
    HBox spacer = new HBox();
    HBox.setHgrow(spacer, Priority.ALWAYS);

    Label balLabel = new Label("TOTAL GLOBAL BALANCE");
    balLabel.getStyleClass().add("hero-balance-label");

    balanceAda = new Label("0.000000 ADA");
    balanceAda.getStyleClass().add("hero-balance-ada");

    balanceUsd = new Label("≈ $0.00 USD");
    balanceUsd.getStyleClass().add("hero-balance-usd");

    right.getChildren().addAll(balLabel, balanceAda, balanceUsd);

    getChildren().addAll(left, spacer, right);
  }

  void updateBalance(long lovelace) {
    double ada = lovelace / 1_000_000.0;
    balanceAda.setText(String.format("%.6f ADA", ada));
    balanceUsd.setText(String.format("≈ $%.2f USD", ada * 0.35)); // placeholder USD rate
  }
}
