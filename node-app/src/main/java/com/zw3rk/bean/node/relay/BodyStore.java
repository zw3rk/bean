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
package com.zw3rk.bean.node.relay;

import java.util.Optional;

/**
 * Where the light relay keeps the block <b>bodies</b> it serves, keyed by header hash — the seam
 * that lets the bodies live in RAM ({@link InMemoryBodyStore}) or off-heap on disk ({@link
 * DiskBodyStore}, so a memory-constrained or mainnet-sized relay keeps only the header ring + an
 * offset index resident). The {@link WindowedChainReader} owns one and drives its lifecycle: {@code
 * put} on ingest, {@code get} on a BlockFetch serve, {@code remove} as the header window
 * evicts/reorgs, {@code clear} on a rollback-to-origin.
 *
 * <p><b>Thread-safety:</b> every call is made while the {@code WindowedChainReader} holds its own
 * monitor, so an implementation need not synchronize internally (it has a single logical caller).
 */
interface BodyStore extends AutoCloseable {

  /** Store {@code body} under {@code hash} (the store takes ownership / copies as needed). */
  void put(byte[] hash, byte[] body);

  /** The body stored under {@code hash}, or empty if not held. */
  Optional<byte[]> get(byte[] hash);

  /** Drop the body under {@code hash} (a no-op if absent). */
  void remove(byte[] hash);

  /** Drop every body (used on a rollback to origin). */
  void clear();

  /** Release any resources (close files, delete the on-disk store). Default no-op. */
  @Override
  default void close() {}
}
