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
package com.zw3rk.bean.index;

import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.util.Objects;
import java.util.Optional;

/**
 * A {@link BlockStore} over a co-located bean node's settled block store — serves whole blocks
 * straight from disk with no persistent extra heap (ADR-0011, footprint goal). The returned body
 * bytes are verbatim era-tagged CBOR owned by the caller. This adapter borrows the supplied reader:
 * its caller owns that reader, must keep it open for the adapter's lifetime, and closes it.
 */
public final class ImmutableDbBlockStore implements BlockStore {

  private final SettledBlockReader reader;

  /** Construct a non-owning adapter over {@code reader}; closing remains the caller's duty. */
  public ImmutableDbBlockStore(SettledBlockReader reader) {
    this.reader = Objects.requireNonNull(reader, "reader");
  }

  @Override
  public Optional<byte[]> blockByHash(byte[] hash) {
    if (hash == null || hash.length != 32) {
      return Optional.empty();
    }
    return reader.find(hash).map(SettledBlockReader.Block::bodyCbor);
  }

  @Override
  public Optional<byte[]> blockByHeight(long blockNo) {
    if (blockNo < 0) {
      return Optional.empty();
    }
    return reader.read(blockNo).map(SettledBlockReader.Block::bodyCbor);
  }

  @Override
  public Optional<byte[]> tipBlock() {
    return reader.tip().map(SettledBlockReader.Block::bodyCbor);
  }
}
