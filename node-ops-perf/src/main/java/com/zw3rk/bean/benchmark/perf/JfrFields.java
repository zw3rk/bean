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
package com.zw3rk.bean.benchmark.perf;

import jdk.jfr.consumer.RecordedEvent;

/**
 * Defensive accessors for {@link RecordedEvent} fields, so the offline {@code bean-perf} analysers
 * <b>degrade gracefully</b> on a recording whose {@code bean.*} events don't carry exactly the
 * fields this build expects — a cross-version recording (a field renamed/added/removed since), a
 * same-named event from another producer, or a partial event. {@link RecordedEvent#getLong}/{@code
 * getString}/{@code getDuration} throw {@link IllegalArgumentException} on a missing (or, for
 * {@code getDuration}, non-{@code @Timespan}) field, which would otherwise abort the whole analysis
 * mid-reduce; these helpers return a default instead. For a normal same-version bean recording
 * every field is present, so behaviour is unchanged.
 */
final class JfrFields {

  private JfrFields() {}

  static long longOr(RecordedEvent e, String field, long dflt) {
    return e.hasField(field) ? e.getLong(field) : dflt;
  }

  /** {@code null} if the field is absent (callers already treat a null blockHash as "skip"). */
  static String stringOrNull(RecordedEvent e, String field) {
    return e.hasField(field) ? e.getString(field) : null;
  }

  /**
   * A duration field in nanoseconds. Handles both a {@code @Timespan}-annotated field (the normal
   * case) and a plain {@code long} of the same name (a variant emitter), and a missing field.
   */
  static long durationNanosOr(RecordedEvent e, String field, long dflt) {
    if (!e.hasField(field)) {
      return dflt;
    }
    try {
      return e.getDuration(field).toNanos();
    } catch (RuntimeException notATimespan) {
      // Field exists but isn't @Timespan-annotated — read it as a raw long.
      try {
        return e.getLong(field);
      } catch (RuntimeException wrongType) {
        return dflt;
      }
    }
  }
}
