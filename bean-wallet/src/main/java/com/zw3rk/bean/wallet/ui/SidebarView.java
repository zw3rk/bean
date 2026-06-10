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
import java.util.function.Consumer;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.control.TreeCell;
import javafx.scene.control.TreeItem;
import javafx.scene.control.TreeView;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;

/** Left navigation sidebar with wallet/account tree and global portfolio selector. */
final class SidebarView extends VBox {

  private static final double WIDTH = 280;

  /** CIP-1852 derivation accounts surfaced per wallet (account' indices 0..N-1). */
  private static final int ACCOUNTS_PER_WALLET = 3;

  private final WalletFxStore store;
  private final TreeView<SidebarNode> tree;
  private final TreeItem<SidebarNode> rootItem;
  private final Consumer<SidebarNode> onSelect;

  sealed interface SidebarNode
      permits SidebarNode.GlobalPortfolio, SidebarNode.WalletNode, SidebarNode.AccountNode {
    record GlobalPortfolio() implements SidebarNode {}

    record WalletNode(String name, String description) implements SidebarNode {}

    record AccountNode(String walletName, int accountIndex, String label) implements SidebarNode {}
  }

  SidebarView(WalletFxStore store, Consumer<SidebarNode> onSelect, Runnable onAddWallet) {
    this.store = store;
    this.onSelect = onSelect;
    setPrefWidth(WIDTH);
    setMinWidth(WIDTH);
    getStyleClass().add("sidebar");
    Stylesheets.load(this);
    setPadding(new Insets(0));

    // Header
    HBox header = buildHeader();
    getChildren().add(header);

    // Global Portfolio pseudo-node
    HBox global = buildGlobalPortfolio();
    getChildren().add(global);

    // TreeView
    rootItem = new TreeItem<>(null);
    rootItem.setExpanded(true);
    tree = buildTree();
    VBox.setVgrow(tree, Priority.ALWAYS);
    getChildren().add(tree);

    // Footer button
    Button addBtn = new Button("+ Add/Import New Wallet");
    addBtn.getStyleClass().add("sidebar-footer-btn");
    addBtn.setOnAction(e -> onAddWallet.run());
    StackPane footer = new StackPane(addBtn);
    footer.setPadding(new Insets(12, 16, 20, 16));
    getChildren().add(footer);

    // Listen to state changes
    store.stateProperty().addListener((obs, old, s) -> rebuildTree(s));
  }

  private HBox buildHeader() {
    HBox bar = new HBox();
    bar.setPadding(new Insets(20, 16, 12, 20));
    bar.setAlignment(Pos.CENTER_LEFT);
    bar.getStyleClass().add("sidebar-border");

    Label title = new Label("My Wallets");
    title.getStyleClass().add("sidebar-header-label");

    HBox spacer = new HBox();
    HBox.setHgrow(spacer, Priority.ALWAYS);

    Label kebab = new Label("⋯");
    kebab.getStyleClass().add("sidebar-global-portfolio-label");
    kebab.setStyle("-fx-text-fill: #60606a; -fx-font-size: 18px;");
    kebab.setTooltip(new Tooltip("Settings"));

    bar.getChildren().addAll(title, spacer, kebab);
    return bar;
  }

  private HBox buildGlobalPortfolio() {
    HBox box = new HBox(12);
    box.setPadding(new Insets(12, 16, 12, 20));
    box.setAlignment(Pos.CENTER_LEFT);
    box.getStyleClass().add("sidebar-global-portfolio");
    box.setOnMouseClicked(
        e -> {
          onSelect.accept(new SidebarNode.GlobalPortfolio());
          tree.getSelectionModel().clearSelection();
        });

    Circle chartIcon = new Circle(6, Color.WHITE);
    Label label = new Label("Global Portfolio Summary");
    label.getStyleClass().add("sidebar-global-portfolio-label");

    box.getChildren().addAll(chartIcon, label);
    return box;
  }

  private TreeView<SidebarNode> buildTree() {
    TreeView<SidebarNode> tv = new TreeView<>(rootItem);
    tv.setShowRoot(false);
    tv.getStyleClass().add("sidebar-tree");
    tv.setCellFactory(cb -> new SidebarTreeCell());

    tv.getSelectionModel()
        .selectedItemProperty()
        .addListener(
            (obs, old, sel) -> {
              if (sel != null && sel.getValue() != null) {
                onSelect.accept(sel.getValue());
              }
            });

    return tv;
  }

  private void rebuildTree(WalletState s) {
    rootItem.getChildren().clear();
    for (var w : s.wallets()) {
      TreeItem<SidebarNode> walletNode =
          new TreeItem<>(new SidebarNode.WalletNode(w.name(), "Cardano wallet"));
      walletNode.setExpanded(true);

      // One node per CIP-1852 derivation account (account' index i, labelled "Account i+1").
      for (int i = 0; i < ACCOUNTS_PER_WALLET; i++) {
        walletNode
            .getChildren()
            .add(new TreeItem<>(new SidebarNode.AccountNode(w.name(), i, "Account " + (i + 1))));
      }
      rootItem.getChildren().add(walletNode);
    }
  }

  /** Custom cell rendering for sidebar tree nodes. */
  private static final class SidebarTreeCell extends TreeCell<SidebarNode> {

    @Override
    protected void updateItem(SidebarNode node, boolean empty) {
      super.updateItem(node, empty);
      if (empty || node == null) {
        setGraphic(null);
        setText(null);
        return;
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
        }
        case SidebarNode.AccountNode(var wName, int idx, var label) -> {
          Label lbl = new Label(label);
          lbl.getStyleClass().add("sidebar-account-name");
          setGraphic(lbl);
          setText(null);
          setPadding(new Insets(0, 0, 0, 24));
        }
        default -> {
          setGraphic(null);
          setText(null);
        }
      }
    }
  }
}
