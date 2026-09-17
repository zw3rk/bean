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

import com.zw3rk.bean.cbor.CborSegments;
import java.util.Arrays;
import java.util.Optional;

/**
 * The Leios fields a Ranking Block header carries (CIP-0164): {@code announced_eb} (the hash of the
 * EB this RB's producer forged), {@code announced_eb_size} (a {@code uint32} — the EB's byte size,
 * so a peer can pre-size its fetch buffers), and {@code certified_eb} (a single bit: does this RB
 * carry a certificate for the EB announced by an earlier RB?).
 *
 * <p>When {@code announcedEb} is empty the producer forged no EB this slot, and the size is
 * meaningless (held at 0). See {@code lode/research/leios/cip-0164.md} §3.
 *
 * <p><b>PIN-AT-BUILD (pre-freeze).</b> These fields' placement inside the Dijkstra {@code
 * header_body} (and how they compose with Peras/CIP-176) is not frozen — this is a standalone value
 * type for M8.0; wiring it into the Dijkstra header codec is M8.1 and gated on the CDDL freeze.
 */
public record LeiosRbFields(
    Optional<byte[]> announcedEb, long announcedEbSize, boolean certifiedEb) {

  /** Maximum value of {@code announced_eb_size} — it is a 4-byte unsigned integer. */
  public static final long MAX_EB_SIZE = 0xFFFF_FFFFL;

  private static final LeiosRbFields NONE = new LeiosRbFields(Optional.empty(), 0L, false);

  public LeiosRbFields {
    announcedEb = announcedEb.map(byte[]::clone);
    if (announcedEb.isEmpty() && announcedEbSize != 0) {
      throw new IllegalArgumentException("announced_eb_size set without an announced_eb");
    }
    if (announcedEbSize < 0 || announcedEbSize > MAX_EB_SIZE) {
      throw new IllegalArgumentException(
          "announced_eb_size out of uint32 range: " + announcedEbSize);
    }
  }

  /** No Leios fields — a pre-Leios RB, or a Leios RB that announced no EB and certifies none. */
  public static LeiosRbFields none() {
    return NONE;
  }

  /** An RB that announces an EB of the given hash and size. */
  public static LeiosRbFields announcing(byte[] ebHash, long ebSize, boolean certifiesPrevious) {
    return new LeiosRbFields(Optional.of(ebHash), ebSize, certifiesPrevious);
  }

  /** WARNING: the present array is returned by reference; do not mutate. */
  @Override
  public Optional<byte[]> announcedEb() {
    return announcedEb;
  }

  /** Whether this RB announced an EB. */
  public boolean announcesEb() {
    return announcedEb.isPresent();
  }

  /**
   * Encode as a CBOR array {@code [announced_eb / nil, announced_eb_size, certified_eb]} — a
   * standalone form for tests + the eventual Dijkstra header integration (M8.1). PIN-AT-BUILD: the
   * real placement is inside the Dijkstra {@code header_body}, frozen with the ledger CDDL.
   */
  public byte[] encode() {
    com.zw3rk.bean.cbor.CborWriter w = new com.zw3rk.bean.cbor.CborWriter();
    w.writeArrayHeader(3);
    if (announcedEb.isPresent()) {
      w.writeBytes(announcedEb.get());
    } else {
      w.writeNull();
    }
    w.writeUInt(announcedEbSize);
    w.writeBool(certifiedEb);
    return w.toByteArray();
  }

  /** Decode the {@link #encode()} form. */
  public static LeiosRbFields decode(byte[] bytes) {
    com.zw3rk.bean.cbor.CborReader r =
        new com.zw3rk.bean.cbor.CborReader(java.lang.foreign.MemorySegment.ofArray(bytes));
    long n = r.readArrayHeader();
    if (n != 3) {
      throw new com.zw3rk.bean.cbor.CborException(
          "expected a 3-element LeiosRbFields array but found " + n);
    }
    Optional<byte[]> eb;
    if (r.peekMajorType() == 7) { // simple value → nil
      r.readNull();
      eb = Optional.empty();
    } else {
      eb = Optional.of(CborSegments.bytes(r.readByteString()));
    }
    long size = r.readUInt();
    boolean certified = r.readBool();
    return new LeiosRbFields(eb, size, certified);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof LeiosRbFields f
        && f.announcedEbSize == announcedEbSize
        && f.certifiedEb == certifiedEb
        && f.announcedEb.isPresent() == announcedEb.isPresent()
        && (announcedEb.isEmpty() || Arrays.equals(f.announcedEb.get(), announcedEb.get()));
  }

  @Override
  public int hashCode() {
    int h = Boolean.hashCode(certifiedEb);
    h = 31 * h + Long.hashCode(announcedEbSize);
    return 31 * h + announcedEb.map(Arrays::hashCode).orElse(0);
  }
}
