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
 *
 * <p><b>Path attribution (A1).</b> Each serve/pull is tagged with a {@link DiffusionPath} so the
 * tracker can attribute the relay egress that was previously invisible. The path-aware overloads
 * are the primary API; the legacy 3-arg methods remain for backward compatibility and the default
 * path-aware implementation delegates to them (dropping the path), so an observer that only
 * overrides the 3-arg methods still receives every event.
 */
public interface DiffusionObserver {

  /** A no-op observer — the default when diffusion tracking is not wired. */
  DiffusionObserver NOOP = new DiffusionObserver() {};

  /** We served {@code blockHash}'s header to {@code peer} over ChainSync (a rollForward). */
  default void onAnnounce(byte[] blockHash, long slot, String peer) {}

  /** {@code peer} pulled the whole block {@code blockHash} from us over BlockFetch. */
  default void onPull(byte[] blockHash, long slot, String peer) {}

  /**
   * As {@link #onAnnounce(byte[], long, String)} but tagged with the serve {@code path} (A1). The
   * default delegates to the legacy 3-arg method so an observer overriding only that still fires.
   */
  default void onAnnounce(byte[] blockHash, long slot, String peer, DiffusionPath path) {
    onAnnounce(blockHash, slot, peer);
  }

  /**
   * As {@link #onPull(byte[], long, String)} but tagged with the serve {@code path} (A1). The
   * default delegates to the legacy 3-arg method so an observer overriding only that still fires.
   */
  default void onPull(byte[] blockHash, long slot, String peer, DiffusionPath path) {
    onPull(blockHash, slot, peer);
  }
}
