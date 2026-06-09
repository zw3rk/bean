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

import java.util.function.Consumer;
import javafx.geometry.Insets;
import javafx.scene.control.Button;
import javafx.scene.layout.HBox;

/**
 * Pill-style tab navigation bar. Active tab gets dark teal fill, inactive tabs have border.
 */
final class PillTabBar extends HBox {

  private final Button[] buttons;
  private int activeIndex = 0;

  PillTabBar(String[] labels, Consumer<Integer> onSelect) {
    setPadding(new Insets(10, 24, 10, 24));
    setSpacing(12);

    buttons = new Button[labels.length];
    for (int i = 0; i < labels.length; i++) {
      int idx = i;
      buttons[i] = new Button(labels[i]);
      buttons[i].setOnAction(e -> select(idx, onSelect));
      buttons[i].getStyleClass().add("pill-tab-inactive");
      getChildren().add(buttons[i]);
    }
    // Activate first tab
    buttons[0].getStyleClass().clear();
    buttons[0].getStyleClass().add("pill-tab-active");
  }

  private void select(int index, Consumer<Integer> onSelect) {
    if (index == activeIndex) return;
    buttons[activeIndex].getStyleClass().clear();
    buttons[activeIndex].getStyleClass().add("pill-tab-inactive");
    buttons[index].getStyleClass().clear();
    buttons[index].getStyleClass().add("pill-tab-active");
    activeIndex = index;
    onSelect.accept(index);
  }
}
