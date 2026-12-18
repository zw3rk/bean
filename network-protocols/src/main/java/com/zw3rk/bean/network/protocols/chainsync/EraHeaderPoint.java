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
package com.zw3rk.bean.network.protocols.chainsync;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.era.Era;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * The chain-{@link com.zw3rk.bean.network.protocols.Point Point} inputs extracted from a block
 * header — {@code blockNo}, {@code slot}, {@code prevHash}, and the {@code headerHash} that names
 * the block on the wire. This is what a from-genesis sync needs from each ChainSync header to drive
 * BlockFetch, for <em>every</em> era — unlike {@link BlockHeader}, which fully parses Conway only.
 *
 * <p><b>Segwit eras (Shelley→Conway, arms 2–7) share a common front.</b> Whether TPraos
 * (Shelley/Allegra/Mary/Alonzo) or Praos (Babbage/Conway), the header is {@code [header_body,
 * body_signature]} and {@code header_body} begins with the same three fields — {@code block_number,
 * slot, prev_hash} — and the block's identity hash is {@code Blake2b-256} of the header CBOR. So
 * one decoder covers all five+ segwit eras (verified by chain-linkage: each block's {@code
 * prev_hash} equals the previous block's {@code headerHash}).
 *
 * <p>Byron (arms 0/1) has a different header shape and a tagged hash convention (see {@code
 * ByronBlock}); it is handled separately and is <em>not</em> decoded here.
 *
 * <p><b>Mutability:</b> the {@code byte[]} accessors return the record's internal references — do
 * not mutate them.
 */
