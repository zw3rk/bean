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
package com.zw3rk.bean.consensus;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.era.Era;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * A Shelley-based block split into its header + segregated-witness body segments — for the
 * genesis-replay path (M8.1–M8.4). On the wire / on disk a block is the HFC union arm {@code
 * [blockArm, eraBlock]} where {@code eraBlock = [header, segment₀, segment₁, …]}: Alonzo→Conway
 * have <b>four</b> segments (tx_bodies, tx_witness_sets, auxiliary_data_set, invalid_transactions);
 * Shelley/Allegra/Mary have <b>three</b> (no invalid_transactions).
 *
 * <p>The {@code block_body_hash} the header commits to is, for all these eras, {@code Blake2b256(
 * H(segment₀) ‖ H(segment₁) ‖ … )} — each segment hashed, concatenated, hashed again ({@code
 * hashAlonzoTxSeq}/{@code hashShelleyTxSeq}). This class preserves the raw bytes and recomputes
 * that hash so a verifier can check it equals the header's declared body hash.
 *
 * <p>Verified for Alonzo (4 segments) against a real Preview block; the 3-segment Shelley-family
 * shape is the same construction but is re-checked against real Shelley data when available (no
 * local Shelley blocks today — the network-protocols {@code BlockView} does the equivalent for
 * Conway).
 *
 * <p>{@code byte[]} accessors return internal references — treat as read-only.
 */
public record SegwitBlock(int blockArm, byte[] header, List<byte[]> segments) {

  public SegwitBlock {
    header = header.clone();
    segments = segments.stream().map(byte[]::clone).toList();
  }

  /**
   * The era of this block via the registry, by its {@code blockArm} (Alonzo=5, Babbage=6,
   * Conway=7…).
   */
  public Optional<Era> era() {
    return Era.forBlockArm(blockArm);
  }

  /**
   * A defensive copy of the verbatim header bytes (decode with {@link TPraosHeader#decode}, etc.).
   */
  public byte[] header() {
    return header.clone();
  }

  /**
   * The verbatim transaction bodies of segment 0, each ending where the node's decoder for this
   * block's era ends it (WS75, TxPartGrammar) — not at structural item boundaries.
   */
  public List<byte[]> transactionBodies() {
    return TxPartGrammar.items(
        segments.get(0), TxPartGrammar.Part.BODY, TxPartGrammar.decoderVersionOfBlockArm(blockArm));
  }

  /**
   * Recompute {@code block_body_hash} = {@code Blake2b256( ‖ Blake2b256(segmentᵢ) )} over the body
   * segments in order — the value the header commits to.
   */
  public byte[] computedBodyHash() {
    byte[] concat = new byte[segments.size() * 32];
    int offset = 0;
    for (byte[] segment : segments) {
      System.arraycopy(Blake2b.hash256(segment), 0, concat, offset, 32);
      offset += 32;
    }
    return Blake2b.hash256(concat);
  }

  /**
   * Decode an era-tagged block {@code [blockArm, [header, segment…]]} into its header + raw body
   * segments.
   *
   * @throws IllegalArgumentException if the bytes are not a {@code [blockArm, [header, …]]} block
   */
  public static SegwitBlock decode(byte[] block) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(block));
      if (r.readArrayHeader() != 2) {
        throw new IllegalArgumentException("block is [blockArm, eraBlock]");
      }
      int blockArm = Math.toIntExact(r.readUInt());
      long elements = r.readArrayHeader(); // [header, segment₀, …]
      if (elements < 1) {
        throw new IllegalArgumentException("eraBlock must start with a header");
      }
      byte[] header = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
      List<byte[]> segments = new ArrayList<>();
      boolean segregated = elements != 2;
      for (long i = 1; i < elements; i++) {
        // WS75: a segment ends where the node's decoder ends it (TxPartGrammar), which is not a
        // structural item boundary once a transaction part holds a header-first record.
        long start = r.position();
        if (segregated) {
          TxPartGrammar.skipBodySegment(
              r, (int) Math.min(i - 1, 3), TxPartGrammar.decoderVersionOfBlockArm(blockArm));
        } else {
          r.skipValue();
        }
        segments.add(r.copyBytes(start, r.position()));
      }
      return new SegwitBlock(blockArm, header, segments);
    } catch (IllegalArgumentException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("malformed era block", e);
    }
  }
}
