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
import java.util.function.Consumer;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;

/**
 * Main application layout: sidebar (280px fixed) + scrollable center viewport. The center panel
 * swaps between Global Portfolio and individual account views.
 */
final class MainLayout extends BorderPane {

  private final WalletFxStore store;
  private final SidebarView sidebar;
  private final VBox centerViewport;

  MainLayout(
      WalletFxStore store,
      Consumer<SidebarView.SidebarNode> onSelect,
      Runnable onAddWallet,
      AccountLabels accountLabels,
      java.util.function.BiConsumer<String, String> onRenameWallet,
      java.util.function.BiConsumer<Integer, String> onRenameAccount) {
    this.store = store;
    getStyleClass().add("sidebar-border");
    Stylesheets.load(this);

    // Center viewport
    centerViewport = new VBox();
    centerViewport.setFillWidth(true);
    VBox.setVgrow(centerViewport, Priority.ALWAYS);
    centerViewport.getStyleClass().add("sidebar-border");
    setCenter(centerViewport);

    // Sidebar — selection + renames are handled by the caller (WalletUiApp).
    sidebar =
        new SidebarView(
            store, onSelect, onAddWallet, accountLabels, onRenameWallet, onRenameAccount);
    setLeft(sidebar);
  }

  /** Swap the center viewport to a new view. */
  void setView(javafx.scene.Node view) {
    centerViewport.getChildren().clear();
    if (view != null) {
      centerViewport.getChildren().add(view);
    }
  }

  WalletFxStore store() {
    return store;
  }
}
