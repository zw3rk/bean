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

import com.zw3rk.bean.wallet.state.WalletState;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Circle;

/**
 * Top hero banner (gradient): shows either the selected account (name · address · balance) or the
 * Global Portfolio Summary (multi-account status dots · total balance). Switched by the sidebar
 * selection; balances update live from the store.
 */
final class HeroBanner extends HBox {

  private final Label title;
  private final Label statusLabel;
  private final HBox statusDotsRow;
  private final Circle[] statusDots;
  private final Label addressLabel;
  private final Button copyButton;
  private final HBox subtitleRow;
  private final Label balanceCaption;
  private final Label balanceAda;
  private final Label balanceUsd;

  // Illustrative only — there is no price feed yet; the rate is shown so the figure isn't mistaken
  // for a live quote.
  private static final double ILLUSTRATIVE_USD_PER_ADA = 0.35;

  private String currentAddress = "";

  HeroBanner() {
    getStyleClass().add("hero-banner");
    setAlignment(Pos.CENTER_LEFT);
    setPadding(new Insets(24));
    HBox.setHgrow(this, Priority.ALWAYS);

    // Left: title + subtitle (status dots for global, address + copy for an account)
    VBox left = new VBox(8);
    left.setAlignment(Pos.CENTER_LEFT);

    title = new Label("Global Portfolio Summary");
    title.getStyleClass().add("hero-title");

    statusLabel = new Label("Multi-account status");
    statusLabel.getStyleClass().add("hero-subtitle");
    statusDotsRow = new HBox(5);
    statusDotsRow.setAlignment(Pos.CENTER_LEFT);
    statusDots = new Circle[WalletState.ACCOUNTS_PER_WALLET];
    for (int i = 0; i < statusDots.length; i++) {
      statusDots[i] = new Circle(4);
      statusDots[i].getStyleClass().add("status-dot-inactive");
      statusDotsRow.getChildren().add(statusDots[i]);
    }

    addressLabel = new Label("");
    addressLabel.getStyleClass().add("hero-subtitle");
    addressLabel.setStyle("-fx-font-family: monospace;");
    copyButton = new Button("⧉");
    copyButton.getStyleClass().add("hero-copy-btn");
    copyButton.setTooltip(new Tooltip("Copy address"));
    copyButton.setOnAction(e -> copyAddress());

    subtitleRow = new HBox(8);
    subtitleRow.setAlignment(Pos.CENTER_LEFT);
    subtitleRow.getChildren().addAll(statusLabel, statusDotsRow);
    left.getChildren().addAll(title, subtitleRow);

    // Right: balance caption + ADA + USD
    HBox spacer = new HBox();
    HBox.setHgrow(spacer, Priority.ALWAYS);
    VBox right = new VBox(4);
    right.setAlignment(Pos.CENTER_RIGHT);
    balanceCaption = new Label("Total Global Balance");
    balanceCaption.getStyleClass().add("hero-balance-label");
    balanceAda = new Label("0.000000 ADA");
    balanceAda.getStyleClass().add("hero-balance-ada");
    balanceUsd = new Label("");
    balanceUsd.getStyleClass().add("hero-balance-usd");
    right.getChildren().addAll(balanceCaption, balanceAda, balanceUsd);

    getChildren().addAll(left, spacer, right);
  }

  /** Show the whole-portfolio view: total across all accounts + how many are synced. */
  void showGlobal(long globalLovelace, int accountsSynced) {
    title.setText("Global Portfolio Summary");
    subtitleRow.getChildren().setAll(statusLabel, statusDotsRow);
    for (int i = 0; i < statusDots.length; i++) {
      statusDots[i]
          .getStyleClass()
          .setAll(i < accountsSynced ? "status-dot-active" : "status-dot-inactive");
    }
    balanceCaption.setText("Total Global Balance");
    setBalance(globalLovelace);
  }

  /** Show one wallet aggregated across its accounts: wallet name + total + per-account dots. */
  void showWallet(String walletName, long lovelace, int accountsSynced) {
    title.setText(walletName == null ? "Wallet" : walletName);
    statusLabel.setText("All accounts");
    subtitleRow.getChildren().setAll(statusLabel, statusDotsRow);
    for (int i = 0; i < statusDots.length; i++) {
      statusDots[i]
          .getStyleClass()
          .setAll(i < accountsSynced ? "status-dot-active" : "status-dot-inactive");
    }
    balanceCaption.setText("Wallet Balance");
    setBalance(lovelace);
  }

  /** Show a single account: its name, receive address (copyable), and balance. */
  void showAccount(String accountName, String address, long lovelace) {
    title.setText(accountName);
    currentAddress = address;
    addressLabel.setText(shorten(address));
    addressLabel.setTooltip(new Tooltip(address));
    subtitleRow.getChildren().setAll(addressLabel, copyButton);
    balanceCaption.setText("Total Balance");
    setBalance(lovelace);
  }

  private void setBalance(long lovelace) {
    balanceAda.setText(WalletState.formatAda(lovelace));
    double ada = lovelace / 1_000_000.0;
    balanceUsd.setText(
        String.format(
            "≈ $%,.2f  (illustrative @ $%.2f)",
            ada * ILLUSTRATIVE_USD_PER_ADA, ILLUSTRATIVE_USD_PER_ADA));
  }

  private void copyAddress() {
    if (currentAddress == null || currentAddress.isEmpty()) {
      return;
    }
    ClipboardContent content = new ClipboardContent();
    content.putString(currentAddress);
    Clipboard.getSystemClipboard().setContent(content);
  }

  /** Truncate a bech32 address to {@code addr…tail} for the banner. */
  private static String shorten(String address) {
    if (address == null || address.length() <= 20) {
      return address == null ? "" : address;
    }
    return address.substring(0, 12) + "…" + address.substring(address.length() - 6);
  }
}
