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

import com.zw3rk.bean.sentry.validator.DryRunValidator.Verdict;

/**
 * A destination for dry-run {@link Verdict}s — the two interchangeable shapes the orchestrator
 * picks between: {@link VerdictWriter} (JSONL → ClickHouse via the batch {@code load.sh}) and
 * {@link ClickHouseVerdictSink} (straight to ClickHouse, near-real-time, §5c). {@link #write}
 * records a verdict; {@link #flush} makes any buffered verdicts durable (a no-op for the line
 * writer, which appends immediately).
 */
public interface VerdictSink extends AutoCloseable {

  /** Record a verdict (may buffer until {@link #flush}). */
  void write(Verdict verdict);

  /** Make any buffered verdicts durable. */
  default void flush() {}

  @Override
  default void close() {
    flush();
  }
}
