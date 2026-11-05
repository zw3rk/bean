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
package com.zw3rk.bean.network.protocols.blockfetch;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * The process-wide BlockFetch send listener. No-op until node-app installs one. Only the two
 * production N2N constructors consult it ({@code N2nResponders} and {@code RelayServer}). A
 * {@code BlockFetchServer} built any other way — the N2N capture transport's empty chain, tests,
 * an N2C socket — stays on {@link BlockFetchServer.SendObserver#NOOP} and does not call {@link
 * #forPeer}.
 */
public final class BlockFetchSendObservers {

  private static final AtomicReference<Function<String, BlockFetchServer.SendObserver>> INSTALLED =
      new AtomicReference<>(peer -> BlockFetchServer.SendObserver.NOOP);

  private BlockFetchSendObservers() {}

  /** Replace the listener. {@code null} restores the no-op. */
  public static void install(Function<String, BlockFetchServer.SendObserver> observers) {
    INSTALLED.set(observers == null ? peer -> BlockFetchServer.SendObserver.NOOP : observers);
  }

  /** The observer for one connection, or {@link BlockFetchServer.SendObserver#NOOP}. */
  public static BlockFetchServer.SendObserver forPeer(String peer) {
    BlockFetchServer.SendObserver observer = INSTALLED.get().apply(peer);
    return observer == null ? BlockFetchServer.SendObserver.NOOP : observer;
  }

  /** Test seam: back to the no-op so a later case does not see this process's listener. */
  public static void reset() {
    install(null);
  }
}
