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
package com.zw3rk.bean.node;

/**
 * A serve-path hook for measuring how fast a block we forged propagates: the relay readers ({@code
 * LoggingChainReader}, wrapping the ChainReader on both serve paths) notify it when they serve a
 * header (an <em>announce</em> over ChainSync) or a whole block (a <em>pull</em> over BlockFetch).
 * The {@link DiffusionTracker} implementation correlates these against the blocks the producer
 * registers and records forge-relative timings; for any other block the calls are a cheap miss.
 *
 * <p>Called concurrently from many peer-serving virtual threads, so implementations must be
 * thread-safe. The {@link #NOOP} default makes diffusion tracking opt-in (no tracker ⇒ no overhead
 * beyond an interface call).
 */
public interface DiffusionObserver {

  /** A no-op observer — the default when diffusion tracking is not wired. */
  DiffusionObserver NOOP = new DiffusionObserver() {};

  /** We served {@code blockHash}'s header to {@code peer} over ChainSync (a rollForward). */
  default void onAnnounce(byte[] blockHash, long slot, String peer) {}

  /** {@code peer} pulled the whole block {@code blockHash} from us over BlockFetch. */
  default void onPull(byte[] blockHash, long slot, String peer) {}
}
