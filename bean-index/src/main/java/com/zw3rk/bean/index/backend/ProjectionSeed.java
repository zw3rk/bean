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

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Placeholder for backend-supplied projection snapshots.
 *
 * <p>The SPI carries this now so a RocksDB backend or full LSM projection bundle can be added
 * without splitting runtime assembly again.
 */
public record ProjectionSeed(
    boolean complete,
    List<ProjectionSnapshot> snapshots,
    Optional<ProjectionBundleStore.Bundle> bundle) {

  public static final ProjectionSeed EMPTY = new ProjectionSeed(false, List.of(), Optional.empty());

  public ProjectionSeed {
    Objects.requireNonNull(snapshots, "snapshots");
    Objects.requireNonNull(bundle, "bundle");
    snapshots = List.copyOf(snapshots);
  }
}
