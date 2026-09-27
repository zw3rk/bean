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
 * A test seam for {@link FullNodeMain#run}. {@link #onWired} is invoked exactly once, at the follow
 * seam (all wiring done, follow loop not yet started), with a {@link BootProbe} of the wired
 * components. {@link #PRODUCTION} is a no-op, so a production boot ({@link FullNodeMain#main}) is
 * behaviour-identical to the former inline {@code main()}. A harness supplies its own hook to
 * capture the probe and (typically) throw, unwinding out of the boot's try-with-resources — closing
 * every opened resource exactly as shutdown would — before any peer is dialed.
 */
@FunctionalInterface
public interface BootHooks {

  /** Invoked once at the follow seam with the wired components. */
  void onWired(BootProbe probe);

  /**
   * Invoked as each named boot stage begins, in boot order, so a harness can pin the order of the
   * stages and observe process-wide state at a stage boundary. A no-op by default, and in {@link
   * #PRODUCTION}.
   */
  default void onStage(String stage) {}

  /** The production hook: does nothing. */
  BootHooks PRODUCTION = probe -> {};
}
