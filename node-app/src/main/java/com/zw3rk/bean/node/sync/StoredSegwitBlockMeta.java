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
package com.zw3rk.bean.node.sync;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ChainDb;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * One settled block's chain metadata: network block number, slot, hashes, and the <b>ns8
 * era-tagged</b> header ({@code [telescopeIndex, #6.24(header)]}) stored in the {@link ChainDb}.
 */
record StoredSegwitBlockMeta(
    long blockNo, long slot, byte[] hash, byte[] prevHash, byte[] ns8Header) {

  /**
   * Extract (blockNo, slot, hash, prevHash, ns8Header) from an era-tagged <b>segwit</b> block. The
   * snapshot-residue is post-Conway (arm ≥ 2) by construction — a Byron block cannot appear after a
   * Conway snapshot — so a pre-segwit arm is a hard error rather than a silent skip.
   *
   * <p>The header is re-wrapped into the ns8 form the live follower stores ({@code
   * MultiPeerFollower.ns8Wrap}) rather than the bare {@code eraBlock[0]} Praos header, so every
   * ChainDb reader — the ChainSync re-serve, {@code chainDbTipView}, and the settled-nonce /
   * multi-peer #78 checkpoint folds — can {@link
   * com.zw3rk.bean.network.protocols.chainsync.BlockHeader#decode} it uniformly (a bare header
   * throws on the era {@code readUInt}). The {@code cardanoBlock} arm (Conway 7) is one above the
   * ns8 telescope index (Conway 6), so it is converted via {@link Era#forBlockArm}.
   */
  static StoredSegwitBlockMeta decode(byte[] eraTaggedBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(eraTaggedBlock));
    r.readArrayHeader(); // [arm, eraBlock]
    long rawArm = r.readUInt();
    if (rawArm < 0 || rawArm > 8) {
      throw new ProtocolException(
          "unexpected cardanoBlock era arm "
              + Long.toUnsignedString(rawArm)
              + " in a Conway-snapshot residue (arms run 0–8, Dijkstra)");
    }
    int arm = (int) rawArm;
    if (arm < 2) {
      throw new ProtocolException(
          "unexpected pre-segwit (Byron) block arm " + arm + " in a Conway-snapshot residue");
    }
    r.readArrayHeader(); // eraBlock = [header, bodies, witnessSets, aux, invalid?]
    byte[] bareHeader = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    EraHeaderPoint p = EraHeaderPoint.fromSegwitHeader(arm, bareHeader);
    int telescopeIndex = Era.forBlockArm(arm).map(Era::telescopeIndex).orElse(arm);
    byte[] ns8Header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(telescopeIndex)
            .writeCborInCbor(bareHeader)
            .toByteArray();
    return new StoredSegwitBlockMeta(
        p.blockNo(), p.slot(), p.headerHash(), p.prevHash(), ns8Header);
  }
}
