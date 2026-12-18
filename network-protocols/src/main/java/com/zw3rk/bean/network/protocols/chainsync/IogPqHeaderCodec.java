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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;

/**
 * The context-free reader of an IOG-profile Praos header, {@code [header_body, kes_signature]},
 * matching {@code dkaidalov/cardano-ledger} {@code Cardano.Protocol.Praos.BlockHeader} at {@code
 * 783c92ef} (which retains {@code 1da51919}'s issuer hash and {@code d2ddf248}'s directly-selected
 * KES / padded VRF):
 *
 * <pre>
 *   header_body = [ block_no, slot, prev_hash/null, issuer_hash, vrf_vkey,
 *                   vrf_result=[output, proof], block_body_size, block_body_hash,
 *                   operational_cert, protocol_version ]
 *   operational_cert = [hot_vkey, counter, kes_period, cold_auth]   -- always present
 *     cold_auth = []                  (StrictMaybe SNothing: reuse an ancestor's certificate)
 *             | [[cold_vkey, sig]]    (SJust OCertAuth: introduce the certificate here)
 * </pre>
 *
 * <p>The issuer position carries the 28-byte Blake2b-224 hash of the raw ML-DSA-44 cold key,
 * never the key itself. The hot KES key (the 32-byte {@code HashedCompactSum6KES(ML-DSA-44)}
 * root), the certificate counter and the KES start period are present in every header so the
 * KES signature can be checked without chain state; only the cold key and its ML-DSA-44
 * OpCert signature are optional. The VRF proof is the classical Praos proof plus {@code
 * PaddedVRF} zero padding (see {@code com.zw3rk.bean.crypto.pq.PaddedVrf}).
 *
 * <p>Decoding is context-free, like {@link PqHeaderCodec}: exact field sizes and cryptographic
 * validity are the validator's gate ({@code IogPqHeaderValidator} in consensus), not the
 * reader's. The header identity hash is Blake2b-256 of the whole header CBOR (the Haskell
 * {@code MemoBytes} hash over {@code HeaderRaw}).
 */
public final class IogPqHeaderCodec {

  private IogPqHeaderCodec() {}

  /**
   * A decoded IOG-profile header. {@code byte[]} components are internal references; do not mutate
   * them.
   *
   * @param issuerHash the 28-byte Blake2b-224 of the issuer's raw ML-DSA-44 cold key
   * @param vrfProof the padded classical proof as carried ({@code 80 + pad} bytes)
   * @param coldVkey the raw 1,312-byte ML-DSA-44 cold key of an introduction header; {@code null}
   *     on a reuse header
   * @param ocertSigma the raw 2,420-byte ML-DSA-44 OpCert signature of an introduction header;
   *     {@code null} on a reuse header
   */
  public record Header(
      byte[] headerBytes,
      byte[] bodyBytes,
      long blockNo,
      long slot,
      byte[] prevHash,
      byte[] issuerHash,
      byte[] vrfVkey,
      byte[] vrfOutput,
      byte[] vrfProof,
      long bodySize,
      byte[] bodyHash,
      byte[] hotVkey,
      long counter,
      long kesPeriod,
      byte[] ocertSigma,
      byte[] coldVkey,
      long protocolMajor,
      long protocolMinor,
      byte[] kesSignature) {

    /** The pool key hash this header names: the carried issuer hash, verbatim. */
    public byte[] poolKeyHash() {
      return issuerHash;
    }

    /** Whether this header introduces its operational certificate (carries cold-key auth). */
    public boolean introduced() {
      return coldVkey != null;
    }

    /** Whether this header reuses an ancestor's certificate (empty cold-key auth). */
    public boolean reuse() {
      return coldVkey == null;
    }

    /**
     * The canonical re-encoding of the body (definite arrays/strings, minimal integer heads) —
     * the bytes the KES signature covers for a node-written header. This is the Haskell {@code
     * HeaderBody} encoding above (the 10-field record), which is also its signable
     * representation.
     */
    public byte[] canonicalBody() {
      CborWriter w = new CborWriter(512);
      w.writeArrayHeader(10);
      w.writeUInt(blockNo).writeUInt(slot);
      if (prevHash == null || prevHash.length == 0) {
        w.writeNull();
      } else {
        w.writeBytes(prevHash);
      }
      w.writeBytes(issuerHash).writeBytes(vrfVkey);
      w.writeArrayHeader(2).writeBytes(vrfOutput).writeBytes(vrfProof);
      w.writeUInt(bodySize).writeBytes(bodyHash);
      w.writeArrayHeader(4).writeBytes(hotVkey).writeUInt(counter).writeUInt(kesPeriod);
      if (coldVkey == null) {
        w.writeArrayHeader(0);
      } else {
        w.writeArrayHeader(1).writeArrayHeader(2).writeBytes(coldVkey).writeBytes(ocertSigma);
      }
      w.writeArrayHeader(2).writeUInt(protocolMajor).writeUInt(protocolMinor);
      return w.toByteArray();
    }

    /** The whole-header CBOR {@code [body, kes_signature]} for this header's fields. */
    public byte[] encode() {
      return new CborWriter()
          .writeArrayHeader(2)
          .writeEncoded(canonicalBody())
          .writeBytes(kesSignature)
          .toByteArray();
    }
  }

