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

import com.zw3rk.bean.index.IngestBlock;
import java.util.Objects;

/** Small runner helpers for projection categories without owning sink lifecycle. */
public final class ProjectionRunners {

  private ProjectionRunners() {}

  public static long runBlockFold(
      ProjectionContext context,
      Iterable<IngestBlock> blocks,
      ProjectionSink sink,
      BlockFoldProjection projection) {
    Objects.requireNonNull(context, "context");
    Objects.requireNonNull(blocks, "blocks");
    Objects.requireNonNull(sink, "sink");
    Objects.requireNonNull(projection, "projection");
    long applied = 0;
    for (IngestBlock block : blocks) {
      projection.apply(context, Objects.requireNonNull(block, "block"), sink);
      applied++;
    }
    return applied;
  }

  public static void runSnapshot(
      ProjectionContext context, ProjectionSink sink, SnapshotProjection projection) {
    Objects.requireNonNull(context, "context");
    Objects.requireNonNull(sink, "sink");
    Objects.requireNonNull(projection, "projection");
    projection.emit(context, sink);
  }
}
