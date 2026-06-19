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
import com.zw3rk.bean.wallet.engine.ChainFollower;
import com.zw3rk.bean.wallet.engine.SyncEngine;
import com.zw3rk.bean.wallet.state.MempoolView;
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
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.stage.Stage;

public final class WalletUiApp extends Application {

  // Per-session config, read from the JavaFX launch parameters in start() (no mutable static
  // state).
  // socketPath is genuinely mutable session state — the settings dialog reassigns it.
  private String socketPath;
  private int network = AddressBuilder.NETWORK_TESTNET;

  private WalletFxStore store;
  private SyncEngine syncEngine;
  private ChainFollower chainFollower;
  // Encrypted-vault session state: the passphrase held after unlock/set (for re-saving), and the
  // persisted wallet secrets. Held in memory only for the session.
  private char[] sessionPassphrase;
  private final List<WalletVault.StoredWallet> storedWallets = new ArrayList<>();
  private AccountLabels accountLabels;
  private MainLayout mainLayout;
  private HeroBanner heroBanner;
  private DashboardCards dashboardCards;
  private SendPanel sendPanel;
  private VBox receiveView;
  private TransactionHistoryPanel historyPanel;
  private ProgressIndicator spinner;
  private Label syncLabel;
  private Label mempoolLabel;
  private Circle statusDot;
  // Footer sync-status tracking: remember the last completed-sync time + the prior syncing flag.
  private String lastSyncedAt;
  private boolean wasSyncing;
  private VBox centerContent;
  private StackPane tabContent;

  public static void launch(String mnemonic, String socketPath) {
    // Pass the bootstrap config through JavaFX's launch parameters rather than mutable static
    // fields (Application.launch instantiates the class reflectively, so getParameters() in start()
    // is the supported handoff).
    Application.launch(
        WalletUiApp.class, mnemonic == null ? "" : mnemonic, socketPath == null ? "" : socketPath);
  }

