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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.byron.ByronBlock;

/**
 * Test-only builder for hand-built <b>Byron</b> blocks in their on-disk {@code [tag, block]} form:
 * an epoch boundary block (tag 0) and a main block (tag 1) with no transactions. Only the fields
 * the chain store reads are meaningful (protocol magic, previous hash, epoch, slot); proofs,
 * signatures and payloads are placeholders, as the store does not check them.
 */
final class SyntheticByronChain {

  static final long MAGIC = 764824073L;

  private SyntheticByronChain() {}

  /**
   * An epoch boundary block of {@code epoch}: {@code [0, [[magic, prev, bodyProof, [epoch,
   * [difficulty]], [attributes]], body, extra]]}.
   */
  static byte[] boundary(long epoch, byte[] prevHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(3)
        .writeArrayHeader(5) // header
        .writeUInt(MAGIC)
        .writeBytes(prevHash)
        .writeBytes(SyntheticConwayChain.filled(32, 0x0B)) // body proof
        .writeArrayHeader(2)
        .writeUInt(epoch)
        .writeArrayHeader(1)
        .writeUInt(0) // difficulty
        .writeArrayHeader(1)
        .writeMapHeader(0) // extra header data
        .writeArrayHeader(0) // body: the stakeholder list
        .writeArrayHeader(1)
        .writeMapHeader(0) // extra
        .toByteArray();
  }

  /**
   * A main block at {@code slotInEpoch} of {@code epoch}, carrying no transaction: {@code [1,
   * [[magic, prev, bodyProof, [[epoch, slot], issuer, [difficulty], signature], extra], [txs, ssc,
   * dlg, upd], extra]]}.
   */
  static byte[] main(long epoch, long slotInEpoch, byte[] prevHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(3)
        .writeArrayHeader(5) // header
        .writeUInt(MAGIC)
        .writeBytes(prevHash)
        .writeBytes(SyntheticConwayChain.filled(32, 0x0B)) // body proof
        .writeArrayHeader(4) // consensus data
        .writeArrayHeader(2)
        .writeUInt(epoch)
        .writeUInt(slotInEpoch)
        .writeBytes(SyntheticConwayChain.filled(64, 0x0C)) // issuer public key
        .writeArrayHeader(1)
        .writeUInt(1) // difficulty
        .writeBytes(SyntheticConwayChain.filled(64, 0x0D)) // signature
        .writeEncoded(mainExtraData()) // extra header data: BlockVersions (ZD121)
        .writeArrayHeader(4) // body
        .writeArrayHeader(0) // no transactions
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeMapHeader(0) // extra
        .toByteArray();
  }

  /**
   * A main header's extraData as upstream's {@code decCBORBlockVersions} reads it ({@code
   * enforceSize "BlockVersions" 4}): {@code [protocolVersion, softwareVersion, attributes,
   * extraProof]}.
   */
  static byte[] mainExtraData() {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeArrayHeader(3)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0) // protocol version
        .writeArrayHeader(2)
        .writeText("x")
        .writeUInt(0) // software version
        .writeMapHeader(0) // attributes
        .writeBytes(SyntheticConwayChain.filled(32, 0x0E)) // extra proof
        .toByteArray();
  }

  /** The hash a successor's previous-hash field must carry. */
  static byte[] hashOf(byte[] block) {
    return ByronBlock.decode(block).hash();
  }
}
