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
import com.zw3rk.bean.wallet.engine.SyncEngine;
import com.zw3rk.bean.wallet.state.WalletAction;
import com.zw3rk.bean.wallet.state.WalletFxStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Alert.AlertType;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextArea;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;

public final class WalletUiApp extends Application {

  private static String sSocketPath;
  private static String sInitialMnemonic;

  private WalletFxStore store;
  private SyncEngine syncEngine;
  private MainLayout mainLayout;
  private Label balanceLabel;
  private ProgressIndicator spinner;
  private Label syncLabel;
  private SendPanel sendPanel;

  public static void launch(String mnemonic, String socketPath) {
    sInitialMnemonic = mnemonic;
    sSocketPath = socketPath;
    Application.launch(WalletUiApp.class);
  }

  @Override
  public void start(Stage stage) {
    store = new WalletFxStore();

    // Status bar
    HBox statusBar = buildStatusBar();

    // Main content area with tabs
    TabPane tabs = buildTabPane();

    // Check for node
    Path socketPath = Paths.get(sSocketPath);
    if (!Files.exists(socketPath)) {
      syncLabel.setText("Offline — no node at " + sSocketPath);
      syncLabel.setStyle("-fx-text-fill: #c80; -fx-font-size: 11px;");
    }

    // Sidebar in main layout
    mainLayout = new MainLayout(store, this::showImportDialog);
    mainLayout.setView(tabs);

    // Status bar on top, main layout below
    BorderPane root = new BorderPane();
    root.setTop(statusBar);
    root.setCenter(mainLayout);

    Scene scene = new Scene(root, 1200, 720);
    stage.setMinWidth(1024);
    stage.setMinHeight(640);
    stage.setTitle("Cardano Multi-Wallet Manager");
    stage.setScene(scene);
    stage.setOnCloseRequest(e -> Platform.exit());

    Stylesheets.load(scene.getRoot());
    stage.show();

    // Auto-connect or prompt
    if (sInitialMnemonic != null && !sInitialMnemonic.isEmpty()) {
      Thread.startVirtualThread(() -> initWallet(sInitialMnemonic));
    }
  }

  private void initWallet(String mnemonic) {
    if (!Bip39.validate(mnemonic)) {
      Platform.runLater(() -> showError("Invalid mnemonic",
          "The recovery phrase is not valid. Check the words and try again."));
      return;
    }
    HdWallet wallet = HdWallet.fromMnemonic(mnemonic);
    store.dispatch(new WalletAction.AddWallet("Main Wallet", wallet));
    syncEngine = new SyncEngine(store, wallet, sSocketPath);
    syncEngine.triggerSync();
  }

  private HBox buildStatusBar() {
    HBox bar = new HBox(10);
    bar.setStyle("-fx-background-color: #0a1931; -fx-padding: 6 16;");
    bar.setAlignment(javafx.geometry.Pos.CENTER_LEFT);

    spinner = new ProgressIndicator(0);
    spinner.setMaxSize(16, 16);
    spinner.setVisible(false);

    balanceLabel = new Label("0.000000 ADA");
    balanceLabel.setStyle("-fx-font-size: 13px; -fx-font-weight: bold; -fx-text-fill: #ffffff;");

    syncLabel = new Label("");
    syncLabel.setStyle("-fx-font-size: 11px; -fx-text-fill: #94a3b8;");

    HBox spacer = new HBox();
    HBox.setHgrow(spacer, Priority.ALWAYS);

    Button refreshBtn = new Button("Refresh");
    refreshBtn.setStyle(
        "-fx-background-color: transparent; -fx-text-fill: #ffffff; -fx-border-color: #334155; -fx-border-radius: 4; -fx-font-size: 11px;");
    refreshBtn.setOnAction(e -> {
      if (syncEngine != null) syncEngine.triggerSync();
    });

    store.stateProperty().addListener((obs, old, s) -> {
      balanceLabel.setText(s.adaBalanceDisplay());
      spinner.setVisible(s.isSyncing());
      if (s.errorMessage() != null) {
        syncLabel.setText(s.errorMessage());
        syncLabel.setStyle("-fx-text-fill: #f87171; -fx-font-size: 11px;");
      } else if (s.isSyncing()) {
        syncLabel.setText("Syncing...");
      } else if (s.tipSlot() > 0) {
        syncLabel.setText("Slot " + s.tipSlot() + " · " + s.utxos().size() + " UTxOs");
      }
    });

    bar.getChildren().addAll(spinner, balanceLabel, syncLabel, spacer, refreshBtn);
    return bar;
  }

