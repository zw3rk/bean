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
package com.zw3rk.bean.index.leios;

import java.util.Objects;
import java.util.Optional;

/** Last known operational status of the optional Leios follower/store. */
public record LeiosFollowerStatus(
    boolean enabled,
    String state,
    long highWaterSlot,
    long lastReconnectMillis,
    Optional<String> lastError) {

  public static final LeiosFollowerStatus DISABLED =
      new LeiosFollowerStatus(false, "disabled", 0, 0, Optional.empty());

  public LeiosFollowerStatus {
    Objects.requireNonNull(state, "state");
    Objects.requireNonNull(lastError, "lastError");
    if (state.isBlank()) {
      throw new IllegalArgumentException("state must not be blank");
    }
    if (highWaterSlot < 0) {
      throw new IllegalArgumentException("highWaterSlot must be non-negative: " + highWaterSlot);
    }
    if (lastReconnectMillis < 0) {
      throw new IllegalArgumentException(
          "lastReconnectMillis must be non-negative: " + lastReconnectMillis);
    }
  }
}
