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
package com.zw3rk.bean.network.protocols.leios;

/**
 * A measurement-only hook the Leios stores call at the boundaries of their sub-steps (monitor
 * acquired, entry inserted, observer returned, ...). The node's default-off forge phase timers
 * implement it; {@link #NONE} does nothing and reads no clock, so a store called without a timer
 * behaves exactly as before.
 */
@FunctionalInterface
public interface PhaseMarks {

  /** Charge the time since the previous mark to {@code name}. */
  void mark(String name);

  /** The disabled hook: no clock read, no allocation. */
  PhaseMarks NONE = name -> {};
}
