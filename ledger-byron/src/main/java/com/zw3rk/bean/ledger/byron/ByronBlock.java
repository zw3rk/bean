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
    MemorySegment inner = r.readRawItem(); // [header, body, extra]
    if (r.hasRemaining()) {
      throw new IllegalArgumentException("Byron block has trailing bytes after [tag, block]");
    }
    CborReader ir = new CborReader(inner);
    long innerLen = ir.readArrayHeader();
    if (innerLen != 3) {
      throw new IllegalArgumentException(
          "Byron block inner envelope must be a 3-element array [header, body, extra], was "
              + innerLen);
    }
    MemorySegment header = ir.readRawItem();

    // header = [protocolMagic, prevBlock, bodyProof, consensusData, extraData]
    CborReader hr = new CborReader(header);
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
      requireEpochInRange(epoch, "Byron EBB");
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
      requireEpochInRange(epoch, "Byron main block");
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

    // ZD121: the fifth field, extraData, is read (the 5-field array size leaves nothing after
    // it). Upstream reads the main header's as BlockVersions, `enforceSize "BlockVersions" 4`
    // (cardano-ledger 9df9f98c, Byron/Chain/Block/Header.hs:362, :377, :392-395); bean's own
    // ByronObft reads the field too. The boundary header's is skipped as an item.
    // consensusData was read only up to the fields bean needs; step over what follows them.
    int consensusRest = ebb ? 1 : 2; // EBB: difficulty. Main: difficulty, blockSignature.
    for (int i = 0; i < consensusRest; i++) {
      hr.skipValue();
    }
    if (ebb) {
      hr.skipValue();
    } else if (hr.peekMajorType() != 4 || hr.readArrayHeader() != 4) {
      throw new IllegalArgumentException("Byron header extraData must be a 4-element array");
    } else {
      for (int i = 0; i < 4; i++) {
        hr.skipValue(); // protocolVersion, softwareVersion, attributes, extraProof
      }
    }
    return new ByronBlock(
        ebb, protocolMagic, prevHash, epoch, slotInEpoch, issuer, hash(tag, header));
  }

  /**
   * Largest Byron epoch the decoder accepts: one whose flattened slot {@code epoch * slotsPerEpoch
   * + slot} still fits a signed long at the larger network constant (21,600 slots per epoch, the
   * 10k mainnet value is smaller), so {@link #absoluteSlot} cannot overflow. The real chain ends
   * at epoch 207 (ZD30).
   */
  public static final long MAX_EPOCH = Long.MAX_VALUE / 21_600 - 1;

  /**
   * ZD30: refuse an epoch whose flattened slot would overflow, at decode, as a typed decode error
   * (a decode error refuses the block). Upstream wraps the flattened Word64 slot instead; bean's
   * {@code ByronObft} reproduces that wrap, but a wrapped slot orders the chain store
   * meaninglessly, and the unchecked {@code ArithmeticException} of {@link #absoluteSlot} used to
   * wedge a whole parallel batch decode on one hostile announced block.
   */
  private static void requireEpochInRange(long epoch, String what) {
    if (epoch < 0 || epoch > MAX_EPOCH) {
      throw new IllegalArgumentException(
          what + " epoch out of range: " + Long.toUnsignedString(epoch));
    }
  }

  /**
   * {@code Blake2b256(0x82 ‖ tagByte ‖ header)} — the hash a successor's {@code prevBlock} matches.
   */
  private static byte[] hash(long tag, MemorySegment header) {
    byte[] preimage = new byte[Math.toIntExact(2 + header.byteSize())];
    preimage[0] = (byte) 0x82; // CBOR array(2): [tag, header]
    preimage[1] = (byte) tag; // 0x00 (EBB) or 0x01 (main)
    MemorySegment.copy(header, 0, MemorySegment.ofArray(preimage), 2, header.byteSize());
    return Blake2b.hash256(preimage);
  }
}
