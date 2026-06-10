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
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.control.TreeCell;
import javafx.scene.control.TreeItem;
import javafx.scene.control.TreeView;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;

/**
 * Left navigation sidebar: a "Global Portfolio Summary" row (with the live total), a search box,
 * and a wallet → account tree where each account shows its live balance. Selecting a row drives the
 * rest of the UI. Balances refresh in place ({@code tree.refresh()}) so the selection is never lost
 * during a sync; the tree is only rebuilt when the wallet set or the search filter changes.
 */
final class SidebarView extends VBox {

  private static final double WIDTH = 280;

  private final WalletFxStore store;
  private final TreeView<SidebarNode> tree;
  private final TreeItem<SidebarNode> rootItem;
  private final Consumer<SidebarNode> onSelect;
  private final AccountLabels accountLabels;
  private final BiConsumer<String, String> onRenameWallet; // (oldName, newName)
  private final BiConsumer<Integer, String> onRenameAccount; // (accountIndex, newLabel)
  private final HBox globalRow;
  private final Label globalBalanceLabel;
  private final TextField searchField;

  private List<String> shownWalletNames = List.of(); // structural fingerprint of the current tree
  private String filter = "";
  private boolean suppressSelect = false; // guards programmatic (re)selection from firing onSelect

  sealed interface SidebarNode
      permits SidebarNode.GlobalPortfolio, SidebarNode.WalletNode, SidebarNode.AccountNode {
    record GlobalPortfolio() implements SidebarNode {}

    record WalletNode(String name, String description) implements SidebarNode {}

    record AccountNode(String walletName, int accountIndex, String label) implements SidebarNode {}
  }

  SidebarView(
      WalletFxStore store,
      Consumer<SidebarNode> onSelect,
      Runnable onAddWallet,
      AccountLabels accountLabels,
      BiConsumer<String, String> onRenameWallet,
      BiConsumer<Integer, String> onRenameAccount) {
    this.store = store;
    this.onSelect = onSelect;
    this.accountLabels = accountLabels;
    this.onRenameWallet = onRenameWallet;
    this.onRenameAccount = onRenameAccount;
    setPrefWidth(WIDTH);
    setMinWidth(WIDTH);
    getStyleClass().add("sidebar");
    Stylesheets.load(this);
    setPadding(new Insets(0));

    getChildren().add(buildHeader());

    globalBalanceLabel = new Label("");
    globalBalanceLabel.getStyleClass().add("sidebar-global-balance");
    globalRow = buildGlobalPortfolio();
    getChildren().add(globalRow);

    searchField = new TextField();
    searchField.setPromptText("Search…");
    searchField.getStyleClass().add("sidebar-search");
    searchField
        .textProperty()
        .addListener(
            (o, a, b) -> {
              filter = b == null ? "" : b.trim().toLowerCase();
              rebuildTree(store.current());
            });
    StackPane searchBox = new StackPane(searchField);
    searchBox.setPadding(new Insets(8, 16, 4, 16));
    getChildren().add(searchBox);

    rootItem = new TreeItem<>(null);
    rootItem.setExpanded(true);
    tree = buildTree();
    VBox.setVgrow(tree, Priority.ALWAYS);
    getChildren().add(tree);

    Button addBtn = new Button("+ Add/Import New Wallet");
    addBtn.getStyleClass().add("sidebar-footer-btn");
    addBtn.setOnAction(e -> onAddWallet.run());
    StackPane footer = new StackPane(addBtn);
    footer.setPadding(new Insets(12, 16, 20, 16));
    getChildren().add(footer);

    store.stateProperty().addListener((obs, old, s) -> onState(s));
  }

  private HBox buildHeader() {
    HBox bar = new HBox();
    bar.setPadding(new Insets(20, 16, 12, 20));
    bar.setAlignment(Pos.CENTER_LEFT);
    bar.getStyleClass().add("sidebar-border");

    Label title = new Label("My Wallets");
    title.getStyleClass().add("sidebar-header-label");
    bar.getChildren().add(title);
    return bar;
  }

  private HBox buildGlobalPortfolio() {
    HBox box = new HBox(12);
    box.setPadding(new Insets(12, 16, 12, 20));
    box.setAlignment(Pos.CENTER_LEFT);
    box.getStyleClass().add("sidebar-global-portfolio");
    box.setOnMouseClicked(
        e -> {
          tree.getSelectionModel().clearSelection();
          onSelect.accept(new SidebarNode.GlobalPortfolio());
        });

    Circle chartIcon = new Circle(6, Color.WHITE);
    VBox text = new VBox(1);
    Label label = new Label("Global Portfolio Summary");
    label.getStyleClass().add("sidebar-global-portfolio-label");
    text.getChildren().addAll(label, globalBalanceLabel);

    box.getChildren().addAll(chartIcon, text);
    return box;
  }

  private TreeView<SidebarNode> buildTree() {
    TreeView<SidebarNode> tv = new TreeView<>(rootItem);
    tv.setShowRoot(false);
    tv.setEditable(true); // double-click a wallet/account to rename it in place
    tv.getStyleClass().add("sidebar-tree");
    tv.setCellFactory(cb -> new SidebarTreeCell());

    tv.getSelectionModel()
        .selectedItemProperty()
        .addListener(
            (obs, old, sel) -> {
              if (!suppressSelect && sel != null && sel.getValue() != null) {
                onSelect.accept(sel.getValue());
              }
            });
    return tv;
  }

  /** State changed: refresh balances in place, or rebuild if the wallet set changed. */
  private void onState(WalletState s) {
    globalBalanceLabel.setText(WalletState.formatAda(s.globalLovelaceBalance()));
    List<String> names = s.wallets().stream().map(WalletState.WalletInfo::name).toList();
    if (!names.equals(shownWalletNames)) {
      rebuildTree(s);
    } else {
      tree.refresh(); // re-render cells (live balances) without disturbing selection
    }
  }

