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
package com.zw3rk.bean.node.perf.jfr;

import com.zw3rk.bean.observability.jfr.BeanEventNames;
import jdk.jfr.Category;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Timespan;

/**
 * One coarse adoption stage (DECODE / HEADER_VERIFY / WITNESS_VERIFY / APPLY / PERSIST / MEMPOOL)
 * and its measured duration. Emitted by {@link com.zw3rk.bean.node.perf.JfrStageTimer}, so
 * the <em>same</em> {@code StageTimer} seam that the replay harness reads from also feeds the live
 * recording — one substrate (lode/plan/live-performance-framework.md §3). The {@code bean-perf
 * machperf} analysis reduces these to per-stage CDFs.
 *
 * <p>The duration is carried as an explicit {@link Timespan} field rather than the event's
 * intrinsic begin/commit duration, because {@code StageTimer} already measured it with {@code
 * nanoTime}.
 */
@Name(BeanEventNames.STAGE)
@Label("Adoption Stage")
@Category({"bean", "stage"})
@StackTrace(false)
public final class StageEvent extends Event {

  @Label("Stage")
  public String stage;

  @Label("Duration")
  @Timespan(Timespan.NANOSECONDS)
  public long nanos;
}
