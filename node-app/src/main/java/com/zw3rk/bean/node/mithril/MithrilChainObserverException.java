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
package com.zw3rk.bean.node.mithril;

/**
 * Thrown by {@link MithrilChainObserver} when a query cannot be answered — the node has not yet
 * followed any chain (pre-genesis: no snapshot/genesis seeded, no epoch/tip known), or the caller
 * asked for a stake distribution outside the two epochs bean's frozen snapshots can currently
 * answer ({@code lode/plan/bean-native-mithril.md} §S3). This is a deliberately <b>loud</b>
 * failure — unlike {@link com.zw3rk.bean.ledger.conway.PoolDistributionSource}, whose {@code
 * Optional.empty()} lets a leader-election consumer silently fall back to prior behaviour, a
 * Mithril signer has nothing to register/sign without a real answer, so the signer's tick loop
 * must see a clear, typed failure (log it, retry next cycle — {@code state_machine.rs}'s {@code
 * KeepState} discipline the plan cites) rather than a masked wrong answer.
 */
public final class MithrilChainObserverException extends RuntimeException {

  public MithrilChainObserverException(String message) {
    super(message);
  }

  public MithrilChainObserverException(String message, Throwable cause) {
    super(message, cause);
  }
}
