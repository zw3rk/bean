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
import java.util.List;

/**
 * Fans an event out to several {@link MetadataSink}s — e.g. the human-readable {@link
 * JsonlMetadataSink} and the machine-readable {@link CborLogMetadataSink} (and, later, a ClickHouse
 * sink) at once. {@link #flush} forces all sinks before the ingest acknowledges a batch.
 */
public final class CompositeMetadataSink implements MetadataSink {

  private final List<MetadataSink> sinks;

  public CompositeMetadataSink(MetadataSink... sinks) {
    this.sinks = List.of(sinks);
  }

  @Override
  public void accept(SentryEvent event) {
    for (MetadataSink sink : sinks) {
      sink.accept(event);
    }
  }

  @Override
  public void flush() {
    for (MetadataSink sink : sinks) {
      sink.flush();
    }
  }

  @Override
  public void close() {
    RuntimeException first = null;
    for (MetadataSink sink : sinks) {
      try {
        sink.close();
      } catch (RuntimeException e) {
        if (first == null) {
          first = e;
        } else {
          first.addSuppressed(e);
        }
      }
    }
    if (first != null) {
      throw first;
    }
  }
}
