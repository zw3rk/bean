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
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.StrictCborReader;
import java.lang.foreign.MemorySegment;
import java.util.Optional;

/**
 * A decoded <b>TPraos</b> block header (Shelley/Allegra/Mary/Alonzo — genesis-sync plan M8.2). A
 * TPraos {@code header = [header_body, kes_signature]} where {@code header_body} is a
 * <b>15-field</b> array (vs Praos's 10): it carries <b>two</b> VRF certs ({@code nonce_vrf}, {@code
 * leader_vrf}) instead of one, and inlines the operational cert (4 fields) and protocol version (2
 * fields):
 *
 * <pre>
 *   header_body = [ block_no, slot, prev_hash/null, issuer_vkey(32), vrf_vkey(32),
 *                   nonce_vrf=[out,proof], leader_vrf=[out,proof], block_body_size,
 *                   block_body_hash(32),
 *                   ocert_hot_vkey(32), ocert_n, ocert_kes_period, ocert_sigma(64),
 *                   protocol_major, protocol_minor ]
 * </pre>
 *
 * <p>This is decode-only (structural). Leadership verification (the two-seed VRF + overlay/{@code
 * d} schedule) needs the epoch nonce + stake distribution and lands next in M8.2. The 15-field
 * shape and field sizes were verified against a real Preview Alonzo header.
 *
 * <p><b>Note:</b> {@link #protocolMajor()} is read verbatim and is <em>not</em> an era indicator —
 * on a forced-hard-fork testnet (Preview) an Alonzo block's header can carry a protocol version
 * that does not match the mainnet era↔version mapping. Resolve the era from the block's wire tag,
 * never from this field.
 *
 * <p>{@code byte[]} accessors return internal references — treat as read-only.
 */
