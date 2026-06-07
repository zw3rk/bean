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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * A minimal view of a fetched block: its era and header. For M1 (talk &amp;
 * follow) we decode only the header — enough to confirm we fetched the block we
 * asked for. Full body decode + body-hash validation is M2.
 *
 * <p>Note the era index here is the {@code cardanoBlock} union arm, where
 * shelley=2 … <b>conway=7</b> — distinct from the header's ns8 numbering
 * (conway=6), because the block union leaves Byron untagged.
 */
public record BlockView(int eraIndex, BlockHeader header, byte[] raw) {

  /** Conway's arm in the cardanoBlock union (block-fetch/block.cddl). */
  public static final int CONWAY_BLOCK = 7;

  public boolean isConway() {
    return eraIndex == CONWAY_BLOCK;
  }

  /** Decode the era + header from era-tagged block bytes ({@code [eraIdx, block]}). */
  public static BlockView decode(byte[] blockBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(blockBytes));
    if (r.peekMajorType() == 6) { // optional tag-24 wrapper (Serialised form)
      r = new CborReader(r.readCborInCbor());
    }
    r.readArrayHeader(); // cardanoBlock = [eraIdx, eraBlock]
    int era = (int) r.readUInt();
    if (era != CONWAY_BLOCK) {
      return new BlockView(era, null, blockBytes);
    }
    r.readArrayHeader(); // conway.block = [header, tx_bodies, tx_wits, aux, invalid]
    byte[] headerBytes = r.readRawItem().toArray(ValueLayout.JAVA_BYTE); // header (raw Conway)
    return new BlockView(era, BlockHeader.decodeConway(headerBytes), blockBytes);
  }
}
