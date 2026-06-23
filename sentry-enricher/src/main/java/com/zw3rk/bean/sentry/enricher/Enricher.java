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
package com.zw3rk.bean.sentry.enricher;

/**
 * One enrichment pass over the captured bodies — implemented by {@link ObjectStoreEnricher} (local
 * raw store, non-dedup profiles) and {@link CoordinatorEnricher} (bodies fetched from R2 via the
 * coordinator, the GLOBAL_DEDUP profile).
 */
public interface Enricher {
  /** Enrich every not-yet-seen body; returns how many were enriched this pass. */
  int enrichOnce();

  /** How many bodies have been enriched so far (for the service log). */
  int processedCount();
}
