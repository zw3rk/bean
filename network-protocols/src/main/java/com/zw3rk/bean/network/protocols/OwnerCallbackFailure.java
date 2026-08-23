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
package com.zw3rk.bean.network.protocols;

import java.util.function.Supplier;

/**
 * Marks a failure raised by an <em>owner</em>-supplied callback (a {@link ChainReader}, a mempool
 * consumer, …) as distinct from an untrusted peer's protocol violation. The N2N responder run
 * loops (ChainSync, BlockFetch, TxSubmission2) run every owner callback through {@link
 * #owner(Supplier)} / {@link #owner(Runnable)} so a bug or fault on our own side throws this type
 * instead of a bare {@link RuntimeException}; each loop's catch taxonomy then ends the responder
 * without attributing the fault to the peer.
 */
public final class OwnerCallbackFailure extends RuntimeException {

  private OwnerCallbackFailure(RuntimeException cause) {
    super(cause);
  }

  /** Runs an owner-supplied callback, wrapping any {@link RuntimeException} it throws. */
  public static <T> T owner(Supplier<T> callback) {
    try {
      return callback.get();
    } catch (RuntimeException failure) {
      throw new OwnerCallbackFailure(failure);
    }
  }

  /** Runs an owner-supplied callback, wrapping any {@link RuntimeException} it throws. */
  public static void owner(Runnable callback) {
    try {
      callback.run();
    } catch (RuntimeException failure) {
      throw new OwnerCallbackFailure(failure);
    }
  }
}
