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
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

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
 * <p>{@link #header()} returns a defensive clone, while the {@code byte[]} elements inside {@link
 * #segments()} are internal references the caller must treat as read-only.
 */
public record SegwitBlock(int blockArm, byte[] header, List<byte[]> segments) {

  private static final System.Logger LOG = System.getLogger(SegwitBlock.class.getName());

  /** System property: enforce the grammar segment count for indefinite arm 2-7 blocks (ZD115). */
  public static final String GRAMMAR_COUNT_PROPERTY = "cardano.bean.segwit.indefinite.grammar";

  private static final RateLimitedLog DISAGREEMENT_LOG = new RateLimitedLog(10_000_000_000L);

  private static final AtomicLong GRAMMAR_DISAGREEMENTS = new AtomicLong();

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
      long elements = r.readArrayHeader(); // [header, segment₀, …]; -1 when indefinite
      // The record arity is the era's, as upstream decodeListLikeT: an indefinite array reads
      // exactly the record's items and then REQUIRES the break (cardano-ledger a8202cd7f3
      // Binary/Decoding/Decoder.hs:690-699). Era arities (record items, header included): Shelley
      // eras/shelley/impl/src/Cardano/Ledger/Shelley/Block.hs:42, Allegra Allegra/BlockBody.hs:58
      // and
      // Mary Mary/BlockBody.hs:58 const 4; Alonzo Alonzo/Block.hs:42, Babbage
      // Babbage/BlockBody.hs:52
      // and Conway Conway/BlockBody.hs:52 const 5; Dijkstra (Leios pin d93c6546)
      // Dijkstra/Block.hs:39
      // const 2.
      boolean indefinite = elements < 0;
      if (!indefinite) {
        // A definite-length era block states its record arity up front, so it must be the
        // era's: Byron (arms 0-1) has no such record, and neither does any unknown arm.
        if (blockArm < 2 || blockArm > 8) {
          throw new IllegalArgumentException("no block record arity for block arm " + blockArm);
        }
        long segmentCount = elements - 1;
        boolean valid =
            switch (blockArm) {
              case 2, 3, 4 -> segmentCount == 3; // Shelley, Allegra, Mary: const 4
              case 5, 6 -> segmentCount == 4; // Alonzo, Babbage: const 5
              // Conway: const 5, or 7 with Leios/Peras certificate slots
              case 7 -> segmentCount == 4 || segmentCount == 6;
              // Dijkstra (arm 8): const 2 non-segregated, or 5/7 segregated ranking
              default -> segmentCount == 1 || segmentCount == 4 || segmentCount == 6;
            };
        if (!valid) {
          throw new IllegalArgumentException(
              "era block arm "
                  + blockArm
                  + " with "
                  + segmentCount
                  + " segments has no record arity");
        }
      }
      byte[] header = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
      List<byte[]> segments = new ArrayList<>();
      long segmentCount =
          indefinite ? countIndefiniteSegments(block, blockArm, r.position()) : elements - 1;
      boolean segregated = indefinite ? segmentCount != 1 : elements != 2;
      for (long i = 0; i < segmentCount; i++) {
        // WS75: a segment ends where the node's decoder ends it (TxPartGrammar), which is not a
        // structural item boundary once a transaction part holds a header-first record.
        long start = r.position();
        if (segregated) {
          TxPartGrammar.skipBodySegment(
              r, (int) Math.min(i, 3), TxPartGrammar.decoderVersionOfBlockArm(blockArm));
        } else {
          r.skipValue();
        }
        segments.add(r.copyBytes(start, r.position()));
      }
      if (indefinite && !r.tryReadBreak()) {
        throw new IllegalArgumentException("excess terms in indefinite-length era block");
      }
      if (r.hasRemaining()) {
        throw new IllegalArgumentException("trailing bytes after era block");
      }
      return new SegwitBlock(blockArm, header, segments);
    } catch (IllegalArgumentException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("malformed era block", e);
    }
  }

  /**
   * Body-segment count of an indefinite-length era block: counted to the break on a throwaway probe
   * over the same bytes, then checked against the same admitted arities as the definite table (arms
   * 2-4: exactly 3; arms 5-6: exactly 4; arm 7: 4 or 6 with Leios/Peras certificate slots; arm 8:
   * 1, 4 or 6). The real read below consumes the same items the probe counted. Byron arms (0-1)
   * have no record arity either way.
   */
  private static int countIndefiniteSegments(byte[] block, int blockArm, long start) {
    if (blockArm < 2 || blockArm > 8) {
      throw new IllegalArgumentException("no block record arity for block arm " + blockArm);
    }
    // ZD115: arms 2-7 decode below version 12, where a transaction part may hold a header-first
    // record whose fields sit outside its array frame; only the grammar walk (the one the real
    // read below uses) counts those segments as the node's decoder does. From version 12 (arm 8)
    // the records are self-framed and the structural count is exact. Count-first: the grammar
    // count is enforced only behind the switch; otherwise a structural/grammar disagreement is
    // counted and logged and the structural verdict stands.
    int count;
    if (blockArm <= 7 && Boolean.getBoolean(GRAMMAR_COUNT_PROPERTY)) {
      count = probeCount(block, blockArm, start, true);
    } else {
      Integer structural = null;
      IllegalArgumentException structuralFailure = null;
      try {
        structural = probeCount(block, blockArm, start, false);
      } catch (IllegalArgumentException e) {
        structuralFailure = e;
      }
      if (blockArm <= 7) {
        observeDisagreement(block, blockArm, start, structural);
      }
      if (structuralFailure != null) {
        throw structuralFailure;
      }
      count = structural;
    }
    boolean valid =
        switch (blockArm) {
          case 2, 3, 4 -> count == 3;
          case 5, 6 -> count == 4;
          case 7 -> count == 4 || count == 6;
          default -> count == 1 || count == 4 || count == 6;
        };
    if (!valid) {
      throw new IllegalArgumentException(
          "era block arm " + blockArm + " with " + count + " segments has no record arity");
    }
    return count;
  }

  /** Count items to the break on a throwaway probe: by grammar segment, or structurally. */
  private static int probeCount(byte[] block, int blockArm, long start, boolean grammar) {
    CborReader probe = new CborReader(MemorySegment.ofArray(block), start, block.length);
    int version = TxPartGrammar.decoderVersionOfBlockArm(blockArm);
    int count = 0;
    while (!probe.tryReadBreak()) {
      if (grammar) {
        TxPartGrammar.skipBodySegment(probe, Math.min(count, 3), version);
      } else {
        probe.skipValue();
      }
      count++;
      if (count > 6) {
        throw new IllegalArgumentException("excess terms in indefinite-length era block");
      }
    }
    return count;
  }

  private static void observeDisagreement(
      byte[] block, int blockArm, long start, Integer structural) {
    Integer grammar;
    try {
      grammar = probeCount(block, blockArm, start, true);
    } catch (RuntimeException e) {
      grammar = null;
    }
    final Integer grammarCount = grammar;
    if (!Objects.equals(grammarCount, structural)) {
      long n = GRAMMAR_DISAGREEMENTS.incrementAndGet();
      DISAGREEMENT_LOG.warn(
          LOG,
          suppressed ->
              "segwit-block: indefinite segment count differs (structural="
                  + structural
                  + ", grammar="
                  + grammarCount
                  + ", arm="
                  + blockArm
                  + ", total="
                  + n
                  + ", +"
                  + suppressed
                  + " suppressed); -D"
                  + GRAMMAR_COUNT_PROPERTY
                  + "=true enforces the grammar count");
    }
  }

  /** Count of indefinite era blocks whose structural and grammar segment counts disagreed. */
  public static long grammarDisagreementCount() {
    return GRAMMAR_DISAGREEMENTS.get();
  }
}
