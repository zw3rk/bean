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

/**
 * Where a {@link BackfillJob} publishes its {@link BackfillProgress}. Implementations expose the
 * status: {@link InMemoryBackfillProgressSink} keeps the latest per job queryable in-process;
 * {@link ClickHouseBackfillProgressSink} upserts it into {@code sentry.backfill_progress}. A
 * publish must never throw the fold off course, so publishing errors are the sink's to absorb (the
 * ClickHouse sink is best-effort).
 */
@FunctionalInterface
public interface BackfillProgressSink {

  /** Publish the latest progress snapshot. */
  void publish(BackfillProgress progress);

  /** A sink that discards progress (the default when a job is run without a status surface). */
  static BackfillProgressSink noop() {
    return progress -> {};
  }

  /** Fan a publish out to both sinks (e.g. in-memory status + the ClickHouse table). */
  default BackfillProgressSink andThen(BackfillProgressSink other) {
    return progress -> {
      publish(progress);
      other.publish(progress);
    };
  }
}
