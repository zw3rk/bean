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
package com.zw3rk.bean.sentry.coordinator;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory pending-upload guard (lode/plan/bean-sentry-coordinator.md §1, C4 "no double-upload"):
 * when a claim hands a sentry an {@code UPLOAD}, the key is marked pending so a <em>concurrent</em>
 * claim of the same new body gets {@code SKIP} instead — exactly one sentry uploads. If that sentry
 * dies before storing, the {@code ttl} lets the key be re-offered (best-effort, never lost).
 * Cleared when the body is stored. Thread-safe.
 */
public final class PendingClaims {

  private final Map<String, Long> pendingUntil = new ConcurrentHashMap<>(); // key -> expiry millis

  /** Try to claim {@code key} for upload; true = caller should UPLOAD, false = already pending. */
  public boolean tryClaim(String key, long ttlMillis) {
    long now = System.currentTimeMillis();
    boolean[] won = {false};
    // compute is atomic per key: take the slot iff it's free or the prior claim expired.
    pendingUntil.compute(
        key,
        (k, expiry) -> {
          if (expiry == null || expiry <= now) {
            won[0] = true;
            return now + ttlMillis;
          }
          return expiry;
        });
    return won[0];
  }

  /** Release a pending claim once the body is stored (or to re-offer it). */
  public void clear(String key) {
    pendingUntil.remove(key);
  }
}
