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
import com.zw3rk.bean.wallet.core.BuiltTransaction;
import com.zw3rk.bean.wallet.core.CoinSelector;
import com.zw3rk.bean.wallet.core.HdWallet;
import com.zw3rk.bean.wallet.core.Signer;
import com.zw3rk.bean.wallet.core.TransactionBuilder;
import com.zw3rk.bean.wallet.node.BeanConnection;
import com.zw3rk.bean.wallet.state.WalletFxStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Supplier;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.layout.VBox;

final class SendPanel {

  private final WalletFxStore store;
  private final Supplier<HdWallet> walletSupplier;
  private final String socketPath;

  private TextField toField;
  private TextField amountField;
  private TextArea logArea;
  private Button sendBtn;

  private static final HexFormat HEX = HexFormat.of();
  private static final int NETWORK = AddressBuilder.NETWORK_TESTNET;

  SendPanel(WalletFxStore store, Supplier<HdWallet> walletSupplier, String socketPath) {
    this.store = store;
    this.walletSupplier = walletSupplier;
    this.socketPath = socketPath;
  }

  VBox build() {
    VBox box = new VBox(12);
    box.setPadding(new Insets(24));
    box.setStyle("-fx-background-color: #f4f4f6;");

    Label title = new Label("Send");
    title.setStyle("-fx-font-size: 18px; -fx-font-weight: bold;");

    toField = new TextField();
    toField.setPromptText("Recipient address (addr_test1...)");

    amountField = new TextField();
    amountField.setPromptText("Amount in ADA");

    sendBtn = new Button("Send");
    sendBtn.setStyle("-fx-background-color: #4a90d9; -fx-text-fill: white; -fx-font-weight: bold;");
    sendBtn.setOnAction(e -> send());

    logArea = new TextArea();
    logArea.setEditable(false);
    logArea.setPrefRowCount(6);
    logArea.setStyle("-fx-font-family: monospace; -fx-font-size: 11px;");

    box.getChildren()
        .addAll(
            title,
            new Label("Recipient:"),
            toField,
            new Label("Amount (ADA):"),
            amountField,
            sendBtn,
            logArea);
    return box;
  }

  private void send() {
    HdWallet wallet = walletSupplier.get();
    if (wallet == null) {
      log("Not connected. Wait for sync to complete.");
      return;
    }

    String toAddr = toField.getText().trim();
    if (toAddr.isEmpty()) {
      log("Enter a recipient address.");
      return;
    }
    double ada;
    try {
      ada = Double.parseDouble(amountField.getText().trim());
    } catch (NumberFormatException e) {
      log("Invalid amount.");
      return;
    }
    long lovelace = (long) (ada * 1_000_000L);
    sendBtn.setDisable(true);
    log("Building transaction...");

    Thread.startVirtualThread(
        () -> {
          try {
            var toDecoded = Bech32.decode(toAddr);
            if (toDecoded == null) {
              Platform.runLater(
                  () -> {
                    log("Invalid address.");
                    sendBtn.setDisable(false);
                  });
              return;
            }

            List<CoinSelector.Utxo> utxos = new ArrayList<>();
            for (var entry : store.current().utxos()) {
              byte[] addr =
                  (entry.address() != null && !entry.address().isEmpty())
                      ? HEX.parseHex(entry.address())
                      : null;
              utxos.add(
                  new CoinSelector.Utxo(
                      HEX.parseHex(entry.txIdHex()), entry.index(), entry.lovelace(), 60, addr));
            }

            if (utxos.isEmpty()) {
              Platform.runLater(
                  () -> {
                    log("No UTxOs available.");
                    sendBtn.setDisable(false);
                  });
              return;
            }

            // Change + signing use the selected account, matching the UTxOs we spend from.
            int account = store.current().activeAccount();
            var changePkHash = wallet.paymentKeyHash(account, HdWallet.ROLE_INTERNAL, 0);
            var changeAddr = AddressBuilder.buildEnterpriseAddress(changePkHash, NETWORK);
            var changeAddrBytes = Bech32.decode(changeAddr).data();

            BuiltTransaction built =
                TransactionBuilder.build(
                    utxos,
                    toDecoded.data(),
                    lovelace,
                    changeAddrBytes,
                    TransactionBuilder.DEFAULT_MIN_FEE_A,
                    TransactionBuilder.DEFAULT_MIN_FEE_B,
                    System.currentTimeMillis() / 1000 + 7200);

            if (built == null) {
              Platform.runLater(
                  () -> {
                    log("Insufficient funds.");
                    sendBtn.setDisable(false);
                  });
              return;
            }

            Platform.runLater(
                () ->
                    log(
                        String.format(
                            "Fee: %.6f ADA  Change: %.6f ADA",
                            built.fee() / 1_000_000.0, built.change() / 1_000_000.0)));

            byte[] signedTx = Signer.sign(built, wallet, account, NETWORK);
            byte[] txId = Blake2b.hash256(built.bodyCbor());

            byte[] genTx =
                new CborWriter()
                    .writeArrayHeader(2)
                    .writeUInt(6)
                    .writeEncoded(signedTx)
                    .toByteArray();

            try (BeanConnection conn = BeanConnection.connect(Path.of(socketPath), 2)) {
              LocalTxSubmissionMessage msg =
                  LocalTxSubmissionClient.submit(conn.submitChannel(), genTx);
              final String txIdHex = HEX.formatHex(txId);
              if (msg instanceof LocalTxSubmissionMessage.AcceptTx) {
                Platform.runLater(
                    () -> {
                      log("Submitted: " + txIdHex);
                      log("Track with: cardano-cli query utxo --tx-in " + txIdHex + "#0");
                      sendBtn.setDisable(false);
                    });
              } else {
                Platform.runLater(
                    () -> {
                      log("Rejected: " + msg);
                      sendBtn.setDisable(false);
                    });
              }
            }
          } catch (Exception e) {
            Platform.runLater(
                () -> {
                  log("Error: " + e.getMessage());
                  sendBtn.setDisable(false);
                });
          }
        });
  }

  private void log(String message) {
    logArea.appendText(message + "\n");
  }
}
