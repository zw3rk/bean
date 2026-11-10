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
package com.zw3rk.bean.node.localclient;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * ZD82: whether the node's ledger state is still being bound into the N2C query surface.
 *
 * <p>The N2C socket is bound in stage 3, the ledger in stages 5 to 8, so a client can ask for a
 * ledger-backed answer (stake addresses, pools, the Leios committee) while the reader has nothing
 * to read. Answering then would be wrong (an empty "unregistered" for tag 10, a refusal that closes
 * the mux for tags 40/41). The dispatcher parks such a query on this latch instead and answers it
 * once the boot has bound the ledger; {@code query tip} and every query that needs no ledger
 * answers at once.
 *
 * <p>Upstream never serves N2C before its ledger exists ({@code Ouroboros/Consensus/Node.hs:572}
 * {@code openChainDB}, {@code :646} {@code initNodeKernel}, {@code :692} {@code
 * mkNodeToClientApps}); bean keeps the early socket for boot observability and parks instead.
 *
 * <p>A state that never calls {@link #expect()} is resolved from the start, so scripted states,
 * the replay tools and every test see no parking.
 */
public final class LedgerBindLatch {

  /** The latch of a state with nothing to wait for. */
  public static final LedgerBindLatch RESOLVED = new LedgerBindLatch();

  private volatile CountDownLatch pending;

  /** The boot will bind a ledger: queries that need one wait from now until {@link #resolve()}. */
  public void expect() {
    if (this != RESOLVED && pending == null) {
      pending = new CountDownLatch(1);
    }
  }

  /** The boot has bound what it will bind (or decided there is no ledger): release the parked. */
  public void resolve() {
    CountDownLatch latch = pending;
    if (latch != null) {
      latch.countDown();
    }
  }

  /** Whether a ledger bind is still outstanding. */
  public boolean isPending() {
    CountDownLatch latch = pending;
    return latch != null && latch.getCount() > 0;
  }

  /**
   * Wait for {@link #resolve()} up to {@code timeoutNanos}.
   *
   * @return {@code true} if the bind is resolved, {@code false} if the wait ended first (timeout or
   *     interrupt; an interrupt is re-asserted on the thread)
   */
  public boolean awaitResolved(long timeoutNanos) {
    CountDownLatch latch = pending;
    if (latch == null) {
      return true;
    }
    try {
      return latch.await(timeoutNanos, TimeUnit.NANOSECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    }
  }
}
