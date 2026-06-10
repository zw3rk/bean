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
import com.zw3rk.bean.wallet.core.Bip39;
import com.zw3rk.bean.wallet.core.HdWallet;
import com.zw3rk.bean.wallet.engine.SyncEngine;
import com.zw3rk.bean.wallet.state.WalletAction;
import com.zw3rk.bean.wallet.state.WalletFxStore;
import com.zw3rk.bean.wallet.state.WalletState;
import com.zw3rk.bean.wallet.vault.WalletVault;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Alert.AlertType;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.TextArea;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.stage.Stage;

public final class WalletUiApp extends Application {

  private static String sSocketPath;
  private static String sInitialMnemonic;
  private static int sNetwork = AddressBuilder.NETWORK_TESTNET;

  private WalletFxStore store;
  private SyncEngine syncEngine;
  // Encrypted-vault session state: the passphrase held after unlock/set (for re-saving), and the
  // persisted wallet secrets. Held in memory only for the session.
  private char[] sessionPassphrase;
  private final List<WalletVault.StoredWallet> storedWallets = new ArrayList<>();
  private MainLayout mainLayout;
  private HeroBanner heroBanner;
  // True when the sidebar's "Global Portfolio Summary" is selected; false when an account is.
  private boolean globalView = true;
  private DashboardCards dashboardCards;
  private SendPanel sendPanel;
  private VBox receiveView;
  private TransactionHistoryPanel historyPanel;
  private ProgressIndicator spinner;
  private Label syncLabel;
  private Circle statusDot;
  private VBox centerContent;
  private StackPane tabContent;

  public static void launch(String mnemonic, String socketPath) {
    sInitialMnemonic = mnemonic;
    sSocketPath = socketPath;
    Application.launch(WalletUiApp.class);
  }

  @Override
  public void start(Stage stage) {
    store = new WalletFxStore();

    // Main content area with portfolio dashboard
    centerContent = buildPortfolioView();

    // Sidebar in main layout — WalletUiApp handles selection (it owns the SyncEngine).
    mainLayout = new MainLayout(store, this::onSidebarSelect, this::importWallet);
    mainLayout.setView(centerContent);

    // Main layout fills the window; a slim footer reports slot / node status / sync below it.
    HBox footer = buildFooterBar();
    BorderPane root = new BorderPane();
    root.setCenter(mainLayout);
    root.setBottom(footer);

    Scene scene = new Scene(root, 1200, 720);
    stage.setMinWidth(1024);
    stage.setMinHeight(640);
    stage.setTitle("Cardano Multi-Wallet Manager");
    stage.setScene(scene);
    stage.setOnCloseRequest(
        e -> {
          if (syncEngine != null) syncEngine.stop();
          Platform.exit();
        });

    Stylesheets.load(scene.getRoot());
    stage.show();

    // Auto-connect if a mnemonic was provided on the CLI; otherwise offer to unlock a saved vault.
    // Failing both, the sidebar "+ Add/Import" button drives the GUI flow.
    if (sInitialMnemonic != null && !sInitialMnemonic.isEmpty()) {
      Thread.startVirtualThread(() -> initWallet(sInitialMnemonic));
    } else if (WalletVault.exists(vaultPath())) {
      unlockVault();
    }
  }

  /** Location of the encrypted wallet vault — under the user's home, independent of the CWD. */
  private static Path vaultPath() {
    return Path.of(System.getProperty("user.home"), ".cardano-bean", "wallet.bnv");
  }

  /**
   * Prompt for the vault passphrase and load saved wallets, retrying on a wrong passphrase. On
   * success the wallets are added to the store and the active one starts auto-syncing.
   */
  private void unlockVault() {
    while (true) {
      Optional<char[]> entered = PassphraseDialog.unlock();
      if (entered.isEmpty()) {
        return; // user cancelled — start with no wallet loaded
      }
      char[] pass = entered.get();
      try {
        List<WalletVault.StoredWallet> loaded = WalletVault.load(vaultPath(), pass);
        sessionPassphrase = pass;
        storedWallets.clear();
        storedWallets.addAll(loaded);
        for (WalletVault.StoredWallet sw : loaded) {
          store.dispatch(new WalletAction.AddWallet(sw.name(), WalletVault.toHdWallet(sw)));
        }
        HdWallet active = store.current().activeHdWallet();
        if (active != null) {
          if (syncEngine != null) syncEngine.stop();
          syncEngine = new SyncEngine(store, active, sSocketPath, sNetwork);
          syncEngine.startAutoSync();
        }
        return;
      } catch (GeneralSecurityException wrongPassphrase) {
        showError("Unlock failed", "Wrong passphrase. Please try again.");
      } catch (Exception e) {
        showError("Unlock failed", "Could not read the wallet vault: " + e.getMessage());
        return;
      }
    }
  }

