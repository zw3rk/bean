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

/**
 * A stop action that can be requested before the thing it stops exists (ZD164).
 *
 * <p>The node-shutdown hook is registered in the serve stage but the Mithril signer loop is
 * created two stages later. A stop handle published only after the loop starts leaves a window
 * where a shutdown finds nothing to stop and goes on to close the stores under a live loop. Publish
 * {@link #stop()} first; {@link #bind} the real stopper once the loop exists. Whichever of the two
 * happens second performs the stop, exactly once, so no ordering of shutdown and start can leave
 * the loop running.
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
