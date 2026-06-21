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
package com.zw3rk.bean.index.anchor;

/**
 * Where {@code sentry.metadata_anchor} rows go (Workstream E). Pluggable: {@link JsonlAnchorSink}
 * appends one JSON object per line (for the {@code load.sh} backfill); {@link ClickHouseAnchorSink}
 * streams them straight into ClickHouse. {@link #flush} must make accepted rows durable.
 */
public interface MetadataAnchorSink {

  /** Record one archive row. */
  void accept(MetadataArchive.ArchiveRow row);

  /** Make all accepted rows durable. */
  void flush();
}
