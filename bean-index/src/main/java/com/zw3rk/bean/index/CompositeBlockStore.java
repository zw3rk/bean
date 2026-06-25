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

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * A block store composed from settled historical storage plus a volatile live-tip window.
 *
 * <p>Live blocks are checked first so a just-followed block is visible to Ogmios/UtxoRPC even when
 * it has not aged into ImmutableDB yet. The settled store remains the fallback for historical
 * reads.
 */
public final class CompositeBlockStore implements BlockStore {

  private final BlockStore settled;
  private final BlockStore volatileTip;

  public CompositeBlockStore(BlockStore settled, BlockStore volatileTip) {
    this.settled = Objects.requireNonNull(settled, "settled");
    this.volatileTip = Objects.requireNonNull(volatileTip, "volatileTip");
  }

  @Override
  public Optional<byte[]> blockByHash(byte[] hash) {
    Optional<byte[]> live = volatileTip.blockByHash(hash);
    return live.isPresent() ? live : settled.blockByHash(hash);
  }

  @Override
  public Optional<byte[]> blockByHeight(long blockNo) {
    Optional<byte[]> live = volatileTip.blockByHeight(blockNo);
    return live.isPresent() ? live : settled.blockByHeight(blockNo);
  }

  @Override
  public Optional<byte[]> tipBlock() {
    Optional<byte[]> live = volatileTip.tipBlock();
    return live.isPresent() ? live : settled.tipBlock();
  }

  @Override
  public OptionalLong lowestHeight() {
    OptionalLong a = settled.lowestHeight();
    OptionalLong b = volatileTip.lowestHeight();
    if (a.isEmpty()) {
      return b;
    }
    if (b.isEmpty()) {
      return a;
    }
    return OptionalLong.of(Math.min(a.getAsLong(), b.getAsLong()));
  }

  @Override
  public OptionalLong heightByHash(byte[] hash) {
    OptionalLong live = volatileTip.heightByHash(hash);
    return live.isPresent() ? live : settled.heightByHash(hash);
  }

  @Override
  public Optional<byte[]> awaitBlockByHeight(long blockNo, long timeoutMillis) {
    Optional<byte[]> settledBlock = settled.blockByHeight(blockNo);
    return settledBlock.isPresent()
        ? settledBlock
        : volatileTip.awaitBlockByHeight(blockNo, timeoutMillis);
  }

  @Override
  public List<byte[]> range(long fromBlockNo, int count) {
    List<byte[]> out = new ArrayList<>();
    for (long n = fromBlockNo; n < fromBlockNo + count; n++) {
      Optional<byte[]> b = blockByHeight(n);
      if (b.isEmpty()) {
        break;
      }
      out.add(b.get());
    }
    return out;
  }
}
