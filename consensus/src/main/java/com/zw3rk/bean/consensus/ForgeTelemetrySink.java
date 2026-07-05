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
package com.zw3rk.bean.consensus;

/**
 * A fire-and-forget sink for forge-path telemetry (P0.3 / task #141 — announce-first). The forge
 * thread must publish a freshly-forged header as fast as possible; everything between "I lead this
 * slot" and the ChainDB append + {@code notifyAll} is pure latency on the one thread that has to
 * announce first. The post-append forge log line and the per-forge CSV rows are pure telemetry, so
 * they are handed here instead of being written inline on the block-producer thread.
 *
 * <p>The single abstract method takes an already-prepared {@link Runnable} — the caller builds any
 * value it wants captured (the formatted line, the CSV inputs) on the forge thread, and only the
 * side-effecting I/O runs through the sink. Implementations must run submitted tasks <b>in
 * submission order</b> (FIFO): the CSV rows for block <i>N</i> must land before block <i>N+1</i>'s.
 *
 * <p>The default {@link #DIRECT} runs the task inline on the calling thread, so an un-wired {@link
 * ForgeLoop} (unit tests, a sole-producer path with no drain) keeps the exact synchronous behaviour
 * it had before #141. Production wires {@link AsyncForgeTelemetry}, a bounded single-consumer queue
 * drained by one virtual thread, so the writes leave the forge thread entirely.
 */
@FunctionalInterface
public interface ForgeTelemetrySink {

  /**
   * Hand a telemetry task to the sink. Must not throw back to the caller (telemetry must never
   * break a forge) and must preserve submission order across calls.
   */
  void submit(Runnable task);

  /** Run tasks inline on the calling thread — the no-drain default (synchronous, order-trivial). */
  ForgeTelemetrySink DIRECT = Runnable::run;
}