  private void rebuildTree(WalletState s) {
    SidebarNode previouslySelected =
        tree.getSelectionModel().getSelectedItem() == null
            ? null
            : tree.getSelectionModel().getSelectedItem().getValue();

    rootItem.getChildren().clear();
    for (var w : s.wallets()) {
      List<TreeItem<SidebarNode>> accountItems = new ArrayList<>();
      for (int i = 0; i < WalletState.ACCOUNTS_PER_WALLET; i++) {
        String label = accountLabels.label(i);
        if (matches(label) || matches(w.name())) {
          accountItems.add(new TreeItem<>(new SidebarNode.AccountNode(w.name(), i, label)));
        }
      }
      if (accountItems.isEmpty() && !matches(w.name())) {
        continue; // filtered out entirely
      }
      TreeItem<SidebarNode> walletNode =
          new TreeItem<>(new SidebarNode.WalletNode(w.name(), "Cardano wallet"));
      walletNode.setExpanded(true);
      walletNode.getChildren().addAll(accountItems);
      rootItem.getChildren().add(walletNode);
    }
    shownWalletNames = s.wallets().stream().map(WalletState.WalletInfo::name).toList();
    restoreSelection(previouslySelected);
  }

  /** Re-select the previously-selected node (by identity), without firing onSelect. */
  private void restoreSelection(SidebarNode previous) {
    if (previous == null) {
      return;
    }
    suppressSelect = true;
    try {
      for (var walletItem : rootItem.getChildren()) {
        for (var accountItem : walletItem.getChildren()) {
          if (accountItem.getValue().equals(previous)) {
            tree.getSelectionModel().select(accountItem);
            return;
          }
        }
      }
    } finally {
      suppressSelect = false;
    }
  }

  private boolean matches(String text) {
    return filter.isEmpty() || text.toLowerCase().contains(filter);
  }

  /**
   * Custom cell rendering: wallet (name + description) or account (label + live balance). Wallet
   * and account rows are editable in place — double-click (or press Enter on a selected row) swaps
   * in a text field; Enter commits the rename, Escape cancels.
   */
  private final class SidebarTreeCell extends TreeCell<SidebarNode> {

    private TextField editor;

    SidebarTreeCell() {
      setOnMouseClicked(
          e -> {
            if (e.getClickCount() == 2 && !isEmpty() && isRenameable(getItem())) {
              startEdit();
            }
          });
    }

    private boolean isRenameable(SidebarNode node) {
      return node instanceof SidebarNode.WalletNode || node instanceof SidebarNode.AccountNode;
    }

    private String currentName(SidebarNode node) {
      return switch (node) {
        case SidebarNode.WalletNode w -> w.name();
        case SidebarNode.AccountNode a -> accountLabels.label(a.accountIndex());
        default -> "";
      };
    }

    @Override
    public void startEdit() {
      SidebarNode node = getItem();
      if (node == null || !isRenameable(node)) {
        return;
      }
      super.startEdit();
      if (editor == null) {
        editor = new TextField();
      }
      editor.setText(currentName(node));
      editor.setOnAction(e -> commitRename(node, editor.getText()));
      editor.setOnKeyReleased(
          e -> {
            if (e.getCode() == KeyCode.ESCAPE) {
              cancelEdit();
            }
          });
      setText(null);
      setGraphic(editor);
      editor.requestFocus();
      editor.selectAll();
    }

    @Override
    public void cancelEdit() {
      super.cancelEdit();
      updateItem(getItem(), isEmpty()); // restore the normal graphic
    }

    private void commitRename(SidebarNode node, String text) {
      switch (node) {
        case SidebarNode.WalletNode w -> onRenameWallet.accept(w.name(), text.trim());
        case SidebarNode.AccountNode a -> onRenameAccount.accept(a.accountIndex(), text.trim());
        default -> {}
      }
      cancelEdit(); // leave edit mode; the store/labels change re-renders the row
    }

    @Override
    protected void updateItem(SidebarNode node, boolean empty) {
      super.updateItem(node, empty);
      if (empty || node == null) {
        setGraphic(null);
        setText(null);
        return;
      }
      if (isEditing()) {
        return; // the editor is showing; don't clobber it
      }
      switch (node) {
        case SidebarNode.WalletNode(var name, var desc) -> {
          VBox box = new VBox(1);
          Label nameLbl = new Label(name);
          nameLbl.getStyleClass().add("sidebar-wallet-name");
          Label descLbl = new Label(desc);
          descLbl.getStyleClass().add("sidebar-wallet-desc");
          box.getChildren().addAll(nameLbl, descLbl);
          setGraphic(box);
          setText(null);
          setPadding(new Insets(0));
        }
        case SidebarNode.AccountNode(var wName, int idx, var label) -> {
          Label lbl = new Label(accountLabels.label(idx));
          lbl.getStyleClass().add("sidebar-account-name");
          HBox spacer = new HBox();
          HBox.setHgrow(spacer, Priority.ALWAYS);
          long lovelace = store.current().account(idx).lovelaceBalance();
          Label bal = new Label(WalletState.formatAda(lovelace).replace(" ADA", ""));
          bal.getStyleClass().add("sidebar-account-balance");
          HBox row = new HBox(8, lbl, spacer, bal);
          row.setAlignment(Pos.CENTER_LEFT);
          setGraphic(row);
          setText(null);
          setPadding(new Insets(0, 12, 0, 24));
        }
        default -> {
          setGraphic(null);
          setText(null);
        }
      }
    }
  }
}
