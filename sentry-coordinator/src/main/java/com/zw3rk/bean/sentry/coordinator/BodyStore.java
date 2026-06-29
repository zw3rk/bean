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

import java.util.Optional;
import java.util.stream.Stream;

/**
 * The coordinator's body store — content-addressed by the key {@code raw/<network>/<kind>/<idhex>}
 * (lode/plan/bean-sentry-coordinator.md §1). {@link #has} is the dedup authority (the CF Worker uses
 * {@code R2.head}; this uses the local FS); swap the implementation for R2 without touching the
 * server. A double {@link #put} of the same key overwrites identical bytes (idempotent).
 */
public interface BodyStore {

  /** True if a body is already stored under {@code key}. */
  boolean has(String key);

  /** Stored body bytes for {@code key}, if present. */
  Optional<byte[]> get(String key);

  /** Store {@code body} under {@code key} (idempotent for a content-addressed key). */
  void put(String key, byte[] body);

  /** Every stored key — used to rebuild the bloom. */
  Stream<String> keys();
}
