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
package com.zw3rk.bean.sentry.validator;

import java.util.Arrays;
import java.util.Objects;

/** Sentry-owned exact chain point with copied hash bytes and value equality. */
public record LedgerStatePoint(long slot, byte[] hash) {

  public LedgerStatePoint {
    if (slot < 0) {
      throw new IllegalArgumentException("slot must be non-negative");
    }
    hash = Objects.requireNonNull(hash, "hash").clone();
    if (hash.length != 32) {
      throw new IllegalArgumentException("hash must be 32 bytes, got " + hash.length);
    }
  }

  @Override
  public byte[] hash() {
    return hash.clone();
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof LedgerStatePoint point
        && slot == point.slot
        && Arrays.equals(hash, point.hash);
  }

  @Override
  public int hashCode() {
    return 31 * Long.hashCode(slot) + Arrays.hashCode(hash);
  }
}
