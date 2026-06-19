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
package com.zw3rk.bean.plutus.uplc;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Run a task on a fresh thread with a large, FIXED stack, propagating its result or throwable.
 *
 * <p>The UPLC flat decoder and several {@code Data} builtins are recursive-descent; their nesting
 * depth is attacker-influenced (a small adversarial script / a deep redeemer). On a default ~512
 * KiB platform stack that overflows with an uncatchable {@code StackOverflowError} — a phase-2 DoS,
 * and being {@code -Xss}-dependent, a consensus-divergence + a follower wedge (one node
 * crashes/rejects, another with a bigger stack succeeds). Running on a large fixed stack makes an
 * <em>explicit</em> depth cap (not the host {@code -Xss}) the boundary: realistic-but-deep inputs
 * are handled exactly like cardano-node (no wedge), and a truly-pathological one fails closed with
 * a clean exception. (lode/research/fuzzing/uplc-attack-surface.md U-1/U-2.)
 */
final class DeepStack {

  private DeepStack() {}

  /**
   * 128 MiB — reserved (not committed) virtual stack, sized well above the decoder/Data depth caps.
   */
  static final long BYTES = 128L << 20;

  static <T> T run(String name, Supplier<T> task) {
    var result = new AtomicReference<T>();
    var error = new AtomicReference<Throwable>();
    Thread t =
        new Thread(
            null,
            () -> {
              try {
                result.set(task.get());
              } catch (Throwable e) {
                error.set(e);
              }
            },
            name,
            BYTES);
    t.start();
    try {
      t.join();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(name + " interrupted", e);
    }
    Throwable e = error.get();
    if (e instanceof RuntimeException re) {
      throw re;
    }
    if (e instanceof Error er) {
      throw er;
    }
    if (e != null) {
      throw new IllegalStateException(e);
    }
    return result.get();
  }
}
