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
import com.zw3rk.bean.consensus.TPraosHeader.VrfCert;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import java.lang.foreign.MemorySegment;
import java.util.Optional;

/**
 * A decoded <b>Praos</b> block header (Babbage onward, incl. Conway/Dijkstra — genesis-sync plan
 * M8.2/M8.3). A Praos {@code header = [header_body, kes_signature]} where {@code header_body} is a
 * <b>10-field</b> array (Conway and current Dijkstra testnet) — vs TPraos's 15: it has <b>one</b>
 * VRF result (not two certs) and <b>nests</b> the operational cert + protocol version instead of
 * inlining them:
 *
 * <pre>
 *   header_body = [ block_no, slot, prev_hash/null, issuer_vkey(32), vrf_vkey(32),
 *                   vrf_result=[output,proof], block_body_size, block_body_hash(32),
 *                   operational_cert=[hot_vkey(32), n, kes_period, sigma(64)],
 *                   protocol_version=[major, minor]
 *                   // Dijkstra Leios extension (12-field form only, see below):
 *                 , leios_certified : bool
 *                 , leios_announcement : [announced_eb(32), announced_eb_size(uint32)] / nil ]
 * </pre>
 *
 * <p><b>Adaptive 10/12-field decode (task #167 / LX1).</b> cardano-ledger #5889 +
 * ouroboros-consensus #2102 grew the Dijkstra {@code header_body} from 10 to 12 fields by
 * appending, after {@code protocol_version}, a {@code leios_certified} bool (does this block
 * certify the previous EB announcement) and a {@code leios_announcement} ({@code [hash32, uint32]}
 * / {@code nil} — an optional EB announcement). The change is era-unconditional for Dijkstra and
 * the two new fields are part of the KES-signed {@code header_body} bytes, so they change the
 * header hash. Both upstreams keep the 10-field form <em>backwards-compatible</em> by array length
 * (10 ⇒ no Leios ext, 12 ⇒ present). This decoder mirrors that: it accepts BOTH lengths, reading
 * {@code leiosCertified} / {@code leiosAnnouncement} only when the array has 12 elements. Following
 * the wire is thus safe whichever form the testnet runs. Verified against the ouroboros-consensus
 * #2102 {@code Header_Dijkstra} golden (12-field) and the live testnet {@code rb-81117} header
 * (10-field).
 *
 * <p>This is the structural decode used by the replay chain-spine ({@code ChainIntegrity}) and the
 * complement of {@link TPraosHeader}; bean's {@code HeaderValidator} does the full Praos
 * verification (KES/VRF/leadership) for the live node. Verified against a real Preview Conway
 * header.
 *
 * <p>{@code byte[]} accessors return internal references — treat as read-only.
 */
public record PraosHeader(
    long blockNo,
    long slot,
    Optional<byte[]> prevHash,
    byte[] issuerVkey,
    byte[] vrfVkey,
    VrfCert vrfResult,
    long blockBodySize,
    byte[] blockBodyHash,
    byte[] ocertHotVkey,
    long ocertN,
    long ocertKesPeriod,
    byte[] ocertSigma,
    int protocolMajor,
    // The Word32 protocol minor as its 32-bit pattern: a value from 2^31 shows as a negative int
    // here (no Math.toIntExact, the header is not refused); protocolMinorWord32() is its value.
    int protocolMinor,
    // Dijkstra Leios header extension (12-field form). On a 10-field header these are the
    // pre-Leios defaults: {@code leiosCertified = false} and {@code leiosAnnouncement = empty}.
    boolean leiosCertified,
    // The raw CBOR of the present {@code leios_announcement} ({@code [announced_eb, size]}), or
    // empty for the {@code / nil} arm / a 10-field header. Preserved verbatim (no re-encode), so it
    // round-trips byte-exact and never loses a novel inner shape.
    Optional<byte[]> leiosAnnouncement,
    byte[] kesSignature) {

  /** The protocol minor as the unsigned {@code Word32} value, 0 .. 2<sup>32</sup>-1. */
  public long protocolMinorWord32() {
    return Integer.toUnsignedLong(protocolMinor);
  }

  /** Number of fields in a pre-Leios Praos {@code header_body} (vs TPraos's 15). */
  public static final int HEADER_BODY_FIELDS = 10;

  /** Number of fields in a Dijkstra Leios-extended {@code header_body} (#167 / #2102). */
  public static final int HEADER_BODY_FIELDS_LEIOS = 12;

  /**
   * Decode a Praos header from its CBOR bytes ({@code [header_body, kes_signature]}) through {@link
   * PraosHeaderCodec}, the one typed header reader {@code BlockHeader} and {@code HeaderValidator}
   * use too. The era is not given, so the Conway reader is tried first and the Dijkstra reader
   * second: a header the network decoder admits for either era decodes here. Use {@link
   * #decode(byte[], int)} where the era is known.
   *
   * @throws IllegalArgumentException if the bytes are not a Praos header of either era
   */
  public static PraosHeader decode(byte[] headerCbor) {
    try {
      return decode(headerCbor, BlockHeader.CONWAY_ERA);
    } catch (IllegalArgumentException conway) {
      try {
        return decode(headerCbor, BlockHeader.DIJKSTRA_ERA);
      } catch (IllegalArgumentException dijkstra) {
        throw conway;
      }
    }
  }

  /**
   * Decode a Praos header of the era {@code eraIndex} ({@link BlockHeader#CONWAY_ERA} or {@link
   * BlockHeader#DIJKSTRA_ERA}) with that era's exact reader.
   *
   * @throws IllegalArgumentException if the bytes are not a header of that era
   */
  public static PraosHeader decode(byte[] headerCbor, int eraIndex) {
    try {
      PraosHeaderCodec.Header h =
          PraosHeaderCodec.read(new CborReader(MemorySegment.ofArray(headerCbor)), eraIndex);
      return new PraosHeader(
          h.blockNo(),
          h.slot(),
          h.prevHash().length == 0 ? Optional.empty() : Optional.of(h.prevHash()),
          h.issuerVkey(),
          h.vrfVkey(),
          new VrfCert(h.vrfOutput(), h.vrfProof()),
          h.bodySize(),
          h.bodyHash(),
          h.hotVkey(),
          h.counter(),
          h.kesPeriod(),
          h.ocertSigma(),
          (int) h.protocolMajor(), // at most PraosHeaderCodec.MAX_PROTOCOL_MAJOR
          (int) h.protocolMinor(), // a Word32 (the codec refuses more): keep its bit pattern
          h.leiosCertified(),
          Optional.ofNullable(h.announcementRaw()),
          h.kesSignature());
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("malformed Praos header", e);
    }
  }
}