  /** Persist the current set of wallets to the encrypted vault under the session passphrase. */
  private void saveVault() {
    if (sessionPassphrase == null) return;
    try {
      WalletVault.save(vaultPath(), storedWallets, sessionPassphrase);
    } catch (Exception e) {
      showError("Save failed", "Could not save the wallet: " + e.getMessage());
    }
  }

  private void showSettings() {
    javafx.scene.control.TextInputDialog dialog =
        new javafx.scene.control.TextInputDialog(sSocketPath);
    dialog.setTitle("Settings");
    dialog.setHeaderText("Node Socket Path");
    dialog.setContentText("Socket:");
    dialog.setGraphic(null);
    dialog
        .showAndWait()
        .ifPresent(
            path -> {
              sSocketPath = path;
              syncLabel.setText("Socket: " + path);
              syncLabel.setStyle("-fx-text-fill: #94a3b8; -fx-font-size: 11px;");
            });
  }

  /**
   * Sidebar selection: pick the wallet/account and force an immediate re-sync scoped to it, so the
   * dashboard, send, receive and history panels (all bound to the store) reflect the new selection.
   */
  private void onSidebarSelect(SidebarView.SidebarNode node) {
    switch (node) {
      case SidebarView.SidebarNode.AccountNode(var wallet, int accountIndex, var label) -> {
        globalView = false;
        selectAccount(accountIndex);
      }
      case SidebarView.SidebarNode.WalletNode(var name, var desc) -> {
        globalView = false;
        store.dispatch(new WalletAction.SwitchWallet(name));
        selectAccount(0);
      }
      case SidebarView.SidebarNode.GlobalPortfolio() -> {
        globalView = true;
        store.dispatch(new WalletAction.SelectAccount(0));
        refreshHero(store.current());
      }
    }
  }

  /**
   * Select a derivation account. Every account is kept synced continuously, so this only changes
   * the view — it updates instantly from already-synced state, with no re-sync.
   */
  private void selectAccount(int accountIndex) {
    store.dispatch(new WalletAction.SelectAccount(accountIndex));
  }

  /** Reflect the current selection in the hero banner: the whole portfolio, or a single account. */
  private void refreshHero(WalletState s) {
    if (globalView || s.activeHdWallet() == null) {
      heroBanner.showGlobal(s.globalLovelaceBalance(), s.accounts().size());
    } else {
      HdWallet w = s.activeHdWallet();
      int account = s.activeAccount();
      String address =
          AddressBuilder.buildEnterpriseAddress(w.paymentKeyHash(account, 0, 0), sNetwork);
      heroBanner.showAccount("Account " + (account + 1), address, s.lovelaceBalance());
    }
  }

  private void initWallet(String mnemonic) {
    if (syncEngine != null) return; // already initialised
    if (!Bip39.validate(mnemonic)) {
      Platform.runLater(
          () ->
              showError(
                  "Invalid mnemonic",
                  "The recovery phrase is not valid. Check the words and try again."));
      return;
    }
    HdWallet wallet = HdWallet.fromMnemonic(mnemonic);
    store.dispatch(new WalletAction.AddWallet("Main Wallet", wallet));
    syncEngine = new SyncEngine(store, wallet, sSocketPath, sNetwork);
    syncEngine.startAutoSync();
  }

  /**
   * Slim footer status bar: a colour-coded node-status dot, the current slot / UTxO count (or sync
   * state / error), an activity spinner, and secondary Refresh + Settings affordances. Sync is
   * automatic (see {@link SyncEngine#startAutoSync()}); Refresh is only a manual nudge.
   */
  private HBox buildFooterBar() {
    HBox bar = new HBox(8);
    bar.setStyle(
        "-fx-background-color: #eef0f4; -fx-border-color: #d6dae2; -fx-border-width: 1 0 0 0;"
            + " -fx-padding: 5 14;");
    bar.setAlignment(Pos.CENTER_LEFT);

    statusDot = new Circle(5, Color.web("#94a3b8")); // grey = idle until the first sync

    syncLabel = new Label("Not connected");
    syncLabel.setStyle("-fx-text-fill: #475569; -fx-font-size: 11px;");

    spinner = new ProgressIndicator(-1); // indeterminate
    spinner.setMaxSize(13, 13);
    spinner.setVisible(false);

    HBox spacer = new HBox();
    HBox.setHgrow(spacer, Priority.ALWAYS);

    Button refreshBtn = new Button("⟳ Refresh");
    refreshBtn.setStyle(
        "-fx-background-color: transparent; -fx-text-fill: #475569; -fx-border-color: #cbd5e1;"
            + " -fx-border-radius: 4; -fx-background-radius: 4; -fx-font-size: 11px; -fx-padding: 2"
            + " 8;");
    refreshBtn.setTooltip(new javafx.scene.control.Tooltip("Sync now (auto-syncs every 15s)"));
    refreshBtn.setOnAction(
        e -> {
          if (syncEngine != null) syncEngine.triggerSync();
        });

    Button settingsBtn = new Button("⚙");
    settingsBtn.setStyle(
        "-fx-background-color: transparent; -fx-text-fill: #64748b; -fx-font-size: 13px;");
    settingsBtn.setOnAction(e -> showSettings());

    store.stateProperty().addListener((obs, old, s) -> updateFooter(s));

    bar.getChildren().addAll(statusDot, syncLabel, spinner, spacer, refreshBtn, settingsBtn);
    return bar;
  }

