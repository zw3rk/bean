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
package com.zw3rk.bean.wallet.state;

import java.util.concurrent.atomic.AtomicReference;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyObjectProperty;
import javafx.beans.property.ReadOnlyObjectWrapper;

public final class WalletFxStore {

  private final AtomicReference<WalletState> state =
      new AtomicReference<>(WalletState.initial());
  private final ReadOnlyObjectWrapper<WalletState> property =
      new ReadOnlyObjectWrapper<>(WalletState.initial());

  public ReadOnlyObjectProperty<WalletState> stateProperty() {
    return property.getReadOnlyProperty();
  }

  public void dispatch(WalletAction action) {
    WalletState old, next;
    do {
      old = state.get();
      next = WalletReducer.reduce(old, action);
    } while (!state.compareAndSet(old, next));
    WalletState finalNext = next;
    if (Platform.isFxApplicationThread()) {
      property.set(finalNext);
    } else {
      Platform.runLater(() -> property.set(finalNext));
    }
  }

  public WalletState current() {
    return state.get();
  }
}
