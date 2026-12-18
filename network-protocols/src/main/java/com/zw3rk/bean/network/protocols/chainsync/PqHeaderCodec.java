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
 * The context-free reader of a post-quantum Praos header, {@code [header_body, kes_signature]}, for
 * networks whose Shelley genesis enables PQ cryptography. The body is the classical 10-field Praos
 * shape (or the 12-field Dijkstra Leios form) with CIP-0206 objects in the key/signature positions
 * and variable-length byte strings throughout:
 *
 * <pre>
 *   header_body = [ block_no, slot, prev_hash/null, issuer_vkey, vrf_vkey,
 *                   vrf_result=[output, proof], block_body_size, block_body_hash,
 *                   operational_cert, protocol_version
 *                 (, leios_certified : bool, leios_announcement / nil) ]
 *   operational_cert (classic) = [hot_vkey, counter, kes_period, cold_signature]
 *   operational_cert (reuse)   = [hot_vkey, counter, kes_period, cold_auth]
 *     cold_auth = []                  (empty: reuses an ancestor's certificate)
 *             | [[cold_vkey, sig]]    (introduces the certificate on this header)
 * </pre>
 *
 * <p>In the reuse form the issuer position carries the pool key hash (Blake2b-224 of the cold key
 * object), not the cold key itself — gouroboros {@code ledger/dijkstra/header_body.go} / {@code
 * pq_opcert_reuse_test.go}. Decoding is context-free: whether a field's object form is acceptable
 * on this network is the validator's gate ({@code PqHeaderValidator} in consensus), not the
 * reader's. The classical reader ({@link PraosHeaderCodec}) is untouched and remains the only
 * reader a classical network uses.
 */
public final class PqHeaderCodec {

  private PqHeaderCodec() {}

  /**
   * Whether this process's networks speak PQ headers — the dispatch gate for the shared summary
   * readers ({@code BlockHeader}, {@code BlockView}), which otherwise read every header through the
   * classical fixed-size {@link PraosHeaderCodec} and refuse a PQ header at its first
   * variable-length field. Mirrors {@code PraosHeaderCodec.useRules}: default off (a classical
   * process never changes behavior), armed once by the node's boot when the Shelley genesis {@code
   * pqCrypto} gate is enabled, next to {@code PqNodeGate.install}.
   */
  private static volatile boolean pqHeaders;

  /**
   * Which PQ profile's headers this process reads (the boot's {@code --pq-profile}, default
   * {@link com.zw3rk.bean.crypto.pq.PqProfile#DINGO}). Armed together with {@link #pqHeaders} by
   * {@link #usePqHeaders(boolean, com.zw3rk.bean.crypto.pq.PqProfile)}; the {@code DINGO} reading
   * keeps every existing reader on {@link PqHeaderCodec} exactly as before.
   */
  private static volatile com.zw3rk.bean.crypto.pq.PqProfile pqProfile =
      com.zw3rk.bean.crypto.pq.PqProfile.DINGO;

  /** Arm/disarm PQ header dispatch for this process; set once by the node's boot. */
  public static void usePqHeaders(boolean pqHeaders) {
    PqHeaderCodec.pqHeaders = pqHeaders;
    PqHeaderCodec.pqProfile = com.zw3rk.bean.crypto.pq.PqProfile.DINGO;
  }

  /** Arm PQ header dispatch for {@code profile}; set once by the node's boot. */
  public static void usePqHeaders(
      boolean pqHeaders, com.zw3rk.bean.crypto.pq.PqProfile profile) {
    PqHeaderCodec.pqHeaders = pqHeaders;
    PqHeaderCodec.pqProfile =
        profile == null ? com.zw3rk.bean.crypto.pq.PqProfile.DINGO : profile;
  }

  /** Whether PQ header dispatch is armed in this process (see {@link #usePqHeaders}). */
  public static boolean pqHeaders() {
    return pqHeaders;
  }

  /** The PQ profile this process's header readers dispatch to (DINGO unless armed IOG). */
  public static com.zw3rk.bean.crypto.pq.PqProfile pqProfile() {
    return pqProfile;
  }

  /** Whether the armed dispatch reads IOG-profile headers ({@link IogPqHeaderCodec}). */
  public static boolean iogHeaders() {
    return pqHeaders && pqProfile == com.zw3rk.bean.crypto.pq.PqProfile.IOG;
  }

  /**
   * A decoded PQ header. {@code byte[]} components are internal references; do not mutate them.
   *
   * @param issuerVkey the issuer-position bytes as carried: the cold key object in the classic
   *     form, the 28-byte pool key hash in the reuse form
   * @param ocertSigma the cold signature in the classic form and in a reuse introduction; {@code
   *     null} on an empty-auth reuse header
   * @param coldVkey the cold key object of a reuse introduction; {@code null} otherwise
   * @param compact whether the operational certificate is in the reuse form
   * @param announcedHash the announced EB hash, or {@code null}
   */
  public record Header(
      byte[] headerBytes,
      byte[] bodyBytes,
      long blockNo,
      long slot,
      byte[] prevHash,
      byte[] issuerVkey,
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
      boolean compact,
      long protocolMajor,
      long protocolMinor,
      boolean twelveFields,
      boolean leiosCertified,
      byte[] announcedHash,
      long announcedSize,
      byte[] announcementRaw,
      byte[] kesSignature) {

    /**
     * The pool key hash this header names: the carried issuer hash (reuse) or Blake2b-224 of the
     * cold key (classic).
     */
    public byte[] poolKeyHash() {
      return compact ? issuerVkey : com.zw3rk.bean.crypto.Blake2b.hash224(issuerVkey);
    }

    /** The cold verification key this header carries, where it carries one. */
    public byte[] issuerVkeyBytes() {
      return compact ? coldVkey : issuerVkey;
    }

    /**
     * The canonical re-encoding of the body (definite arrays/strings, minimal integer heads) — the
     * bytes the KES signature covers for a node-written header.
     */
    public byte[] canonicalBody() {
      CborWriter w = new CborWriter(512);
      w.writeArrayHeader(twelveFields ? 12 : 10);
      w.writeUInt(blockNo).writeUInt(slot);
      if (prevHash == null || prevHash.length == 0) {
        w.writeNull();
      } else {
        w.writeBytes(prevHash);
      }
      w.writeBytes(issuerVkey).writeBytes(vrfVkey);
      w.writeArrayHeader(2).writeBytes(vrfOutput).writeBytes(vrfProof);
      w.writeUInt(bodySize).writeBytes(bodyHash);
      w.writeArrayHeader(4).writeBytes(hotVkey).writeUInt(counter).writeUInt(kesPeriod);
      if (compact) {
        if (coldVkey == null) {
          w.writeArrayHeader(0);
        } else {
          w.writeArrayHeader(1).writeArrayHeader(2).writeBytes(coldVkey).writeBytes(ocertSigma);
        }
      } else {
        w.writeBytes(ocertSigma);
      }
      w.writeArrayHeader(2).writeUInt(protocolMajor).writeUInt(protocolMinor);
      if (twelveFields) {
        w.writeBool(leiosCertified);
        if (announcementRaw != null) {
          w.writeEncoded(announcementRaw);
        } else if (announcedHash == null) {
          w.writeNull();
        } else {
          w.writeArrayHeader(2).writeBytes(announcedHash).writeUInt(announcedSize);
        }
      }
      return w.toByteArray();
    }
  }

  /** Read one PQ header at the cursor of {@code source}, advancing it past the header. */
  public static Header read(CborReader source) {
    long headerStart = source.position();
    if (source.readArrayHeader() != 2) {
      throw new CborException("PQ header must be [header_body, kes_signature]");
    }
    long bodyStart = source.position();
    long fields = source.readArrayHeader();
    if (fields != 10 && fields != 12) {
      throw new CborException("PQ header_body must have 10 or 12 fields, got " + fields);
    }
    boolean twelve = fields == 12;

    long blockNo = source.readUInt();
    long slot = source.readUInt();
    byte[] prevHash;
    if (source.peekMajorType() == 7) {
      source.readNull();
      prevHash = new byte[0];
    } else {
      prevHash = bytes(source);
    }
    byte[] issuer = bytes(source);
    byte[] vrfVkey = bytes(source);
    if (source.readArrayHeader() != 2) {
      throw new CborException("PQ vrf_result must have 2 fields");
    }
    byte[] vrfOutput = bytes(source);
    byte[] vrfProof = bytes(source);

    long bodySize = source.readUInt();
    byte[] bodyHash = bytes(source);

    if (source.readArrayHeader() != 4) {
      throw new CborException("PQ operational_cert must have 4 fields");
    }
    byte[] hotVkey = bytes(source);
    long counter = source.readUInt();
    long kesPeriod = source.readUInt();
    byte[] ocertSigma = null;
    byte[] coldVkey = null;
    boolean compact = false;
    if (source.peekMajorType() == 4) {
      // Reuse form: cold_auth is an array — [] for a reuse, [[cold_vkey, sig]] to introduce.
      compact = true;
      long auth = source.readArrayHeader();
      if (auth == 1) {
        if (source.readArrayHeader() != 2) {
          throw new CborException("PQ cold_auth introduction must have 2 fields");
        }
        coldVkey = bytes(source);
        ocertSigma = bytes(source);
      } else if (auth != 0) {
        throw new CborException("PQ cold_auth must have 0 or 1 fields, got " + auth);
      }
    } else {
      ocertSigma = bytes(source);
    }

    if (source.readArrayHeader() != 2) {
      throw new CborException("PQ protocol_version must have 2 fields");
    }
    long major = source.readUInt();
    long minor = source.readUInt();

    boolean certified = false;
    byte[] announcedHash = null;
    long announcedSize = 0;
    byte[] announcementRaw = null;
    if (twelve) {
      certified = source.readBool();
      if (source.peekMajorType() == 7) {
        source.readNull();
      } else {
        long annStart = source.position();
        if (source.readArrayHeader() != 2) {
          throw new CborException("PQ leios_announcement must have 2 fields");
        }
        announcedHash = bytes(source);
        announcedSize = source.readUInt();
        announcementRaw = source.copyBytes(annStart, source.position());
      }
    }
    byte[] bodyBytes = source.copyBytes(bodyStart, source.position());
    byte[] kesSignature = bytes(source);
    byte[] headerBytes = source.copyBytes(headerStart, source.position());

    return new Header(
        headerBytes,
        bodyBytes,
        blockNo,
        slot,
        prevHash,
        issuer,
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
        compact,
        major,
        minor,
        twelve,
        certified,
        announcedHash,
        announcedSize,
        announcementRaw,
        kesSignature);
  }

  private static byte[] bytes(CborReader source) {
    return CborSegments.bytes(source.readByteString());
  }
}
