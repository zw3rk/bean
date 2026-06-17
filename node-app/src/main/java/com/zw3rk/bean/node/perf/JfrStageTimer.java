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
package com.zw3rk.bean.node.perf;

import com.zw3rk.bean.node.bench.StageTimer;
import com.zw3rk.bean.node.perf.jfr.StageEvent;

/**
 * A {@link StageTimer} that commits a {@link StageEvent} per stage, so the live node's adoption-stage
 * timings flow into JDK Flight Recorder for the {@code bean-perf} analyser — the same seam the replay
 * harness reads from (lode/plan/live-performance-framework.md §3). Stateless and thread-safe: each
 * {@code record} builds and commits its own event.
 *
 * <p>When no recording enables {@code bean.stage.Stage}, {@link jdk.jfr.Event#shouldCommit()} is a
 * cheap volatile read returning {@code false}, so this is effectively a no-op on the hot path — the
 * production default remains {@link StageTimer#NOOP} unless a recording is active.
 */
public final class JfrStageTimer implements StageTimer {

  @Override
  public void record(Stage stage, long nanos) {
    StageEvent e = new StageEvent();
    if (e.shouldCommit()) {
      e.stage = stage.name();
      e.nanos = nanos;
      e.commit();
    }
  }
}
