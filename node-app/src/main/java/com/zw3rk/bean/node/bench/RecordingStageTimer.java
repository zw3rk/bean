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
package com.zw3rk.bean.node.bench;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * A thread-safe {@link StageTimer} that accumulates total nanoseconds and a call count per {@link
 * Stage}. Used by the replay benchmark to break a run down by stage. Uses a {@link LongAdder} per
 * stage so the parallelised witness-verify stage can record from many threads with minimal
 * contention.
 */
public final class RecordingStageTimer implements StageTimer {

  private final Map<Stage, LongAdder> nanos = new EnumMap<>(Stage.class);
  private final Map<Stage, LongAdder> counts = new EnumMap<>(Stage.class);

  public RecordingStageTimer() {
    for (Stage s : Stage.values()) {
      nanos.put(s, new LongAdder());
      counts.put(s, new LongAdder());
    }
  }

  @Override
  public void record(Stage stage, long ns) {
    nanos.get(stage).add(ns);
    counts.get(stage).increment();
  }

  /** Total nanoseconds attributed to {@code stage} so far. */
  public long totalNanos(Stage stage) {
    return nanos.get(stage).sum();
  }

  /** Number of times {@code stage} was recorded. */
  public long count(Stage stage) {
    return counts.get(stage).sum();
  }

  /** Snapshot of total nanoseconds per stage (insertion-ordered by {@link Stage}). */
  public Map<Stage, Long> totalsByStage() {
    Map<Stage, Long> out = new EnumMap<>(Stage.class);
    for (Stage s : Stage.values()) {
      out.put(s, nanos.get(s).sum());
    }
    return out;
  }

  /** Reset all accumulators (e.g. to discard a warm-up run). */
  public void reset() {
    for (Stage s : Stage.values()) {
      nanos.get(s).reset();
      counts.get(s).reset();
    }
  }
}
