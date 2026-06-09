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
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;

/**
 * Thread-safe state container using lock-free CAS for dispatch.
 */
public final class WalletStore {

  private final AtomicReference<WalletState> state =
      new AtomicReference<>(WalletState.initial());

  public WalletState current() {
    return state.get();
  }

  public void dispatch(WalletAction action) {
    WalletState old, next;
    do {
      old = state.get();
      next = WalletReducer.reduce(old, action);
    } while (!state.compareAndSet(old, next));
  }

  /**
   * Spin-wait until the state satisfies the predicate, with a 50ms park
   * between checks.  Returns the matching state.
   */
  public WalletState await(Predicate<WalletState> predicate) {
    WalletState s;
    while (!predicate.test(s = state.get())) {
      LockSupport.parkNanos(50_000_000L); // 50ms
      if (Thread.interrupted()) {
        Thread.currentThread().interrupt();
        return s;
      }
    }
    return s;
  }
}
