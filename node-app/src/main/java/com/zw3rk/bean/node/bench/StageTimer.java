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

import java.util.function.Supplier;

/**
 * Per-stage timing hook threaded through the block-adoption path, so the <em>same</em> code is
 * measured by the replay harness and left untaxed in production. The follower holds a {@code
 * StageTimer} and the production composition injects {@link #NOOP}; the benchmark injects a {@link
 * RecordingStageTimer}.
 *
 * <p>Deliberately not a singleton — there is no mutable static state (CLAUDE.md). {@link
 * System#nanoTime()} has ~tens-of-ns granularity, so this times whole <em>stages</em> of adoption;
 * individual cryptographic operations (one {@code Ed25519.verify}) belong to the JMH micro layer,
 * not here. Implementations must be thread-safe: the witness-verify stage may run across several
 * threads once parallelised.
 */
public interface StageTimer {

  /** The coarse stages of adopting one block. */
  enum Stage {
    DECODE,
    HEADER_VERIFY,
    WITNESS_VERIFY,
    APPLY,
    PERSIST,
    MEMPOOL
  }

  /** The production no-op: records nothing, zero overhead. */
  StageTimer NOOP = (stage, nanos) -> {};

  /** Record that {@code stage} took {@code nanos} nanoseconds. */
  void record(Stage stage, long nanos);

  /** Time a side-effecting body and attribute its elapsed time to {@code stage}. */
  default void time(Stage stage, Runnable body) {
    long t0 = System.nanoTime();
    try {
      body.run();
    } finally {
      record(stage, System.nanoTime() - t0);
    }
  }

  /** Time a value-returning body and attribute its elapsed time to {@code stage}. */
  default <T> T time(Stage stage, Supplier<T> body) {
    long t0 = System.nanoTime();
    try {
      return body.get();
    } finally {
      record(stage, System.nanoTime() - t0);
    }
  }
}
