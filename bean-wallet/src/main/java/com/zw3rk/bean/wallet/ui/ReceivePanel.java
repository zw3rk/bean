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

import com.zw3rk.bean.wallet.core.AddressBuilder;
import com.zw3rk.bean.wallet.core.HdWallet;
import com.zw3rk.bean.wallet.state.WalletFxStore;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.image.ImageView;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;

/**
 * Receive view: a QR for the selected account's receive address, the address itself (copyable), a
 * "Generate New Address" control (next receive index), and an optional requested amount encoded as
 * a CIP-13 {@code web+cardano:} URI. Tracks the selected account from the store.
 */
final class ReceivePanel {

  private final WalletFxStore store;
  private final int network;

  private final ImageView qr = new ImageView();
  private final Label addressLabel = new Label();
  private final Label captionLabel = new Label();
  private final TextField amountField = new TextField();

  private int activeAccount = -1; // forces a render on first state
  private int receiveIndex = 0;

  ReceivePanel(WalletFxStore store, int network) {
    this.store = store;
    this.network = network;
  }

  VBox build() {
    VBox box = new VBox(14);
    box.setPadding(new Insets(24));
    box.setStyle("-fx-background-color: #f4f4f6;");
    box.setAlignment(Pos.TOP_CENTER);

    Label title = new Label("Receive Funds");
    title.setStyle("-fx-font-size: 18px; -fx-font-weight: bold;");
    title.setMaxWidth(Double.MAX_VALUE);

    qr.setFitWidth(220);
    qr.setFitHeight(220);
    VBox qrFrame = new VBox(qr);
    qrFrame.setAlignment(Pos.CENTER);
    qrFrame.setPadding(new Insets(12));
    qrFrame.setStyle("-fx-background-color: white; -fx-background-radius: 8;");
    qrFrame.setMaxWidth(244);

    captionLabel.setStyle("-fx-font-size: 12px; -fx-text-fill: #60606a;");

    addressLabel.setWrapText(true);
    addressLabel.setMaxWidth(420);
    addressLabel.setStyle(
        "-fx-font-family: monospace; -fx-font-size: 11px; -fx-background-color: white;"
            + " -fx-padding: 8; -fx-background-radius: 4; -fx-border-color: #cbd5e1;"
            + " -fx-border-radius: 4;");

    Button copyBtn = new Button("Copy");
    copyBtn.setOnAction(e -> copy());
    Button newAddrBtn = new Button("Generate New Address");
    newAddrBtn.setOnAction(
        e -> {
          receiveIndex++;
          render();
        });
    HBox addrButtons = new HBox(8, copyBtn, newAddrBtn);
    addrButtons.setAlignment(Pos.CENTER);

    Label reqLabel = new Label("Request a specific amount (optional)");
    reqLabel.setStyle("-fx-font-size: 12px; -fx-text-fill: #60606a;");
    amountField.setPromptText("ADA");
    amountField.setMaxWidth(160);
    Button updateBtn = new Button("Update QR");
    updateBtn.setOnAction(e -> render());
    HBox reqRow = new HBox(8, amountField, updateBtn);
    reqRow.setAlignment(Pos.CENTER);

    box.getChildren()
        .addAll(title, qrFrame, captionLabel, addressLabel, addrButtons, reqLabel, reqRow);

    // Re-render when the selected account changes; reset to the first receive address.
    store
        .stateProperty()
        .addListener(
            (obs, old, s) -> {
              if (s.activeAccount() != activeAccount) {
                activeAccount = s.activeAccount();
                receiveIndex = 0;
                render();
              }
            });
    render();
    return box;
  }

  private String currentAddress() {
    HdWallet w = store.current().activeHdWallet();
    if (w == null) {
      return null;
    }
    int account = store.current().activeAccount();
    return AddressBuilder.buildEnterpriseAddress(
        w.paymentKeyHash(account, 0, receiveIndex), network);
  }

  private void render() {
    String address = currentAddress();
    if (address == null) {
      captionLabel.setText("Import a wallet to receive funds");
      addressLabel.setText("");
      qr.setImage(null);
      return;
    }
    captionLabel.setText(
        "Receiving address for Account "
            + (store.current().activeAccount() + 1)
            + " (#"
            + receiveIndex
            + ")");
    addressLabel.setText(address);
    qr.setImage(QrCode.generate(qrContent(address), 220));
  }

  /** Bare address, or a CIP-13 {@code web+cardano:} payment URI when an amount is requested. */
  private String qrContent(String address) {
    String amount = amountField.getText() == null ? "" : amountField.getText().trim();
    if (amount.isEmpty()) {
      return address;
    }
    try {
      double ada = Double.parseDouble(amount);
      return "web+cardano:" + address + "?amount=" + ada;
    } catch (NumberFormatException ignored) {
      return address;
    }
  }

  private void copy() {
    String address = currentAddress();
    if (address == null) {
      return;
    }
    ClipboardContent content = new ClipboardContent();
    content.putString(address);
    Clipboard.getSystemClipboard().setContent(content);
  }
}
