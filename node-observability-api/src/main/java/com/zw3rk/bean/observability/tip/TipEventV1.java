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
package com.zw3rk.bean.observability.tip;

import java.util.Objects;

/**
 * Version-one neutral notification that a node adopted a new chain tip.
 *
 * <p>The class name and {@link #SCHEMA} make compatibility explicit across separately distributed
 * node and operator-tool artifacts. The hash is copied both into and out of the record.
 */
public record TipEventV1(long slot, long blockNo, byte[] hash, long adoptedAtMillis) {

  public static final String SCHEMA = "cardano-bean.tip-event.v1";

  public TipEventV1 {
    hash = Objects.requireNonNull(hash, "hash").clone();
  }

  @Override
  public byte[] hash() {
    return hash.clone();
  }
}
