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
package com.zw3rk.bean.index.leios;

import java.util.Objects;

/**
 * Design marker for future dimensioned projections. Existing {@code QueryIndex} APIs remain
 * canonical-only; this type is intentionally not wired into any current keyspace.
 */
public record IndexViewId(Kind kind, String candidateId) {

  public enum Kind {
    CANONICAL,
    OBSERVED,
    CERTIFIED,
    SPECULATIVE
  }

  public static final IndexViewId CANONICAL = new IndexViewId(Kind.CANONICAL, "");
  public static final IndexViewId OBSERVED = new IndexViewId(Kind.OBSERVED, "");
  public static final IndexViewId CERTIFIED = new IndexViewId(Kind.CERTIFIED, "");

  public static IndexViewId speculative(String candidateId) {
    return new IndexViewId(Kind.SPECULATIVE, candidateId);
  }

  public IndexViewId {
    Objects.requireNonNull(kind, "kind");
    Objects.requireNonNull(candidateId, "candidateId");
    if (kind == Kind.SPECULATIVE) {
      if (candidateId.isBlank()) {
        throw new IllegalArgumentException("speculative views require a candidateId");
      }
    } else if (!candidateId.isEmpty()) {
      throw new IllegalArgumentException(kind + " views must not carry a candidateId");
    }
  }
}
