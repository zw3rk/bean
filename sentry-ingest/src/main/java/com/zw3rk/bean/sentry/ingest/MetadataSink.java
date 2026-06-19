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
package com.zw3rk.bean.sentry.ingest;

import com.zw3rk.bean.sentry.event.SentryEvent;

/**
 * Where decoded event metadata is written for analytics. Pluggable: the MVP {@link
 * JsonlMetadataSink} appends one JSON object per line; a ClickHouse sink slots in behind the same
 * interface (design §3, §14). {@link #flush} must make accepted events durable — the ingest calls it
 * before acknowledging a batch, so a 200 means the data survived.
 */
public interface MetadataSink extends AutoCloseable {

  /** Record one decoded event. */
  void accept(SentryEvent event);

  /** Make all accepted events durable. */
  void flush();

  @Override
  void close();
}
