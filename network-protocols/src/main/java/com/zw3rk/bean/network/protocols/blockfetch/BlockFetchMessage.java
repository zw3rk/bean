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
package com.zw3rk.bean.network.protocols.blockfetch;

/**
 * Messages a BlockFetch server sends us. Tags match block-fetch.cddl:
 * startBatch=2, noBlocks=3, block=4, batchDone=5.
 */
public sealed interface BlockFetchMessage
    permits BlockFetchMessage.StartBatch,
        BlockFetchMessage.NoBlocks,
        BlockFetchMessage.Block,
        BlockFetchMessage.BatchDone {

  /** A batch of blocks follows. */
  record StartBatch() implements BlockFetchMessage {}

  /** The requested range holds no blocks. */
  record NoBlocks() implements BlockFetchMessage {}

  /** One block of the batch; {@code raw} is the era-tagged block bytes. */
  record Block(byte[] raw) implements BlockFetchMessage {
    public Block {
      raw = raw.clone();
    }
  }

  /** The batch is complete. */
  record BatchDone() implements BlockFetchMessage {}
}
