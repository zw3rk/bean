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
package com.zw3rk.bean.node;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * A stop action that can be requested before the thing it stops exists (ZD164).
 *
 * <p>The node-shutdown hook is registered in the serve stage but the Mithril signer loop is
 * created two stages later. Publish {@link #stop()} first, then create the loop with {@link
 * #startAndBind}. Start-and-bind runs under this object's monitor, and so does the stop request:
 *
 * <ul>
 *   <li>a stop requested BEFORE the start makes {@code startAndBind} skip the start, so nothing is
 *       left running for the shutdown to miss;
 *   <li>a stop requested DURING the start waits for the start and the bind to finish, then stops
 *       the new loop;
 *   <li>a stop requested after the bind stops it, exactly once.
 * </ul>
 *
 * <p>A stop that stops a loop does so while holding the monitor, so the stopper must be bounded
 * (the signer's is: {@code stopAndJoin} with a timeout).
 */
final class LateBoundStop {

  private Runnable stopper;
  private boolean stopRequested;
  private boolean stopped;

  /** The action to publish to the shutdown hook: request the stop, run it if already bound. */
  Runnable stop() {
    return this::requestStop;
  }

  private synchronized void requestStop() {
    stopRequested = true;
    runIfReady();
  }

  /**
   * Run {@code starter} unless a stop was already requested, and bind the stopper it returns, all
   * under the monitor. A stop requested meanwhile waits for this to finish, then runs.
   *
   * @return whether the starter ran
   */
  synchronized boolean startAndBind(Supplier<Optional<Runnable>> starter) {
    if (stopRequested) {
      return false;
    }
    starter.get().ifPresent(this::bind);
    return true;
  }

  /** Attach the real stopper; if a stop was already requested it runs now. */
  synchronized void bind(Runnable realStopper) {
    this.stopper = realStopper;
    runIfReady();
  }

  private void runIfReady() {
    if (stopRequested && stopper != null && !stopped) {
      stopped = true;
      stopper.run();
    }
  }
}