  private TabPane buildTabPane() {
    TabPane tabs = new TabPane();
    tabs.setStyle("-fx-background-color: #f4f4f6;");
    tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);

    Tab dashTab = new Tab("Dashboard");
    dashTab.setContent(buildDashboardContent());
    tabs.getTabs().add(dashTab);

    Tab sendTab = new Tab("Send");
    sendPanel = new SendPanel(store,
        () -> store.current().activeHdWallet(), sSocketPath);
    sendTab.setContent(sendPanel.build());
    tabs.getTabs().add(sendTab);

    Tab receiveTab = new Tab("Receive");
    receiveTab.setContent(buildReceiveContent());
    tabs.getTabs().add(receiveTab);

    Tab historyTab = new Tab("History");
    historyTab.setContent(new TransactionHistoryPanel(store).build());
    tabs.getTabs().add(historyTab);

    return tabs;
  }

  private VBox buildDashboardContent() {
    VBox box = new VBox(16);
    box.setStyle("-fx-padding: 24; -fx-background-color: #f4f4f6;");

    Label title = new Label("Dashboard");
    title.setStyle("-fx-font-size: 18px; -fx-font-weight: bold;");

    Label balance = new Label("0.000000 ADA");
    balance.setStyle("-fx-font-size: 36px; -fx-font-weight: bold;");

    Label utxoCount = new Label("0 UTxOs");
    utxoCount.setStyle("-fx-font-size: 13px; -fx-text-fill: #60606a;");

    store.stateProperty().addListener((obs, old, s) -> {
      balance.setText(s.adaBalanceDisplay());
      utxoCount.setText(s.utxos().size() + " UTxOs");
    });

    box.getChildren().addAll(title, balance, utxoCount);
    return box;
  }

  private VBox buildReceiveContent() {
    VBox box = new VBox(12);
    box.setStyle("-fx-padding: 24; -fx-background-color: #f4f4f6;");

    Label title = new Label("Receive");
    title.setStyle("-fx-font-size: 18px; -fx-font-weight: bold;");

    TextArea addrArea = new TextArea();
    addrArea.setEditable(false);
    addrArea.setPrefRowCount(3);
    addrArea.setStyle("-fx-font-family: monospace; -fx-font-size: 11px;");

    Button showBtn = new Button("Show Addresses");
    showBtn.setOnAction(e -> {
      var w = store.current().activeHdWallet();
      if (w != null) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 5; i++) {
          var pkHash = w.paymentKeyHash(0, 0, i);
          var addr = com.zw3rk.bean.wallet.core.AddressBuilder.buildEnterpriseAddress(
              pkHash, com.zw3rk.bean.wallet.core.AddressBuilder.NETWORK_TESTNET);
          sb.append(addr).append("\n");
        }
        addrArea.setText(sb.toString().trim());
      }
    });

    Button copyBtn = new Button("Copy");
    copyBtn.setOnAction(e -> {
      String text = addrArea.getText();
      if (!text.isEmpty()) {
        var content = new javafx.scene.input.ClipboardContent();
        content.putString(text.lines().findFirst().orElse(""));
        javafx.scene.input.Clipboard.getSystemClipboard().setContent(content);
      }
    });

    HBox btns = new HBox(8, showBtn, copyBtn);
    box.getChildren().addAll(title, btns, addrArea);
    return box;
  }

  private void showImportDialog() {
    var dialog = new ImportWalletDialog(store);
    dialog.showAndWait().ifPresent(wallet -> {
      syncEngine = new SyncEngine(store, wallet, sSocketPath);
      syncEngine.triggerSync();
    });
  }

  private static void showError(String title, String message) {
    Platform.runLater(() -> {
      Alert alert = new Alert(AlertType.ERROR);
      alert.setTitle(title);
      alert.setHeaderText(null);
      alert.setContentText(message);
      alert.showAndWait();
    });
  }
}
