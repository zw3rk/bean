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

import java.util.Optional;
import javafx.application.Platform;
import javafx.event.ActionEvent;
import javafx.geometry.Insets;
import javafx.scene.Node;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.scene.layout.VBox;

/**
 * Small modal passphrase prompts for the encrypted wallet vault: {@link #unlock()} on launch and
 * {@link #setNew()} when first persisting a wallet. Returns the entered passphrase as a {@code
 * char[]} so the caller can zero it after use.
 */
final class PassphraseDialog {

  private PassphraseDialog() {}

  /** Minimum passphrase length we accept when setting a new one. */
  private static final int MIN_LENGTH = 8;

  /** Prompt to unlock an existing vault. Empty if the user cancels. */
  static Optional<char[]> unlock() {
    Dialog<char[]> dialog = new Dialog<>();
    dialog.setTitle("Unlock Wallet");
    dialog.setHeaderText("Enter your wallet passphrase to unlock");
    ButtonType unlock = new ButtonType("Unlock", ButtonBar.ButtonData.OK_DONE);
    dialog.getDialogPane().getButtonTypes().addAll(unlock, ButtonType.CANCEL);

    PasswordField field = new PasswordField();
    field.setPromptText("Passphrase");
    VBox box = new VBox(8, new Label("Passphrase:"), field);
    box.setPadding(new Insets(10));
    dialog.getDialogPane().setContent(box);
    Platform.runLater(field::requestFocus);

    dialog.setResultConverter(bt -> bt == unlock ? field.getText().toCharArray() : null);
    return dialog.showAndWait();
  }

  /**
   * Prompt to choose a new passphrase (entered twice). Empty if the user cancels; the OK button is
   * blocked until the entries are long enough and match.
   */
  static Optional<char[]> setNew() {
    Dialog<char[]> dialog = new Dialog<>();
    dialog.setTitle("Set Wallet Passphrase");
    dialog.setHeaderText("Choose a passphrase to encrypt this wallet on disk");
    ButtonType save = new ButtonType("Save", ButtonBar.ButtonData.OK_DONE);
    dialog.getDialogPane().getButtonTypes().addAll(save, ButtonType.CANCEL);

    PasswordField first = new PasswordField();
    first.setPromptText("Passphrase");
    PasswordField confirm = new PasswordField();
    confirm.setPromptText("Confirm passphrase");
    Label error = new Label();
    error.setStyle("-fx-text-fill: #ef4444; -fx-font-size: 11px;");
    error.setVisible(false);

    VBox box = new VBox(8, new Label("Passphrase:"), first, confirm, error);
    box.setPadding(new Insets(10));
    dialog.getDialogPane().setContent(box);
    Platform.runLater(first::requestFocus);

    // Validate on OK without closing the dialog when invalid.
    Node saveButton = dialog.getDialogPane().lookupButton(save);
    saveButton.addEventFilter(
        ActionEvent.ACTION,
        ev -> {
          if (first.getText().length() < MIN_LENGTH) {
            error.setText("Use at least " + MIN_LENGTH + " characters.");
            error.setVisible(true);
            ev.consume();
          } else if (!first.getText().equals(confirm.getText())) {
            error.setText("Passphrases do not match.");
            error.setVisible(true);
            ev.consume();
          }
        });

    dialog.setResultConverter(bt -> bt == save ? first.getText().toCharArray() : null);
    return dialog.showAndWait();
  }
}
