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
package com.zw3rk.bean.index.backend;

import com.zw3rk.bean.index.BlockStore;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.LiveIndex;
import java.util.Optional;

/** One configured storage backend plus its read/write index and whole-block store. */
public interface IndexBackend extends AutoCloseable {

  LiveIndex liveIndex();

  BlockStore blockStore();

  BackendCapabilities capabilities();

  Optional<IndexPoint> settledTip();

  default ProjectionSeed projections() {
    return ProjectionSeed.EMPTY;
  }

  @Override
  default void close() throws Exception {}
}