  /** Reflect the latest state in the footer: status colour, slot/UTxO count, sync, or error. */
  private void updateFooter(WalletState s) {
    spinner.setVisible(s.isSyncing());
    if (s.errorMessage() != null) {
      statusDot.setFill(Color.web("#ef4444")); // red — error
      syncLabel.setText(s.errorMessage());
    } else if (s.isSyncing()) {
      statusDot.setFill(Color.web("#f59e0b")); // amber — syncing
      syncLabel.setText("Syncing…");
    } else if (s.tipSlot() > 0) {
      statusDot.setFill(Color.web("#22c55e")); // green — synced
      syncLabel.setText(
          String.format(
              "Slot %,d · %d UTxO%s",
              s.tipSlot(), s.utxos().size(), s.utxos().size() == 1 ? "" : "s"));
    } else {
      statusDot.setFill(Color.web("#94a3b8")); // grey — idle / not connected
      syncLabel.setText("Not connected");
    }
  }

  private VBox buildPortfolioView() {
    VBox box = new VBox();
    box.setFillWidth(true);
    box.setStyle("-fx-background-color: #f4f4f6;");

    // Hero banner — reflects the selected account or the whole portfolio, live.
    heroBanner = new HeroBanner();
    store.stateProperty().addListener((obs, old, s) -> refreshHero(s));
    box.getChildren().add(heroBanner);

    // Pill tab bar (glyph-prefixed labels, matching the mockup's iconed tabs)
    PillTabBar tabBar =
        new PillTabBar(
            new String[] {"▦  Dashboard", "↗  Send", "↓  Receive", "≣  Transactions"},
            index -> switchTab(index));
    box.getChildren().add(tabBar);

    // Tab content — visibility-toggled children in a StackPane
    tabContent = new StackPane();
    tabContent.setStyle("-fx-background-color: #f4f4f6;");
    box.getChildren().add(tabContent);

    dashboardCards = new DashboardCards(store);
    dashboardCards.setVisible(true);
    tabContent.getChildren().add(dashboardCards);

    sendPanel = new SendPanel(store, () -> store.current().activeHdWallet(), sSocketPath);
    var sendView = sendPanel.build();
    sendView.setVisible(false);
    tabContent.getChildren().add(sendView);

    receiveView = buildReceiveContent();
    receiveView.setVisible(false);
    tabContent.getChildren().add(receiveView);

    historyPanel = new TransactionHistoryPanel(store);
    var historyView = historyPanel.build();
    historyView.setVisible(false);
    tabContent.getChildren().add(historyView);

    return box;
  }

  private void switchTab(int index) {
    for (var child : tabContent.getChildren()) {
      child.setVisible(false);
    }
    if (index >= 0 && index < tabContent.getChildren().size()) {
      tabContent.getChildren().get(index).setVisible(true);
    }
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
    showBtn.setOnAction(
        e -> {
          var w = store.current().activeHdWallet();
          if (w != null) {
            int account = store.current().activeAccount();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 3; i++) {
              var pkHash = w.paymentKeyHash(account, 0, i);
              var addr =
                  com.zw3rk.bean.wallet.core.AddressBuilder.buildEnterpriseAddress(
                      pkHash, sNetwork);
              sb.append(addr).append("\n");
            }
            String firstAddr = sb.toString().lines().findFirst().orElse("");
            addrArea.setText(firstAddr);
          }
        });

    Button copyBtn = new Button("Copy");
    copyBtn.setOnAction(
        e -> {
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

  private void importWallet() {
    var dialog = new ImportWalletDialog(store);
    dialog
        .showAndWait()
        .ifPresent(
            imported -> {
              // Offer to remember the wallet, encrypted — prompt for a passphrase the first time.
              if (sessionPassphrase == null) {
                PassphraseDialog.setNew().ifPresent(p -> sessionPassphrase = p);
              }
              if (sessionPassphrase != null) {
                storedWallets.add(
                    new WalletVault.StoredWallet(
                        imported.name(), imported.kind(), imported.secret()));
                saveVault();
              }
              if (syncEngine != null)
                syncEngine.stop(); // replace any prior engine (and its auto-sync)
              syncEngine = new SyncEngine(store, imported.wallet(), sSocketPath, sNetwork);
              syncEngine.startAutoSync();
            });
  }

  private static void showError(String title, String message) {
    Platform.runLater(
        () -> {
          Alert alert = new Alert(AlertType.ERROR);
          alert.setTitle(title);
          alert.setHeaderText(null);
          alert.setContentText(message);
          alert.showAndWait();
        });
  }
}