  @Override
  public void start(Stage stage) {
    java.util.List<String> launchArgs = getParameters().getRaw();
    String initialMnemonic = launchArgs.isEmpty() ? "" : launchArgs.get(0);
    this.socketPath = launchArgs.size() > 1 ? launchArgs.get(1) : "";
    store = new WalletFxStore();
    accountLabels =
        new AccountLabels(
            Path.of(System.getProperty("user.home"), ".cardano-bean", "account-labels.properties"));

    // Main content area with portfolio dashboard
    centerContent = buildPortfolioView();

    // Sidebar in main layout — WalletUiApp handles selection + renames (it owns the SyncEngine).
    mainLayout =
        new MainLayout(
            store,
            this::onSidebarSelect,
            this::importWallet,
            accountLabels,
            this::onRenameWallet,
            this::onRenameAccount);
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
          stopEngines();
          Platform.exit();
        });

    Stylesheets.load(scene.getRoot());
    stage.show();

    // Auto-connect if a mnemonic was provided on the CLI; otherwise offer to unlock a saved vault.
    // Failing both, the sidebar "+ Add/Import" button drives the GUI flow.
    if (!initialMnemonic.isEmpty()) {
      Thread.startVirtualThread(() -> initWallet(initialMnemonic));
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
          startEngines(active);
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
        new javafx.scene.control.TextInputDialog(socketPath);
    dialog.setTitle("Settings");
    dialog.setHeaderText("Node Socket Path");
    dialog.setContentText("Socket:");
    dialog.setGraphic(null);
    dialog
        .showAndWait()
        .ifPresent(
            path -> {
              socketPath = path;
              syncLabel.setText("Socket: " + path);
              syncLabel.setStyle("-fx-text-fill: #94a3b8; -fx-font-size: 11px;");
            });
  }

  /**
   * Sidebar selection sets the view scope (global / one wallet's accounts aggregated / one
   * account). Every account is kept synced, so this is display-only — the dashboard, hero, receive
   * and history panels (all bound to the store) reflect the new scope instantly, with no re-sync.
   */
  private void onSidebarSelect(SidebarView.SidebarNode node) {
    switch (node) {
      case SidebarView.SidebarNode.AccountNode(var wallet, int accountIndex, var label) ->
          store.dispatch(new WalletAction.SetScope(WalletState.Scope.ACCOUNT, accountIndex));
      case SidebarView.SidebarNode.WalletNode(var name, var desc) -> {
        if (!name.equals(store.current().activeWallet())) {
          store.dispatch(new WalletAction.SwitchWallet(name));
        }
        store.dispatch(new WalletAction.SetScope(WalletState.Scope.WALLET, 0));
      }
      case SidebarView.SidebarNode.GlobalPortfolio() ->
          store.dispatch(new WalletAction.SetScope(WalletState.Scope.GLOBAL, 0));
    }
  }

  /** Rename a wallet in place: update the store, the persisted vault entry, and re-save. */
  private void onRenameWallet(String oldName, String newName) {
    if (newName == null || newName.isBlank() || newName.equals(oldName)) {
      return;
    }
    store.dispatch(new WalletAction.RenameWallet(oldName, newName.trim()));
    for (int i = 0; i < storedWallets.size(); i++) {
      WalletVault.StoredWallet w = storedWallets.get(i);
      if (w.name().equals(oldName)) {
        storedWallets.set(i, new WalletVault.StoredWallet(newName.trim(), w.kind(), w.secret()));
      }
    }
    saveVault();
  }

  /** Rename an account label (UI metadata) and re-render the sidebar + hero. */
  private void onRenameAccount(int accountIndex, String label) {
    accountLabels.rename(accountIndex, label);
    // Account labels aren't part of the reactive store; nudge the views to re-read them by
    // re-applying the current scope (no functional change).
    store.dispatch(
        new WalletAction.SetScope(store.current().scope(), store.current().activeAccount()));
  }

  /** Reflect the current view scope in the hero banner. */
  private void refreshHero(WalletState s) {
    int synced = s.accounts().size();
    if (s.activeHdWallet() == null) {
      heroBanner.showGlobal(0, 0);
      return;
    }
    switch (s.scope()) {
      case GLOBAL -> heroBanner.showGlobal(s.globalLovelaceBalance(), synced);
      case WALLET -> heroBanner.showWallet(s.activeWallet(), s.globalLovelaceBalance(), synced);
      case ACCOUNT -> {
        int account = s.activeAccount();
        String address =
            AddressBuilder.buildEnterpriseAddress(
                s.activeHdWallet().paymentKeyHash(account, 0, 0), network);
        heroBanner.showAccount(
            accountLabels.label(account), address, s.account(account).lovelaceBalance());
      }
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
    startEngines(wallet);
  }

  /**
   * (Re)start the background engines for {@code active}: the {@link SyncEngine} (UTxO/mempool
   * polling) and the {@link ChainFollower} (LocalChainSync → confirmed tx history). Replaces any
   * prior pair.
   */
  private void startEngines(HdWallet active) {
    stopEngines();
    syncEngine = new SyncEngine(store, active, socketPath, network);
    syncEngine.startAutoSync();
    chainFollower = new ChainFollower(store, active, socketPath, network);
    chainFollower.start();
  }

  /** Stop both background engines (safe when none is running). */
  private void stopEngines() {
    if (syncEngine != null) {
      syncEngine.stop();
    }
    if (chainFollower != null) {
      chainFollower.stop();
    }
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
    syncLabel.setTooltip(
        new javafx.scene.control.Tooltip(
            "Auto-syncs every 15s: scans each account's addresses and queries the node for its"
                + " UTxOs and chain tip."));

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

    // Mempool indicator (node-wide pending count + bytes), bound to the live mempool observable.
    mempoolLabel = new Label("⧖ 0 pending");
    mempoolLabel.setStyle("-fx-text-fill: #94a3b8; -fx-font-size: 11px;");
    mempoolLabel.setTooltip(
        new javafx.scene.control.Tooltip(
            "The node's mempool: transactions pending diffusion / confirmation. See the Pending"
                + " tab for details."));
    store.mempoolProperty().addListener((o, old, m) -> updateMempoolFooter(m));
    updateMempoolFooter(store.mempoolProperty().get());

    store.stateProperty().addListener((obs, old, s) -> updateFooter(s));

    bar.getChildren()
        .addAll(statusDot, syncLabel, spinner, spacer, mempoolLabel, refreshBtn, settingsBtn);
    return bar;
  }

  /** Reflect the node's mempool size in the footer (amber when non-empty). */
  private void updateMempoolFooter(MempoolView m) {
    if (m == null || m.count() == 0) {
      mempoolLabel.setText("⧖ 0 pending");
      mempoolLabel.setStyle("-fx-text-fill: #94a3b8; -fx-font-size: 11px;");
    } else {
      mempoolLabel.setText(String.format("⧖ %d pending · %,d B", m.count(), m.sizeBytes()));
      mempoolLabel.setStyle("-fx-text-fill: #b45309; -fx-font-size: 11px; -fx-font-weight: 600;");
    }
  }

  /** Reflect the latest state in the footer: status colour, slot/UTxO count, sync, or error. */
  private void updateFooter(WalletState s) {
    spinner.setVisible(s.isSyncing());
    if (wasSyncing && !s.isSyncing() && s.errorMessage() == null) {
      lastSyncedAt = java.time.LocalTime.now().withNano(0).toString();
    }
    wasSyncing = s.isSyncing();
    if (s.errorMessage() != null) {
      statusDot.setFill(Color.web("#ef4444")); // red — error
      syncLabel.setText(s.errorMessage());
    } else if (s.isSyncing()) {
      statusDot.setFill(Color.web("#f59e0b")); // amber — syncing
      syncLabel.setText("Syncing accounts…");
    } else if (s.tipSlot() > 0) {
      statusDot.setFill(Color.web("#22c55e")); // green — synced
      int n = s.globalUtxoCount();
      syncLabel.setText(
          String.format(
              "Synced · slot %,d · %d UTxO%s%s",
              s.tipSlot(),
              n,
              n == 1 ? "" : "s",
              lastSyncedAt == null ? "" : " · updated " + lastSyncedAt));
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
            new String[] {"▦  Dashboard", "↗  Send", "↓  Receive", "≣  Transactions", "⧖  Pending"},
            index -> switchTab(index));
    box.getChildren().add(tabBar);

    // Tab content — visibility-toggled children in a StackPane
    tabContent = new StackPane();
    tabContent.setStyle("-fx-background-color: #f4f4f6;");
    box.getChildren().add(tabContent);

    dashboardCards = new DashboardCards(store);
    dashboardCards.setVisible(true);
    tabContent.getChildren().add(dashboardCards);

    // After a send is accepted, force an immediate sync so the node's mempool (now holding the tx)
    // is re-read promptly — the SyncEngine is recreated per wallet, so reference the field lazily.
    sendPanel =
        new SendPanel(
            store,
            () -> store.current().activeHdWallet(),
            socketPath,
            () -> {
              if (syncEngine != null) {
                syncEngine.triggerSync(true);
              }
            });
    var sendView = sendPanel.build();
    sendView.setVisible(false);
    tabContent.getChildren().add(sendView);

    receiveView = new ReceivePanel(store, network).build();
    receiveView.setVisible(false);
    tabContent.getChildren().add(receiveView);

    historyPanel =
        new TransactionHistoryPanel(
            store,
            () -> store.current().activeHdWallet(),
            socketPath,
            () -> {
              if (syncEngine != null) {
                syncEngine.triggerSync(true);
              }
            });
    var historyView = historyPanel.build();
    historyView.setVisible(false);
    tabContent.getChildren().add(historyView);

    // Pending — the node's live mempool over LocalTxMonitor (tab index 4, matching the bar above).
    var mempoolView = new MempoolPanel(store).build();
    mempoolView.setVisible(false);
    tabContent.getChildren().add(mempoolView);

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
              startEngines(imported.wallet()); // replace any prior engines (and their auto-sync)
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
