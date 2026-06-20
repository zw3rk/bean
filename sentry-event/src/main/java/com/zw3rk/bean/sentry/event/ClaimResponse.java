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
package com.zw3rk.bean.sentry.event;

import java.util.List;

/**
 * The coordinator's per-item verdict for a {@link ClaimRequest}
 * (lode/plan/bean-sentry-coordinator.md §1): {@code SKIP} (body already in R2) or {@code UPLOAD}
 * with a short-TTL presigned PUT URL the sentry uses to push the body straight to R2.
 *
 * @param results one per requested item (same order)
 */
public record ClaimResponse(List<ClaimResult> results) {

  public ClaimResponse {
    results = List.copyOf(results);
  }

  public enum Decision {
    /** Already known (in R2) — do not fetch/push the body. */
    SKIP,
    /** New — fetch the body and PUT it to {@code putUrl}. */
    UPLOAD
  }

  /**
   * @param id the claimed id (echoed; defensively copied)
   * @param decision SKIP or UPLOAD
   * @param putUrl presigned R2 PUT URL for UPLOAD (empty for SKIP)
   * @param expiresEpochSec when {@code putUrl} expires (0 for SKIP)
   */
  public record ClaimResult(byte[] id, Decision decision, String putUrl, long expiresEpochSec) {
    public ClaimResult {
      id = id.clone();
    }

    @Override
    public byte[] id() {
      return id.clone();
    }
  }
}
