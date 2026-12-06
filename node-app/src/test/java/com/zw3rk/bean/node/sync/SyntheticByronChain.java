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
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.byron.ByronBlock;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;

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
        .writeEncoded(mainBodyProof(0)) // body proof of the body below (AD75: the store checks it)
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
   * The body proof {@code [txProof, sscProof, dlgProof, updProof]} of {@link #main}'s body, whose
   * update payload is the unsigned integer {@code updPayload} (the body is {@code [[], 0, 0,
   * updPayload]}): no transactions, so the Merkle root is the empty tree's {@code H("")} and the
   * witnesses hash is {@code H(0x9f ‖ 0xff)}; the delegation and update proofs hash the payloads'
   * raw bytes (cardano-ledger Byron {@code validateHeaderMatchesBody}).
   */
  static byte[] mainBodyProof(long updPayload) {
    byte[] zero = new CborWriter().writeUInt(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeArrayHeader(3)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.crypto.Blake2b.hash256(new byte[0]))
        .writeBytes(com.zw3rk.bean.crypto.Blake2b.hash256(new byte[] {(byte) 0x9f, (byte) 0xff}))
        .writeBytes(SyntheticConwayChain.filled(32, 0x0B)) // ssc proof: never compared
        .writeBytes(com.zw3rk.bean.crypto.Blake2b.hash256(zero))
        .writeBytes(
            com.zw3rk.bean.crypto.Blake2b.hash256(new CborWriter().writeUInt(updPayload).toByteArray()))
        .toByteArray();
  }

  /**
   * {@code mainBlock} (a Byron main block {@code [1, [header, body, extra]]}) with its header's
   * body proof recomputed from its own body, as the chain store checks it (AD75): for a hand-built
   * block whose body carries real payloads. Everything else, the body included, is kept verbatim.
   */
  static byte[] rebindBody(byte[] mainBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(mainBlock));
    r.readArrayHeader();
    long tag = r.readUInt();
    CborReader ir = new CborReader(r.readRawItem());
    ir.readArrayHeader();
    CborReader hr = new CborReader(ir.readRawItem());
    byte[] body = ir.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    byte[] extra = ir.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    hr.readArrayHeader();
    byte[] magic = hr.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    byte[] prev = hr.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    hr.skipValue(); // the old body proof
    byte[] consensus = hr.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    byte[] headerExtra = hr.readRawItem().toArray(ValueLayout.JAVA_BYTE);

    CborReader br = new CborReader(MemorySegment.ofArray(body));
    br.readArrayHeader();
    CborReader xr = new CborReader(br.readRawItem());
    br.skipValue(); // ssc
    byte[] dlg = br.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    byte[] upd = br.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    long n = xr.readArrayHeader();
    List<MemorySegment> txs = new ArrayList<>();
    ByteArrayOutputStream witnesses = new ByteArrayOutputStream();
    witnesses.write(0x9f);
    for (long k = 0; k < n; k++) {
      xr.readArrayHeader();
      txs.add(xr.readRawItem());
      witnesses.writeBytes(xr.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    }
    witnesses.write(0xff);
    byte[] proof =
        new CborWriter()
            .writeArrayHeader(4)
            .writeArrayHeader(3)
            .writeUInt(n)
            .writeBytes(ByronBodyProof.merkleRoot(txs))
            .writeBytes(Blake2b.hash256(witnesses.toByteArray()))
            .writeBytes(SyntheticConwayChain.filled(32, 0x0B)) // ssc proof: never compared
            .writeBytes(Blake2b.hash256(dlg))
            .writeBytes(Blake2b.hash256(upd))
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(tag)
        .writeArrayHeader(3)
        .writeArrayHeader(5)
        .writeEncoded(magic)
        .writeEncoded(prev)
        .writeEncoded(proof)
        .writeEncoded(consensus)
        .writeEncoded(headerExtra)
        .writeEncoded(body)
        .writeEncoded(extra)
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
