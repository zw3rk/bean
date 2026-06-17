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
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Optional;

/**
 * A decoded <b>Praos</b> block header (Babbage onward, incl. Conway/Dijkstra — genesis-sync plan
 * M8.2/M8.3). A Praos {@code header = [header_body, kes_signature]} where {@code header_body} is a
 * <b>10-field</b> array — vs TPraos's 15: it has <b>one</b> VRF result (not two certs) and
 * <b>nests</b> the operational cert + protocol version instead of inlining them:
 *
 * <pre>
 *   header_body = [ block_no, slot, prev_hash/null, issuer_vkey(32), vrf_vkey(32),
 *                   vrf_result=[output,proof], block_body_size, block_body_hash(32),
 *                   operational_cert=[hot_vkey(32), n, kes_period, sigma(64)],
 *                   protocol_version=[major, minor] ]
 * </pre>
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
    int protocolMinor,
    byte[] kesSignature) {

  /** Number of fields in a Praos {@code header_body} (vs TPraos's 15). */
  public static final int HEADER_BODY_FIELDS = 10;

  /**
   * Decode a Praos header from its CBOR bytes ({@code [header_body(10), kes_signature]}).
   *
   * @throws IllegalArgumentException if the bytes are not a 10-field Praos header
   */
  public static PraosHeader decode(byte[] headerCbor) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(headerCbor));
      if (r.readArrayHeader() != 2) {
        throw new IllegalArgumentException("Praos header is [header_body, kes_signature]");
      }
      if (r.readArrayHeader() != HEADER_BODY_FIELDS) {
        throw new IllegalArgumentException(
            "Praos header_body must have " + HEADER_BODY_FIELDS + " fields (TPraos has 15)");
      }
      long blockNo = r.readUInt();
      long slot = r.readUInt();
      Optional<byte[]> prevHash = r.peekMajorType() == 2 ? Optional.of(bytes(r)) : skipNull(r);
      byte[] issuerVkey = bytes(r);
      byte[] vrfVkey = bytes(r);
      VrfCert vrfResult = vrfCert(r);
      long blockBodySize = r.readUInt();
      byte[] blockBodyHash = bytes(r);
      // operational_cert is NESTED in Praos (TPraos inlines it).
      if (r.readArrayHeader() != 4) {
        throw new IllegalArgumentException("operational_cert is [hot_vkey, n, kes_period, sigma]");
      }
      byte[] ocertHotVkey = bytes(r);
      long ocertN = r.readUInt();
      long ocertKesPeriod = r.readUInt();
      byte[] ocertSigma = bytes(r);
      // protocol_version is NESTED in Praos.
      if (r.readArrayHeader() != 2) {
        throw new IllegalArgumentException("protocol_version is [major, minor]");
      }
      int protocolMajor = Math.toIntExact(r.readUInt());
      int protocolMinor = Math.toIntExact(r.readUInt());
      byte[] kesSignature = bytes(r);
      return new PraosHeader(
          blockNo,
          slot,
          prevHash,
          issuerVkey,
          vrfVkey,
          vrfResult,
          blockBodySize,
          blockBodyHash,
          ocertHotVkey,
          ocertN,
          ocertKesPeriod,
          ocertSigma,
          protocolMajor,
          protocolMinor,
          kesSignature);
    } catch (IllegalArgumentException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("malformed Praos header", e);
    }
  }

  private static byte[] bytes(CborReader r) {
    return r.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }

  private static Optional<byte[]> skipNull(CborReader r) {
    r.readNull();
    return Optional.empty();
  }

  private static VrfCert vrfCert(CborReader r) {
    if (r.readArrayHeader() != 2) {
      throw new IllegalArgumentException("VRF result is [output, proof]");
    }
    return new VrfCert(bytes(r), bytes(r));
  }
}