public record EraHeaderPoint(
    int eraArm, long blockNo, long slot, byte[] prevHash, byte[] headerHash) {

  private static final byte[] EMPTY_HASH = new byte[0];

  public EraHeaderPoint {
    prevHash = prevHash.clone();
    headerHash = headerHash.clone();
  }

  /**
   * Whether this header has a predecessor (false only for the very first block — nil prev_hash).
   */
  public boolean hasPrev() {
    return prevHash.length > 0;
  }

  /**
   * Decode the chain-point fields from a bare segwit era header — the {@code [header_body,
   * body_signature]} CBOR (already era-resolved, not era-tagged). The point hash is {@code
   * Blake2b-256} of exactly these bytes (the on-chain block identity) — except a Dijkstra header
   * under {@link PraosHeaderCodec.Rules#W49}, which hashes as Blake2b-256 over the original {@code
   * header_body} bytes followed by the raw KES signature (cardano-ledger {@code 40ab7c15}), the
   * same W49 identity {@link BlockHeader#headerHash} and {@code HeaderFacts} apply. Every
   * ChainStore/BlockFetch point for a W49 Dijkstra block flows through here, so the follow links
   * {@code prevHash} to the same identity the header paths use.
   *
   * @param eraArm the cardanoBlock union arm this header came from (Dijkstra is {@code
   *     Era.DIJKSTRA.blockArm()}; the field layout is identical across segwit eras)
   * @throws IllegalArgumentException for a Byron arm (0/1) — Byron headers are not decoded here
   */
  public static EraHeaderPoint fromSegwitHeader(int eraArm, byte[] headerCbor) {
    if (eraArm < 2) {
      throw new IllegalArgumentException(
          "fromSegwitHeader does not handle Byron arm " + eraArm + " (different header/hash)");
    }
    byte[] headerHash = headerHashForArm(eraArm, headerCbor);
    CborReader h = new CborReader(MemorySegment.ofArray(headerCbor));
    h.readArrayHeader(); // header = [header_body, body_signature]
    h.readArrayHeader(); // header_body (TPraos/Praos both start block_number, slot, prev_hash, …)
    long blockNo = h.readUInt(); // 0 block_number
    long slot = h.readUInt(); // 1 slot
    byte[] prevHash = readPrevHash(h); // 2 prev_hash ($hash32 / nil at the chain start)
    return new EraHeaderPoint(eraArm, blockNo, slot, prevHash, headerHash);
  }

  /**
   * The identity hash for a segwit header of cardanoBlock arm {@code eraArm}: whole-header
   * Blake2b-256, except Dijkstra under W49 rules, which re-reads the header with the full codec and
   * hashes the original {@code header_body} bytes with the raw KES signature — exactly {@link
   * BlockHeader#headerHash}. Any other arm, or any rules other than W49, keeps the historical
   * whole-header identity.
   */
  private static byte[] headerHashForArm(int eraArm, byte[] headerCbor) {
    if (PqHeaderCodec.iogHeaders()) {
      // IOG-profile identity (see BlockHeader.headerHash): whole-header Blake2b-256.
      return Blake2b.hash256(headerCbor);
    }
    if (eraArm == Era.DIJKSTRA.blockArm() && PqHeaderCodec.pqHeaders()) {
      // The PQ identity of BlockHeader.headerHash: 12-field body‖signature, 10-field full
      // header (gouroboros' rule) — the classical W49 re-read below refuses PQ-form bytes.
      PqHeaderCodec.Header pq =
          PqHeaderCodec.read(new CborReader(MemorySegment.ofArray(headerCbor)));
      return pq.twelveFields()
          ? PraosHeaderCodec.w49DijkstraHeaderHash(pq.bodyBytes(), pq.kesSignature())
          : Blake2b.hash256(headerCbor);
    }
    if (eraArm == Era.DIJKSTRA.blockArm()
        && PraosHeaderCodec.rules() == PraosHeaderCodec.Rules.W49) {
      PraosHeaderCodec.Header full =
          PraosHeaderCodec.read(
              new CborReader(MemorySegment.ofArray(headerCbor)),
              BlockHeader.DIJKSTRA_ERA,
              PraosHeaderCodec.Rules.W49);
      return PraosHeaderCodec.w49DijkstraHeaderHash(full.bodyBytes(), full.kesSignature());
    }
    return Blake2b.hash256(headerCbor);
  }

  /** prev_hash is a 32-byte hash, or nil for the first block (then an empty array). */
  private static byte[] readPrevHash(CborReader h) {
    if (h.peekMajorType() == 7) {
      h.readNull();
      return EMPTY_HASH;
    }
    return CborSegments.bytes(h.readByteString());
  }

  // ── from a live ChainSync ns8-tagged header ────────────────────────────────

  /**
   * Decode the chain point from the era-tagged header ChainSync delivers in RollForward — every
   * era, Byron and segwit. The wire shape (verified live against a mainnet peer):
   *
   * <ul>
   *   <li><b>Byron</b> (era 0): {@code [0, [[tag, _], #6.24(byronHeader)]]} where {@code tag} is 0
   *       (EBB) or 1 (main); the block point hash is {@code Blake2b256(0x82 ‖ tag ‖ byronHeader)}
   *       (the same hash a successor's {@code prevBlock} carries — see {@code ByronBlock}).
   *   <li><b>segwit</b> (era ≥ 1): {@code [era, #6.24([header_body, body_signature])]} (or the bare
   *       array); decoded by {@link #fromSegwitHeader} — hash = {@code Blake2b256(header)}.
   * </ul>
   *
   * @param byronSlotsPerEpoch the network's Byron epoch length (mainnet 21600), to absolutise the
   *     Byron slot
   */
  public static EraHeaderPoint fromNs8Header(byte[] ns8HeaderBytes, long byronSlotsPerEpoch) {
    CborReader r = new CborReader(MemorySegment.ofArray(ns8HeaderBytes));
    if (r.peekMajorType() == 6) {
      r = new CborReader(r.readCborInCbor()); // optional outer Serialised tag-24
    }
    r.readArrayHeader(); // [era, eraHeader]
    // D-REFTYPE: upstream decodeNS reads the era with decodeWord8 (fails above 255). Checked
    // before narrowing, so 0x1_0000_0006 no longer dispatches as Conway; an unknown small era
    // still yields the skip sentinel.
    int era = new StrictCborReader(r).readSmallTag(255);
    if (era == 0) {
      // Byron eraHeader = [[tag, _], #6.24(byronHeader)]
      r.readArrayHeader(); // [ [tag,_], wrapped ]
      r.readArrayHeader(); // [tag, _]
      // Byron nested-context tag: decodeWord8 with only 0 (EBB) / 1 (main) accepted upstream.
      int tag = new StrictCborReader(r).readSmallTag(1);
      r.skipValue(); // second element (a size/serialised marker — not needed)
      byte[] byronHeader = r.readCborInCbor().toArray(ValueLayout.JAVA_BYTE);
      return fromByronHeader(tag, byronHeader, byronSlotsPerEpoch);
    }
    // segwit: eraHeader is #6.24(header) (Serialised) or the bare [header_body, body_signature].
    // The ns8 header telescope keeps Byron as a single arm 0 (segwit eras 1..7), but the
    // cardanoBlock union arm (what fromSegwitHeader/ChainStore use) splits Byron into EBB=0/main=1
    // (segwit eras 2..8). So map the ns8 header era to the block arm by +1 — Shelley 1→2 … Conway
    // 6→7 — keeping the eraArm stamped here identical to the block path's.
    CborReader h = (r.peekMajorType() == 6) ? new CborReader(r.readCborInCbor()) : r;
    return fromSegwitHeader(era + 1, h.readRawItem().toArray(ValueLayout.JAVA_BYTE));
  }

  /**
   * Decode the point from a bare Byron header (the 5-field {@code [protocolMagic, prevBlock,
   * bodyProof, consensusData, extraData]}), given its {@code tag} (0 EBB / 1 main). The hash is
   * {@code Blake2b256(0x82 ‖ tag ‖ header)}.
   */
  public static EraHeaderPoint fromByronHeader(
      int tag, byte[] byronHeader, long byronSlotsPerEpoch) {
    byte[] hash = byronHash(tag, byronHeader);
    CborReader h = new CborReader(MemorySegment.ofArray(byronHeader));
    h.readArrayHeader(); // 5-field header
    h.skipValue(); // 0 protocolMagic
    byte[] prevHash = CborSegments.bytes(h.readByteString()); // 1 prevBlock
    h.skipValue(); // 2 bodyProof
    h.readArrayHeader(); // 3 consensusData
    long epoch;
    long slotInEpoch;
    long blockNo;
    if (tag == 0) {
      // EBB consensusData = [epoch, difficulty]
      epoch = h.readUInt();
      slotInEpoch = 0;
      blockNo = readDifficulty(h);
    } else {
      // main consensusData = [[epoch, slot], issuerPubkey, difficulty, blocksig]
      h.readArrayHeader(); // [epoch, slot]
      epoch = h.readUInt();
      slotInEpoch = h.readUInt();
      h.skipValue(); // issuerPubkey
      blockNo = readDifficulty(h);
    }
    // AD103: epoch and slot are raw wire u64s; reject negatives (>= 2^63) and overflow as a typed
    // fault instead of wrapping to a negative slot that Point's constructor rejects untyped.
    long slot;
    try {
      if (epoch < 0 || slotInEpoch < 0) {
        throw new ArithmeticException("negative");
      }
      slot = Math.addExact(Math.multiplyExact(epoch, byronSlotsPerEpoch), slotInEpoch);
    } catch (ArithmeticException e) {
      throw new ProtocolException(
          "Byron header epoch/slot out of range: " + epoch + "/" + slotInEpoch);
    }
    return new EraHeaderPoint(0, blockNo, slot, prevHash, hash);
  }

  /** Byron {@code ChainDifficulty} is a one-element array {@code [uint]}. */
  private static long readDifficulty(CborReader h) {
    h.readArrayHeader();
    return h.readUInt();
  }

  /** {@code Blake2b256(0x82 ‖ tagByte ‖ header)} — the Byron block identity hash. */
  private static byte[] byronHash(int tag, byte[] header) {
    byte[] preimage = new byte[2 + header.length];
    preimage[0] = (byte) 0x82; // CBOR array(2): [tag, header]
    preimage[1] = (byte) tag; // 0x00 (EBB) / 0x01 (main)
    System.arraycopy(header, 0, preimage, 2, header.length);
    return Blake2b.hash256(preimage);
  }
}
