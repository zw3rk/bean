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
package com.zw3rk.bean.ledger.byron;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.crypto.Blake2b;
import java.lang.foreign.MemorySegment;
import java.util.Optional;

/**
 * A decoded Byron block header (genesis-sync M8.5) — the era before Shelley, with OBFT consensus
 * and a wholly different (non-segwit) CBOR shape. mainnet's first ~208 epochs are Byron, so a
 * from-genesis mainnet sync must read these. Verified against the Byron CDDL (cardano-ledger {@code
 * eras/byron/cddl-spec/byron.cddl}) and real preprod Byron blocks.
 *
 * <pre>
 *   block      = [0, ebblock] / [1, mainblock]            ; on-disk: [tag, block]
 *   mainblock  = [header, body, extra]
 *   blockhead  = [protocolMagic, prevBlock(32), bodyProof, consensusData, extraData]
 *   blockcons  = [[epoch, slot], issuerPubkey, difficulty, blocksig]   ; main consensus
 *   ebbhead    = [protocolMagic, prevBlock(32), bodyProof(hash), [epoch, difficulty], extraData]
 * </pre>
 *
 * <p><b>Block hash</b> (chain linkage — a block's {@code prevBlock} is the previous block's hash):
 * {@code Blake2b256(CBOR [tag, header])} — i.e. {@code Blake2b256(0x82 ‖ tagByte ‖ headerBytes)},
 * the header re-wrapped with its EBB/main tag. Cracked + confirmed against the real preprod chain
 * (each block's {@code prevBlock} equals this hash of its predecessor, across EBB→main).
 *
 * <p>This is decode + hash only — the OBFT leadership check (the slot's genesis delegate signed it)
 * and the Byron UTxO/ledger rules are the next M8.5 steps. {@code byte[]} accessors return internal
 * references; treat as read-only.
 */
public record ByronBlock(
    boolean ebb,
    long protocolMagic,
    byte[] prevHash,
    long epoch,
    long slotInEpoch,
    Optional<byte[]> issuerPubkey,
    byte[] hash) {

  /** The absolute slot of this block, given the network's Byron slots-per-epoch (10k; 21600). */
  public long absoluteSlot(long byronSlotsPerEpoch) {
    if (byronSlotsPerEpoch <= 0) {
      throw new IllegalArgumentException(
          "byronSlotsPerEpoch must be positive, was " + byronSlotsPerEpoch);
    }
    if (epoch < 0) {
      throw new IllegalArgumentException(
          "Byron epoch must be non-negative, was " + Long.toUnsignedString(epoch));
    }
    if (!ebb && slotInEpoch < 0) {
      throw new IllegalArgumentException(
          "Byron slotInEpoch must be non-negative, was " + Long.toUnsignedString(slotInEpoch));
    }
    return Math.addExact(Math.multiplyExact(epoch, byronSlotsPerEpoch), ebb ? 0L : slotInEpoch);
  }

  /**
   * Decode the header of a Byron block from its on-disk {@code [tag, block]} bytes (the verbatim
   * item an {@code ImmutableDb} chunk yields). Reads only what consensus/linkage needs — the era
   * tag, protocol magic, prev-hash, epoch/slot, the main block's issuer public key — and computes
   * the block hash; the body (txs, SSC, delegation) is not decoded here.
   *
   * @throws IllegalArgumentException if the bytes are not a Byron {@code [0|1, [header, …]]} block
   */
  public static ByronBlock decode(byte[] block) {
    CborReader r = new CborReader(MemorySegment.ofArray(block));
    if (r.readArrayHeader() != 2) {
      throw new IllegalArgumentException("Byron block is [tag, block]");
    }
    long tag = r.readUInt();
    boolean ebb = tag == 0;
    if (tag != 0 && tag != 1) {
      throw new IllegalArgumentException("Byron block tag must be 0 (EBB) or 1 (main), was " + tag);
    }
    byte[] inner = CborSegments.bytes(r.readRawItem()); // [header, body, extra]
    if (r.hasRemaining()) {
      throw new IllegalArgumentException("Byron block has trailing bytes after [tag, block]");
    }
    CborReader ir = new CborReader(MemorySegment.ofArray(inner));
    long innerLen = ir.readArrayHeader();
    if (innerLen != 3) {
      throw new IllegalArgumentException(
          "Byron block inner envelope must be a 3-element array [header, body, extra], was "
              + innerLen);
    }
    byte[] header = CborSegments.bytes(ir.readRawItem());

    // header = [protocolMagic, prevBlock, bodyProof, consensusData, extraData]
    CborReader hr = new CborReader(MemorySegment.ofArray(header));
    if (hr.readArrayHeader() != 5) {
      throw new IllegalArgumentException("Byron header is a 5-field array");
    }
    long protocolMagic = hr.readUInt();
    byte[] prevHash = CborSegments.bytes(hr.readByteString());
    if (prevHash.length != 32) {
      throw new IllegalArgumentException("Byron prevHash must be 32 bytes, was " + prevHash.length);
    }
    hr.skipValue(); // bodyProof (main: [txProof, sscProof, dlgProof, updProof]; EBB: a hash)

    long epoch;
    long slotInEpoch;
    Optional<byte[]> issuer;
    if (ebb) {
      // consensusData = [epoch, difficulty]
      if (hr.readArrayHeader() != 2) {
        throw new IllegalArgumentException("Byron EBB consensusData is a 2-field array");
      }
      epoch = hr.readUInt();
      if (epoch < 0) {
        throw new IllegalArgumentException(
            "Byron EBB epoch out of range: " + Long.toUnsignedString(epoch));
      }
      slotInEpoch = -1;
      issuer = Optional.empty();
    } else {
      // consensusData = [[epoch, slot], issuerPubkey, difficulty, blocksig]
      if (hr.readArrayHeader() != 4) {
        throw new IllegalArgumentException("Byron main consensusData is a 4-field array");
      }
      if (hr.readArrayHeader() != 2) { // slotid = [epoch, slot]
        throw new IllegalArgumentException("Byron slotid is a 2-field array [epoch, slot]");
      }
      epoch = hr.readUInt();
      if (epoch < 0) {
        throw new IllegalArgumentException(
            "Byron main block epoch out of range: " + Long.toUnsignedString(epoch));
      }
      slotInEpoch = hr.readUInt();
      if (slotInEpoch < 0) {
        throw new IllegalArgumentException(
            "Byron main block slotInEpoch out of range: " + Long.toUnsignedString(slotInEpoch));
      }
      byte[] issuerBytes = CborSegments.bytes(hr.readByteString());
      if (issuerBytes.length != 64) {
        throw new IllegalArgumentException(
            "Byron main block issuerPubkey must be 64 bytes, was " + issuerBytes.length);
      }
      issuer = Optional.of(issuerBytes);
    }

    return new ByronBlock(
        ebb, protocolMagic, prevHash, epoch, slotInEpoch, issuer, hash(tag, header));
  }

  /**
   * {@code Blake2b256(0x82 ‖ tagByte ‖ header)} — the hash a successor's {@code prevBlock} matches.
   */
  private static byte[] hash(long tag, byte[] header) {
    byte[] preimage = new byte[2 + header.length];
    preimage[0] = (byte) 0x82; // CBOR array(2): [tag, header]
    preimage[1] = (byte) tag; // 0x00 (EBB) or 0x01 (main)
    System.arraycopy(header, 0, preimage, 2, header.length);
    return Blake2b.hash256(preimage);
  }
}
