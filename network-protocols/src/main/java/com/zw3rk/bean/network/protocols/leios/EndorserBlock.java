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
package com.zw3rk.bean.network.protocols.leios;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

/**
 * An <b>Endorser Block (EB)</b> for Linear Leios (CIP-0164): the secondary block a VRF-elected
 * producer forges alongside its Praos Ranking Block. An EB does <em>not</em> embed transaction
 * bodies — it carries only <b>transaction references</b>: an ordered map {@code tx_hash → tx_size}.
 * The bodies diffuse separately and are pulled by hash over the Leios fetch protocol; the EB is
 * anchored into the ledger only when a later RB embeds a quorum {@link LeiosCertificate} over it.
 *
 * <p>See {@code lode/research/leios/cip-0164.md} §2–3 and {@code lode/plan/leios-implementation.md}
 * (M8.0). The {@link #id()} (Blake2b-256 of the EB's CBOR) is the hash referenced by the RB
 * header's {@code announced_eb} and bound into every {@link LeiosVote}.
 *
 * <p><b>PIN-AT-BUILD (pre-freeze).</b> CIP-0164's CDDL is not frozen: the EB may grow fields beyond
 * {@code transaction_references}, and the map's canonical ordering rule is unsettled (the CIP says
 * "preserving insertion order" yet "deterministic serialization"). This codec preserves insertion
 * order and is exercised only by round-trip tests (encode∘decode = id) until upstream golden
 * vectors exist; re-pin the exact CDDL + ordering and add positive/negative golden tests at the
 * freeze.
 */
public record EndorserBlock(List<TxRef> references) {

  /** Pinned upstream decoded-resource ceiling for one EB. */
  static final int MAX_REFERENCES = LeiosResourceLimits.MAX_TXS_PER_EB;

  /** A single transaction reference: the tx's hash and its serialized byte size. */
  public record TxRef(byte[] txHash, long txSize) {
    public TxRef {
      txHash = txHash.clone();
      if (txSize < 0) {
        throw new IllegalArgumentException("tx size must be non-negative: " + txSize);
      }
    }

    /** WARNING: returns the internal array by reference; do not mutate. */
    @Override
    public byte[] txHash() {
      return txHash;
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof TxRef r
          && r.txSize == txSize
          && java.util.Arrays.equals(r.txHash, txHash);
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(txSize) + java.util.Arrays.hashCode(txHash);
    }
  }

  /** Defensive copy: the references list is snapshotted so the EB is immutable. */
  public EndorserBlock {
    if (references.size() > MAX_REFERENCES) {
      throw new IllegalArgumentException(
          "EB transaction reference limit exceeded: " + references.size() + " > " + MAX_REFERENCES);
    }
    references = List.copyOf(references);
  }

  /** Number of transactions this EB references. */
  public int referenceCount() {
    return references.size();
  }

  /**
   * The total byte size of all referenced transactions (the EB's contribution to {@code S_EB-tx}).
   */
  public long totalTxBytes() {
    long sum = 0;
    for (TxRef r : references) {
      sum += r.txSize();
    }
    return sum;
  }

  /**
   * The EB hash — Blake2b-256 over the EB's canonical CBOR. This is the value the RB header's
   * {@code announced_eb} carries and that every vote/certificate binds to.
   */
  public byte[] id() {
    return Blake2b.hash256(encode());
  }

  /** Encode as a CBOR map {@code { tx_hash => tx_size }}, references in order. */
  public byte[] encode() {
    // PERF-ALLOC-4-2: one 32-byte hash (34 with head) + size head (≤5) per reference, +9 framing.
    CborWriter w = new CborWriter(9 + references.size() * 39);
    encodeTo(w);
    return w.toByteArray();
  }

  /** Stream the {@code { tx_hash => tx_size }} map into {@code w} — no temp array. */
  void encodeTo(CborWriter w) {
    w.writeMapHeader(references.size());
    for (TxRef r : references) {
      w.writeBytes(r.txHash());
      w.writeUInt(r.txSize());
    }
  }

  /** Decode from the CBOR map form produced by {@link #encode()}. */
  public static EndorserBlock decode(byte[] bytes) {
    return decode(new CborReader(MemorySegment.ofArray(bytes)));
  }

  /** Decode from an open reader (so EBs can be parsed inside a larger message). */
  public static EndorserBlock decode(CborReader r) {
    long pairs = r.readMapHeader();
    if (pairs < 0) {
      throw new com.zw3rk.bean.cbor.CborException(
          "indefinite-length EB transaction_references map is not supported");
    }
    // #6365 (W51A): upstream's DijkstraEbReferencesRaw decoder refuses more than maxBound ::
    // Word16 references with its own message; bean's decoded-resource ceiling below stays in
    // force for counts under it. The generation switch rides TxPartGrammar (cbor): this module
    // sits below the one that owns the generation enum, exactly like the #6326 switch.
    if (pairs > com.zw3rk.bean.cbor.TxPartGrammar.MAX_TXS_PER_BLOCK
        && com.zw3rk.bean.cbor.TxPartGrammar.word16TxCapArmed()) {
      throw new com.zw3rk.bean.cbor.CborException(
          "Number of transactions "
              + pairs
              + " exceeded "
              + com.zw3rk.bean.cbor.TxPartGrammar.MAX_TXS_PER_BLOCK);
    }
    if (pairs > MAX_REFERENCES) {
      throw new com.zw3rk.bean.cbor.CborException(
          "EB transaction reference limit exceeded: " + pairs + " > " + MAX_REFERENCES);
    }
    List<TxRef> refs = new ArrayList<>((int) pairs);
    for (long i = 0; i < pairs; i++) {
      byte[] hash = CborSegments.bytes(r.readByteString());
      if (hash.length != 32) {
        throw new com.zw3rk.bean.cbor.CborException(
            "EB transaction id must be exactly 32 bytes, got " + hash.length);
      }
      long size = r.readUInt();
      refs.add(new TxRef(hash, size));
    }
    return new EndorserBlock(refs);
  }

  /**
   * NET14-1: decode rejecting an empty {@code transaction_references} map. Upstream {@code
   * decodeLeiosEb} rejects {@code n < 1}; an EndorserBlock with zero references is not a valid
   * block. The lenient {@link #decode} stays as-is: {@code LeiosCodecTest
   * .emptyEndorserBlockRoundTrips} pins its encode∘decode round-trip, so the wire-ingress
   * validation lives here, in this strict entry point.
   */
  public static EndorserBlock decodeNonEmpty(byte[] bytes) {
    return decodeNonEmpty(new CborReader(MemorySegment.ofArray(bytes)));
  }

  /**
   * NET14-1: decode from an open reader (so EBs can be parsed inside a larger message), rejecting
   * an empty {@code transaction_references} map with {@link
   * com.zw3rk.bean.cbor.CborException}.
   */
  public static EndorserBlock decodeNonEmpty(CborReader r) {
    EndorserBlock eb = decode(r);
    if (eb.references().isEmpty()) {
      throw new com.zw3rk.bean.cbor.CborException(
          "EB transaction_references must be non-empty (upstream decodeLeiosEb rejects n < 1)");
    }
    return eb;
  }
}
