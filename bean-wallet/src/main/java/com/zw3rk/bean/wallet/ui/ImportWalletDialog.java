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

import com.zw3rk.bean.wallet.core.Bip39;
import com.zw3rk.bean.wallet.core.HdWallet;
import com.zw3rk.bean.wallet.state.WalletAction;
import com.zw3rk.bean.wallet.state.WalletFxStore;
import com.zw3rk.bean.wallet.vault.WalletVault;
import java.util.HexFormat;
import java.util.Optional;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Line;
import javafx.scene.shape.SVGPath;
import javafx.stage.Modality;
import javafx.stage.Stage;

/**
 * Modal dialog for importing wallets via recovery phrase or private key. Follows the spec: notebook
 * icon for mnemonic, key icon for private key, separator line, hardware wallet checkbox footer.
 */
final class ImportWalletDialog {

  /** The outcome of an import: the wallet plus the secret needed to persist (encrypt) it. */
  record Imported(String name, HdWallet wallet, WalletVault.Kind kind, String secret) {}

  private final WalletFxStore store;
  private final Stage stage;
  private Optional<Imported> result = Optional.empty();
  private static final HexFormat HEX = HexFormat.of();

  ImportWalletDialog(WalletFxStore store) {
    this.store = store;
    this.stage = new Stage();
    stage.initModality(Modality.APPLICATION_MODAL);
    stage.setTitle("Import Wallet");

    VBox root = new VBox();
    root.getStyleClass().add("import-modal-bg");
    root.setPadding(new Insets(20));
    root.setSpacing(16);

    // Section A: Mnemonic
    HBox mnemonicSection = buildMnemonicSection();
    root.getChildren().add(mnemonicSection);

    // Separator
    Line sep = new Line(0, 0, 410, 0);
    sep.setStroke(javafx.scene.paint.Color.valueOf("#e2e8f0"));
    root.getChildren().add(sep);

    // Section B: Private Key
    HBox keySection = buildKeySection();
    root.getChildren().add(keySection);

    // Footer checkbox
    CheckBox hwCheck = new CheckBox("Hardware Wallet Import (Ledger/Trezor)");
    hwCheck.setStyle("-fx-font-size: 11px;");
    hwCheck.setDisable(true); // placeholder
    VBox.setMargin(hwCheck, new Insets(10, 0, 0, 0));
    root.getChildren().add(hwCheck);

    Scene scene = new Scene(root, 460, 440);
    Stylesheets.load(scene.getRoot());
    stage.setScene(scene);
  }

  private HBox buildMnemonicSection() {
    HBox box = new HBox(14);
    box.setAlignment(Pos.TOP_LEFT);

    // Notebook icon
    SVGPath notebook = new SVGPath();
    notebook.setContent(
        "M4 2h12a2 2 0 012 2v16a2 2 0 01-2 2H4a2 2 0 01-2-2V4a2 2 0 012-2zm0 2v16h12V4H4zm2"
            + " 3h8v2H6V7zm0 4h8v2H6v-2zm0 4h5v2H6v-2z");
    notebook.setFill(javafx.scene.paint.Color.valueOf("#0033ad"));
    notebook.setScaleX(4);
    notebook.setScaleY(4);
    VBox.setMargin(notebook, new Insets(4, 0, 0, 0));

    VBox form = new VBox(8);
    Label title = new Label("Restore via Recovery Phrase");
    title.getStyleClass().add("import-section-title");

    Label instr = new Label("Input 12, 15, or 24 word mnemonics");
    instr.getStyleClass().add("import-instruction");

    TextArea mnemonicArea = new TextArea();
    mnemonicArea.setPromptText("Input 12, 15, 24 word mnemonics...");
    mnemonicArea.setPrefRowCount(3);
    mnemonicArea.setWrapText(true);
    mnemonicArea.getStyleClass().add("import-text-area");

    Button restoreBtn = new Button("Restore Wallet");
    restoreBtn.getStyleClass().add("import-btn");

    Label mnemonicError = new Label();
    mnemonicError.setStyle("-fx-text-fill: #ef4444; -fx-font-size: 11px;");
    mnemonicError.setVisible(false);

    restoreBtn.setOnAction(
        e -> {
          String words = mnemonicArea.getText().trim();
          mnemonicArea.setStyle("");
          mnemonicError.setVisible(false);
          if (Bip39.validate(words)) {
            HdWallet wallet = HdWallet.fromMnemonic(words);
            String name = "Wallet " + (store.current().wallets().size() + 1);
            store.dispatch(new WalletAction.AddWallet(name, wallet));
            result = Optional.of(new Imported(name, wallet, WalletVault.Kind.MNEMONIC, words));
            stage.close();
          } else {
            mnemonicArea.setStyle("-fx-border-color: #ef4444; -fx-border-radius: 4;");
            mnemonicError.setText("Invalid recovery phrase. Check the words and try again.");
            mnemonicError.setVisible(true);
          }
        });

    form.getChildren().addAll(title, instr, mnemonicArea, mnemonicError, restoreBtn);
    HBox.setHgrow(form, Priority.ALWAYS);
    box.getChildren().addAll(notebook, form);
    return box;
  }

  private HBox buildKeySection() {
    HBox box = new HBox(14);
    box.setAlignment(Pos.TOP_LEFT);

    // Key icon
    SVGPath key = new SVGPath();
    key.setContent(
        "M12 0a7 7 0 00-7 7c0 2.4 1.2 4.5 3 5.7V17l3 3v-3h3v-3h3v-3l-1.4-1.4A7 7 0 0012 0zm0 2a5 5"
            + " 0 110 10A5 5 0 0112 2zm0 3a2 2 0 100 4 2 2 0 000-4z");
    key.setFill(javafx.scene.paint.Color.valueOf("#f59e0b"));
    key.setScaleX(1.6);
    key.setScaleY(1.6);
    VBox.setMargin(key, new Insets(4, 0, 0, 0));

    VBox form = new VBox(8);
    Label title = new Label("Import via Private Key");
    title.getStyleClass().add("import-section-title");

    Label instr = new Label("Paste private key hex string");
    instr.getStyleClass().add("import-instruction");

    TextField keyField = new TextField();
    keyField.setPromptText("Paste private key hex string");
    keyField.getStyleClass().add("import-text-field");

    Button importBtn = new Button("Import Key");
    importBtn.getStyleClass().add("import-btn");

    Label keyError = new Label();
    keyError.setStyle("-fx-text-fill: #ef4444; -fx-font-size: 11px;");
    keyError.setVisible(false);

    importBtn.setOnAction(
        e -> {
          String hex = keyField.getText().trim();
          keyField.setStyle("");
          keyError.setVisible(false);
          try {
            byte[] pk = HEX.parseHex(hex);
            HdWallet wallet = HdWallet.fromPrivateKey(pk);
            String name = "Imported Key";
            store.dispatch(new WalletAction.AddWallet(name, wallet));
            result = Optional.of(new Imported(name, wallet, WalletVault.Kind.PRIVATE_KEY, hex));
            stage.close();
          } catch (Exception ex) {
            keyField.setStyle("-fx-border-color: #ef4444; -fx-border-radius: 4;");
            keyError.setText("Invalid hex key. Must be 64 hex characters (32 bytes).");
            keyError.setVisible(true);
          }
        });

    form.getChildren().addAll(title, instr, keyField, keyError, importBtn);
    HBox.setHgrow(form, Priority.ALWAYS);
    box.getChildren().addAll(key, form);
    return box;
  }

  Optional<Imported> showAndWait() {
    stage.showAndWait();
    return result;
  }
}
