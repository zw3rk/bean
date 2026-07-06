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
package com.zw3rk.bean.index.projection;

import com.zw3rk.bean.index.analytics.JsonEachRowSinks;
import java.util.Objects;

/** Accepts projection rows without owning the underlying sink lifecycle. */
@FunctionalInterface
public interface ProjectionSink {

  void accept(ProjectionRow row);

  default void accept(TableSpec table, String jsonLine) {
    accept(ProjectionRow.of(table, jsonLine));
  }

  static ProjectionSink rowSink(JsonEachRowSinks.RowSink delegate) {
    Objects.requireNonNull(delegate, "delegate");
    return row -> delegate.accept(row.table().table(), row.jsonLine());
  }
}