public record TPraosHeader(
    long blockNo,
    long slot,
    Optional<byte[]> prevHash,
    byte[] issuerVkey,
    byte[] vrfVkey,
    VrfCert nonceVrf,
    VrfCert leaderVrf,
    long blockBodySize,
    byte[] blockBodyHash,
    byte[] ocertHotVkey,
    long ocertN,
    long ocertKesPeriod,
    byte[] ocertSigma,
    int protocolMajor,
    int protocolMinor,
    byte[] kesSignature) {

  /** A certified-VRF value: the 64-byte output and its 80-byte (draft-03) proof. */
  public record VrfCert(byte[] output, byte[] proof) {
    public VrfCert {
      output = output.clone();
      proof = proof.clone();
    }
  }

  /**
   * The protocol minor as the unsigned {@code Word32} value, 0 .. 2<sup>32</sup>-1 (CON13-2, like
   * {@link PraosHeader#protocolMinorWord32()}).
   */
  public long protocolMinorWord32() {
    return Integer.toUnsignedLong(protocolMinor);
  }

  /** Number of fields in a TPraos {@code header_body} (vs Praos's 10). */
  public static final int HEADER_BODY_FIELDS = 15;

  /**
   * A TPraos header decoded together with the exact raw {@code header_body} bytes (T155): the
   * KES-signed message. The body span is captured by position (not by re-walking the bytes), so one
   * pass yields both the header and the message the KES signature covers — including the
   * indefinite-length break byte when the body uses the {@code 9f ... ff} form. The bytes are a
   * fresh copy; treat the accessor's reference as read-only, like every other {@code byte[]}
   * accessor on this type.
   */
  public record DecodedWithBody(TPraosHeader header, byte[] bodyBytes) {}

  /**
   * Decode a TPraos header from its CBOR bytes ({@code [header_body(15), kes_signature]}),
   * capturing the exact raw {@code header_body} bytes in the same single pass (T155).
   *
   * <p>CON13-1: both records accept the definite- <em>and</em> indefinite-length forms, mirroring
   * {@code decodeRecordNamed} (the outer and {@code header_body} arrays may each be {@code 9f ...
   * ff}). CON13-2: {@code protocolMinor} is the unsigned {@code Word32} bit pattern (values up to
   * {@code 0xFFFF_FFFF} decode; {@link #protocolMinorWord32()} is its value).
   *
   * @throws IllegalArgumentException if the bytes are not a 15-field TPraos header
   */
  public static DecodedWithBody decodeWithBodyBytes(byte[] headerCbor) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(headerCbor));
      StrictCborReader s = new StrictCborReader(r);
      boolean outerIndef = s.readRecordHeader(2);
      long bodyStart = r.position();
      boolean bodyIndef = s.readRecordHeader(HEADER_BODY_FIELDS);
      long blockNo = r.readUInt();
      long slot = r.readUInt();
      Optional<byte[]> prevHash =
          r.peekMajorType() == 2 // byte string ⇒ a real prev hash; otherwise null (genesis)
              ? Optional.of(bytes(r))
              : skipNull(r);
      byte[] issuerVkey = bytes(r);
      byte[] vrfVkey = bytes(r);
      VrfCert nonceVrf = vrfCert(r);
      VrfCert leaderVrf = vrfCert(r);
      long blockBodySize = r.readUInt();
      byte[] blockBodyHash = bytes(r);
      byte[] ocertHotVkey = bytes(r);
      long ocertN = r.readUInt();
      long ocertKesPeriod = r.readUInt();
      byte[] ocertSigma = bytes(r);
      // CON13-2: the Word32 domain (0 .. 2^32-1); the minor keeps its 32-bit pattern so values
      // in 0x8000_0000..0xFFFF_FFFF survive (BaseTypes.hs:212,244).
      long major = s.readUInt32Exact();
      long minor = s.readUInt32Exact();
      int protocolMajor = Math.toIntExact(major);
      int protocolMinor = (int) minor;
      s.readRecordEnd(bodyIndef);
      // T155: the KES-signed message is exactly this span — the raw item the old two-walk
      // verify path captured with a second pass (readRawItem), break byte included.
      byte[] bodyBytes = r.copyBytes(bodyStart, r.position());
      byte[] kesSignature = bytes(r);
      s.readRecordEnd(outerIndef);
      if (r.hasRemaining()) {
        throw new IllegalArgumentException("trailing bytes after TPraos header");
      }
      return new DecodedWithBody(
          new TPraosHeader(
              blockNo,
              slot,
              prevHash,
              issuerVkey,
              vrfVkey,
              nonceVrf,
              leaderVrf,
              blockBodySize,
              blockBodyHash,
              ocertHotVkey,
              ocertN,
              ocertKesPeriod,
              ocertSigma,
              protocolMajor,
              protocolMinor,
              kesSignature),
          bodyBytes);
    } catch (IllegalArgumentException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("malformed TPraos header", e);
    }
  }

  /**
   * Decode a TPraos header from its CBOR bytes ({@code [header_body(15), kes_signature]}).
   *
   * <p>CON13-1: both records accept the definite- <em>and</em> indefinite-length forms, mirroring
   * {@code decodeRecordNamed} (the outer and {@code header_body} arrays may each be {@code 9f ...
   * ff}). CON13-2: {@code protocolMinor} is the unsigned {@code Word32} bit pattern (values up to
   * {@code 0xFFFF_FFFF} decode; {@link #protocolMinorWord32()} is its value).
   *
   * @throws IllegalArgumentException if the bytes are not a 15-field TPraos header
   */
  public static TPraosHeader decode(byte[] headerCbor) {
    return decodeWithBodyBytes(headerCbor).header();
  }

  private static byte[] bytes(CborReader r) {
    return CborSegments.bytes(r.readByteString());
  }

  private static Optional<byte[]> skipNull(CborReader r) {
    r.readNull();
    return Optional.empty();
  }

  private static VrfCert vrfCert(CborReader r) {
    if (r.readArrayHeader() != 2) {
      throw new IllegalArgumentException("VRF cert is [output, proof]");
    }
    return new VrfCert(bytes(r), bytes(r));
  }
}
