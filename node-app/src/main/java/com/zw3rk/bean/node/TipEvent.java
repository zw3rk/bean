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
 * #137: an immutable chain-tip-adoption event. The follow publishes one to {@link TipEvents} each
 * time it adopts a new tip; the producer's late-spin awaits the next one
 * (event-driven-forge-veto.md).
 *
 * <p>The {@code hash} byte array is defensively copied on construction; the generated {@code
 * hash()} accessor returns that internal reference (a caller must not mutate it).
 */
record TipEvent(long slot, long blockNo, byte[] hash, long adoptedAtMillis) {
  TipEvent {
    hash = hash.clone(); // defensive copy — byte[] field in a record
  }
}
