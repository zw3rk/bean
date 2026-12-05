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
package com.zw3rk.bean.observability.trace;

import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * One trace event: a dot-joined upstream namespace plus its {@code data} object payload and the
 * upstream severity ({@code sev}) for the envelope.
 *
 * <p>The {@code data} map must contain the {@code kind} key; every factory in {@link TraceEvents}
 * sets it. Keys are stored in ascending order so the rendered object lists keys the way upstream's
 * aeson encoding does (aeson KeyMaps are ordered by default). {@code sev} defaults to {@code
 * "Info"}; namespaces upstream renders at another severity pass it explicitly (Debug for the
 * per-slot forge context and TxSubmission inbound lines, Notice for {@code AddedToCurrentChain},
 * Warning for {@code Shutdown.Requesting}).
 */
public record TraceEvent(String namespace, Map<String, Object> data, String sev) {

  public TraceEvent {
    Objects.requireNonNull(namespace, "namespace");
    Objects.requireNonNull(data, "data");
    Objects.requireNonNull(sev, "sev");
    data = new TreeMap<>(data);
    if (!data.containsKey("kind")) {
      throw new IllegalArgumentException("trace data must carry a 'kind' key");
    }
  }

  /** Convenience shape for the common {@code "Info"} severity. */
  public TraceEvent(String namespace, Map<String, Object> data) {
    this(namespace, data, "Info");
  }
}
