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
package com.zw3rk.bean.index.backfill;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * An in-process, queryable status board: the latest {@link BackfillProgress} per job. Backs a
 * bean-index status endpoint (or a test assertion) without any external dependency. Thread-safe —
 * the fold publishes from its worker thread while a reader queries concurrently.
 */
public final class InMemoryBackfillProgressSink implements BackfillProgressSink {

  private final ConcurrentHashMap<String, BackfillProgress> latest = new ConcurrentHashMap<>();

  @Override
  public void publish(BackfillProgress progress) {
    latest.put(progress.job(), progress);
  }

  /** The most recent snapshot for {@code job}, if the job has published anything. */
  public Optional<BackfillProgress> latest(String job) {
    return Optional.ofNullable(latest.get(job));
  }

  /** A snapshot of the latest status of every known job. */
  public List<BackfillProgress> all() {
    return List.copyOf(latest.values());
  }
}
