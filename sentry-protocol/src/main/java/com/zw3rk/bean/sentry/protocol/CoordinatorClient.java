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
package com.zw3rk.bean.sentry.protocol;

import com.zw3rk.bean.sentry.event.BloomFilter;
import com.zw3rk.bean.sentry.event.ClaimRequest;
import com.zw3rk.bean.sentry.event.ClaimResponse;
import java.util.Optional;

/**
 * The sentry's view of the body-dedup coordinator (lode/plan/bean-sentry-coordinator.md §1) — the
 * same contract whether a Cloudflare Worker (C2) or the JDK module (C3) serves it. Three calls:
 * fetch the bloom, claim a batch of ids, and PUT a body to a presigned R2 URL. Implementations are
 * the real HTTP client and a test stub.
 */
public interface CoordinatorClient {

  /**
   * {@code GET /v1/known.bloom?network=…}. Returns empty when nothing newer than {@code
   * haveGeneration} is available (HTTP 304) or on a transient error — the caller keeps its current
   * bloom.
   */
  Optional<BloomFilter> fetchBloom(String network, long haveGeneration);

  /** {@code POST /v1/bodies/claim} — per-id SKIP / UPLOAD(+presigned PUT URL). */
  ClaimResponse claim(ClaimRequest request);

  /** PUT a body straight to R2 via the presigned URL the claim returned. */
  void putBody(String presignedUrl, byte[] body);
}
