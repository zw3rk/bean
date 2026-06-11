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

import javafx.application.Platform;
import javafx.beans.property.ReadOnlyObjectProperty;
import javafx.beans.property.ReadOnlyObjectWrapper;

/**
 * JavaFX-aware state container. Wraps a plain {@link WalletStore} and exposes a read-only JavaFX
 * property for UI bindings.
 */
public final class WalletFxStore {

  private final WalletStore store = new WalletStore();
  private final ReadOnlyObjectWrapper<WalletState> property =
      new ReadOnlyObjectWrapper<>(WalletState.initial());
  // The node's mempool, read over LocalTxMonitor each sync. It is node state, not wallet state, so
  // it has its own observable (no churn to WalletState / the reducer).
  private final ReadOnlyObjectWrapper<MempoolView> mempool =
      new ReadOnlyObjectWrapper<>(MempoolView.EMPTY);
  // The wallet's confirmed transaction history, built by following the chain (LocalChainSync).
  private final ReadOnlyObjectWrapper<TxHistory> txHistory =
      new ReadOnlyObjectWrapper<>(TxHistory.EMPTY);

  public ReadOnlyObjectProperty<WalletState> stateProperty() {
    return property.getReadOnlyProperty();
  }

  /** The node's live mempool snapshot (updated each sync) — bound by the Pending view. */
  public ReadOnlyObjectProperty<MempoolView> mempoolProperty() {
    return mempool.getReadOnlyProperty();
  }

  /** Publish a fresh mempool snapshot (marshalled to the FX thread, like {@link #dispatch}). */
  public void setMempool(MempoolView view) {
    if (Platform.isFxApplicationThread()) {
      mempool.set(view);
    } else {
      Platform.runLater(() -> mempool.set(view));
    }
  }

  /** The wallet's confirmed transaction history (from the chain follower). */
  public ReadOnlyObjectProperty<TxHistory> txHistoryProperty() {
    return txHistory.getReadOnlyProperty();
  }

  /** Publish a fresh transaction history (marshalled to the FX thread). */
  public void setTxHistory(TxHistory history) {
    if (Platform.isFxApplicationThread()) {
      txHistory.set(history);
    } else {
      Platform.runLater(() -> txHistory.set(history));
    }
  }

  public void dispatch(WalletAction action) {
    store.dispatch(action);
    WalletState next = store.current();
    if (Platform.isFxApplicationThread()) {
      property.set(next);
    } else {
      Platform.runLater(() -> property.set(next));
    }
  }

  public WalletState current() {
    return store.current();
  }
}