  /** Read one IOG-profile header at the cursor of {@code source}, advancing it past the header. */
  public static Header read(CborReader source) {
    long headerStart = source.position();
    if (source.readArrayHeader() != 2) {
      throw new CborException("IOG PQ header must be [header_body, kes_signature]");
    }
    long bodyStart = source.position();
    long fields = source.readArrayHeader();
    if (fields != 10) {
      throw new CborException("IOG PQ header_body must have 10 fields, got " + fields);
    }

    long blockNo = source.readUInt();
    long slot = source.readUInt();
    byte[] prevHash;
    if (source.peekMajorType() == 7) {
      source.readNull();
      prevHash = new byte[0];
    } else {
      prevHash = bytes(source);
    }
    byte[] issuerHash = bytes(source);
    byte[] vrfVkey = bytes(source);
    if (source.readArrayHeader() != 2) {
      throw new CborException("IOG PQ vrf_result must have 2 fields");
    }
    byte[] vrfOutput = bytes(source);
    byte[] vrfProof = bytes(source);

    long bodySize = source.readUInt();
    byte[] bodyHash = bytes(source);

    if (source.readArrayHeader() != 4) {
      throw new CborException("IOG PQ operational_cert must have 4 fields");
    }
    byte[] hotVkey = bytes(source);
    long counter = source.readUInt();
    long kesPeriod = source.readUInt();
    byte[] coldVkey = null;
    byte[] ocertSigma = null;
    // StrictMaybe OCertAuth: [] = SNothing (reuse); [[cold_vkey, sig]] = SJust (introduction).
    long auth = source.readArrayHeader();
    if (auth == 1) {
      if (source.readArrayHeader() != 2) {
        throw new CborException("IOG PQ cold_auth introduction must have 2 fields");
      }
      coldVkey = bytes(source);
      ocertSigma = bytes(source);
    } else if (auth != 0) {
      throw new CborException("IOG PQ cold_auth must have 0 or 1 fields, got " + auth);
    }

    if (source.readArrayHeader() != 2) {
      throw new CborException("IOG PQ protocol_version must have 2 fields");
    }
    long major = source.readUInt();
    long minor = source.readUInt();

    byte[] bodyBytes = source.copyBytes(bodyStart, source.position());
    byte[] kesSignature = bytes(source);
    byte[] headerBytes = source.copyBytes(headerStart, source.position());

    return new Header(
        headerBytes,
        bodyBytes,
        blockNo,
        slot,
        prevHash,
        issuerHash,
        vrfVkey,
        vrfOutput,
        vrfProof,
        bodySize,
        bodyHash,
        hotVkey,
        counter,
        kesPeriod,
        ocertSigma,
        coldVkey,
        major,
        minor,
        kesSignature);
  }

  private static byte[] bytes(CborReader source) {
    return CborSegments.bytes(source.readByteString());
  }
}
