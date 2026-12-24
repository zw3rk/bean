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
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.network.protocols.era.Era;

/**
 * The one typed reader of a Praos block header, {@code [header_body, body_signature]}. {@link
 * BlockHeader} (ChainSync and fetched blocks), {@code HeaderValidator} (the validating gate) and
 * {@code PraosHeader} (Leios sinks, replay tools) all read a header through it, so the three agree
 * on what a header is.
 *
 * <p>Every field is typed and checked as the Haskell decoder checks it. The decoder version is the
 * era's {@code eraProtVerLow} ({@code Core/Era.hs:259-260}, called by {@code decodeShelleyHeader},
 * consensus {@code Shelley/Ledger/Block.hs:349-359}): <b>9 for Conway</b> and <b>12 for
 * Dijkstra</b>, not the block's protocol major. Rules (cardano-ledger {@code a8202cd7f3}, file
 * {@code libs/cardano-protocol/src/Cardano/Protocol/Praos/BlockHeader.hs} unless noted):
 *
 * <ul>
 *   <li>every byte string: definite only below version 12, definite or chunked from 12 ({@code
 *       Decoding/Decoder.hs:358-366}) — {@link StrictCborReader#readBytes};
 *   <li>{@code issuer_vkey}, {@code vrf_vkey}, {@code prev_hash} (nil or a hash), {@code
 *       block_body_hash}, {@code hot_vkey}: 32 bytes; VRF proof 80; ocert {@code sigma} 64; {@code
 *       body_signature} 448 ({@code decodeFixedSized}, cardano-base {@code 242f1ebde} {@code
 *       FixedSizeCodec.hs:31-52}; {@code VRF/Praos.hs:281-305}; {@code KES/Sum.hs:328-353}; {@code
 *       DecCBOR.hs:547-553});
 *   <li>{@code vrf_result}: below version 12 a definite array of 2 ({@code enforceSize}); from 12 a
 *       record ({@code DecCBOR.hs:632-644}); the VRF output is any length below 12 and exactly 64
 *       bytes from 12 ({@code DecCBOR.hs:619-629});
 *   <li>{@code block_body_size} and the protocol minor are {@code Word32} (refuse 2<sup>32</sup>);
 *       the protocol major is a {@code Version}: {@code Word32} and at most {@link
 *       #MAX_PROTOCOL_MAJOR} ({@code Version.hs:63,111-125}); {@code block_number}, {@code slot},
 *       the ocert counter and KES period are {@code Word64} in any head width (carried as the
 *       unsigned bit pattern of a {@code long});
 *   <li>{@code operational_cert} and {@code protocol_version} are {@code CBORGroup} records of 4
 *       and 2 (definite, or indefinite with exactly that many items; {@code
 *       TPraos/OCert.hs:80-128}, {@code BaseTypes.hs:212-245}).
 * </ul>
 *
 * <p><b>Conway</b> is the ledger's {@code Praos.Header}: {@code header} a record of 2, {@code
 * header_body} a record of exactly 10 ({@code decodeRecordNamed}, {@code :204-226}); up to w36 a
 * definite 12-field body is also read, because the Leios node decodes its Conway-era headers with
 * the consensus type below, which takes 10 or 12 (not narrowed here, see the task ruling R5).
 * <b>Dijkstra</b> is the header type the Leios testnet node runs, ouroboros-consensus {@code
 * 7db3f7c0} {@code Protocol/Praos/Header.hs:249-298}: {@code header_body} is a <em>definite</em>
 * array of 10 or 12 ({@code decodeListLen}); the outer header is {@code RecD}, which takes {@code
 * 82 body sig} or {@code 9f ff body sig} ({@code Coders.hs:482} at {@code d93c6546}) and refuses
 * {@code 9f body sig ff}; the 12-field form adds {@code leios_certified} (bool) and {@code
 * leios_announcement} (nil, or a definite pair of a definite byte string of any length and a {@code
 * Word32}; {@code LeiosDemoTypes.hs:159-160,313-316}). The ledger's own {@code Leios.Header}
 * decodes some of these forms differently; the dataset entries that depend on that stay
 * acknowledged.
 *
 * <p>The KES signature is checked upstream over the canonical re-encoding of the decoded body
 * ({@code getSignableRepresentation = serialize'}, {@code :115-119}); {@link Header#canonicalBody}
 * is that encoding.
 *
 * <p><b>Leios generation rc-2026w41 ({@link Rules#W41}).</b> The rules above are those of every
 * Conway header and of the w35/w36 Leios node. Under {@code rc-2026w41} (ouroboros-consensus {@code
 * 5cc95f4c}, cardano-ledger {@code 505fa722}) each era has its own header type ({@code
 * Shelley/HFEras.hs:81-85} at {@code 5cc95f4c}): Conway is the ledger's {@code Praos.Header} alone
 * (a {@code header_body} of exactly 10, the 12-field form is no longer read), and Dijkstra is the
 * ledger's {@code Leios.Header} ({@code libs/cardano-protocol/src/Cardano/Protocol/Leios/
 * BlockHeader.hs:308-344} at {@code 505fa722}): the header and its body are {@code
 * decodeRecordNamed} records of exactly 2 and 12 (definite, or indefinite with exactly that many
 * items); field 10 is {@code BlockHeaderVersionInfo}, a record of two {@code Word32} with no {@code
 * MaxVersion} bound ({@code Cardano/Ledger/Block.hs:147-166}); field 12 is {@code
 * EbReferencesAnnouncement}, a record of a {@code SafeHash} (a byte string of exactly 32 bytes,
 * chunked accepted at version 12) and a {@code Word32} ({@code Block.hs:168-189}, {@code
 * DecCBOR.hs:555-561}); and the KES signature covers the body's original bytes as received ({@code
 * getSignableRepresentation = originalBytes}, {@code Leios/BlockHeader.hs:164-165}), reported by
 * {@link Header#signedOverReceivedBody}.
 */
public final class PraosHeaderCodec {

  private PraosHeaderCodec() {}

  /**
   * Which Leios generation's header rules a read applies. The wire does not say which one it is
   * (the w41 Dijkstra header bytes equal the w36 ones, {@code reports/leios-w41-delta.md} §3.1; the
   * w49 bytes equal the w41 ones, only the header hash and certificate formats change), so the
   * rules follow the generation the node armed ({@link #useRules}).
   */
  public enum Rules {
    /**
     * Every header bean has read so far: every Conway header (the public networks), and the
     * Dijkstra headers of the w35 and w36 Leios node (ouroboros-consensus {@code 7db3f7c0}). The
     * default of every process.
     */
    UP_TO_W36,

    /**
     * {@code rc-2026w41}: Conway headers of exactly 10 fields; Dijkstra headers are the ledger's
     * {@code Leios.Header} (see the class note).
     */
    W41,

    /**
     * {@code rc-2026w49} (ouroboros-leios {@code b7e5a9447}): the header <em>bytes</em> are the
     * {@code rc-2026w41} ones, so decoding is identical ({@link #isLeiosRules}); only downstream
     * identity differs — a Dijkstra header hashes as Blake2b-256 over the original {@code
     * header_body} bytes followed by the raw KES signature (cardano-ledger {@code 40ab7c15} {@code
     * Hash only header body and signature}, for the Leios header at protocol version 12+), not over
     * the whole header. {@link BlockHeader#headerHash} and {@link
     * com.zw3rk.bean.network.protocols.blockfetch.BlockView#headerHash}
     * apply that hash exactly under these rules.
     */
    W49
  }

  /**
   * Whether {@code rules} decodes Dijkstra headers as the ledger's {@code Leios.Header}: {@link
   * Rules#W41} and {@link Rules#W49}, whose header bytes are identical.
   */
  public static boolean isLeiosRules(Rules rules) {
    return rules == Rules.W41 || rules == Rules.W49;
  }

  /**
   * The rules {@link #read(CborReader, int)} applies. One process-wide value, like {@link
   * the retired LF1 flag (cardano-node 12.0.0, #6822)}: every header reader of the process (ChainSync, BlockFetch, the
   * validating gate, the Leios sinks) reads through this codec, so no reader can be missed. The
   * node's boot sets it from the armed Leios generation; a tool or test that never boots keeps
   * {@link Rules#UP_TO_W36}.
   */
  private static volatile Rules rules = Rules.UP_TO_W36;

  /** Set the header rules of this process; set once by the node's boot (see {@link #rules()}). */
  public static void useRules(Rules newRules) {
    if (newRules == null) {
      throw new IllegalArgumentException("the header rules must not be null");
    }
    rules = newRules;
  }

  /** The header rules of this process: {@link Rules#UP_TO_W36} until the boot sets them. */
  public static Rules rules() {
    return rules;
  }

  /**
   * The highest protocol major a header may carry: upstream's {@code MaxVersion} ({@code
   * Cardano/Ledger/BaseTypes/Version.hs:63}, 13 at both bean pins, cardano-ledger {@code
   * a8202cd7f3} and {@code d93c6546}, and at {@code 505fa722}). It moves with the pin. A Dijkstra
   * header read under {@link Rules#W41} carries {@code BlockHeaderVersionInfo} instead, which has
   * no such bound.
   */
  public static final int MAX_PROTOCOL_MAJOR = 13;

  /** The decoder version Conway headers are read at ({@code eraProtVerLow}). */
  public static final int CONWAY_DECODER_VERSION = TxEnvelope.CONWAY_DECODER_VERSION;

  /** The decoder version Dijkstra headers are read at ({@code eraProtVerLow}). */
  public static final int DIJKSTRA_DECODER_VERSION = TxPartGrammar.RECORD_FIELDS_INSIDE_VERSION;

  private static final int PRAOS_FIELDS = 10;
  private static final int LEIOS_FIELDS = 12;
  private static final int HASH_SIZE = 32;
  private static final int VRF_OUTPUT_SIZE_FROM_12 = Vrf.OUTPUT_SIZE;

  /**
   * A decoded header. The {@code byte[]} components are internal references; do not mutate them.
   *
   * @param headerBytes the whole header exactly as read (the hash input)
   * @param bodyBytes the {@code header_body} item exactly as read
   * @param prevHash the 32-byte hash, empty for nil (the genesis successor)
   * @param twelveFields whether the body is the 12-field Leios form
   * @param announcedHash the announced EB hash, or {@code null} (nil, or a 10-field body)
   * @param announcedSize the announced EB size; meaningful when {@code announcedHash != null}
   * @param announcementRaw the verbatim {@code [hash, size]} item, or {@code null}
   * @param signedOverReceivedBody whether the KES signature covers {@link #bodyBytes} as received
   *     and nothing else: a Dijkstra header read under {@link Rules#W41} ({@code Leios.Header},
   *     {@code getSignableRepresentation = originalBytes}). Otherwise upstream signs the canonical
   *     re-encoding, {@link #canonicalBody}.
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
      long protocolMajor,
      long protocolMinor,
      boolean twelveFields,
      boolean leiosCertified,
      byte[] announcedHash,
      long announcedSize,
      byte[] announcementRaw,
      byte[] kesSignature,
      boolean signedOverReceivedBody) {

    /**
     * The canonical re-encoding of the header body: definite arrays, minimal integer heads,
     * definite strings, the 10- or 12-field writer. This is what upstream's {@code
     * getSignableRepresentation} hands the KES verifier ({@code Praos/BlockHeader.hs:115-119,
     * 178-202}); it equals {@link #bodyBytes} for every header a cardano-node writes.
     */
    public byte[] canonicalBody() {
      CborWriter w = new CborWriter(512);
      w.writeArrayHeader(twelveFields ? LEIOS_FIELDS : PRAOS_FIELDS);
      w.writeUInt(blockNo).writeUInt(slot);
      if (prevHash.length == 0) {
        w.writeNull();
      } else {
        w.writeBytes(prevHash);
      }
      w.writeBytes(issuerVkey).writeBytes(vrfVkey);
      w.writeArrayHeader(2).writeBytes(vrfOutput).writeBytes(vrfProof);
      w.writeUInt(bodySize).writeBytes(bodyHash);
      w.writeArrayHeader(4).writeBytes(hotVkey).writeUInt(counter).writeUInt(kesPeriod);
      w.writeBytes(ocertSigma);
      w.writeArrayHeader(2).writeUInt(protocolMajor).writeUInt(protocolMinor);
      if (twelveFields) {
        w.writeBool(leiosCertified);
        if (announcedHash == null) {
          w.writeNull();
        } else {
          w.writeArrayHeader(2).writeBytes(announcedHash).writeUInt(announcedSize);
        }
      }
      return w.toByteArray();
    }
  }

  /** The decoder version a header of {@code eraIndex} is read at. */
  public static int decoderVersion(int eraIndex) {
    return eraIndex == Era.DIJKSTRA.telescopeIndex()
        ? DIJKSTRA_DECODER_VERSION
        : CONWAY_DECODER_VERSION;
  }

  /**
   * Read one header at the cursor of {@code source} under this process's {@linkplain #rules()
   * rules}, advancing it past the header.
   *
   * @param eraIndex {@link BlockHeader#CONWAY_ERA} or {@link BlockHeader#DIJKSTRA_ERA}
   * @throws CborException on any byte sequence the Haskell decoder refuses
   */
  public static Header read(CborReader source, int eraIndex) {
    return read(source, eraIndex, rules);
  }

  /**
   * Read one header at the cursor of {@code source} under the given generation's {@code
   * headerRules}, advancing it past the header.
   *
   * @param eraIndex {@link BlockHeader#CONWAY_ERA} or {@link BlockHeader#DIJKSTRA_ERA}
   * @throws CborException on any byte sequence the Haskell decoder of that generation refuses
   */
  public static Header read(CborReader source, int eraIndex, Rules headerRules) {
    return read(source, eraIndex, headerRules, false);
  }

  /**
   * Read one header for a {@link BlockHeader} summary: identical parsing and validation to {@link
   * #read}, but without retaining the {@code bodyBytes} and {@code announcementRaw} copies (a
   * summary names the body by hash, never by bytes).
   *
   * @param eraIndex {@link BlockHeader#CONWAY_ERA} or {@link BlockHeader#DIJKSTRA_ERA}
   * @throws CborException on any byte sequence the Haskell decoder of this process's generation
   *     refuses
   */
  public static Header readForSummary(CborReader source, int eraIndex) {
    return read(source, eraIndex, rules, true);
  }

  private static Header read(CborReader source, int eraIndex, Rules headerRules, boolean summary) {
    boolean dijkstra = eraIndex == Era.DIJKSTRA.telescopeIndex();
    boolean leiosRules = isLeiosRules(headerRules);
    // Under w41 a Dijkstra header is the ledger's Leios.Header (Leios/BlockHeader.hs:308-344 at
    // 505fa722), not the w36 consensus header type.
    boolean leiosHeader = dijkstra && leiosRules;
    int v = decoderVersion(eraIndex);
    StrictCborReader s = new StrictCborReader(source);
    long headerStart = source.position();

    // The outer header.
    boolean headerIndefinite = false;
    if (dijkstra && !leiosRules) {
      long n = source.readArrayHeader();
      if (n != 2 && !(n < 0 && source.tryReadBreak())) {
        throw new CborException("header must be [header_body, body_signature]");
      }
    } else {
      headerIndefinite = s.readRecordHeader(2); // decodeRecordNamed "HeaderRaw" (const 2)
    }

    long bodyStart = source.position();
    boolean bodyIndefinite = false;
    boolean twelve = false;
    long bodyFields = source.readArrayHeader();
    if (leiosRules) {
      // decodeRecordNamed "HeaderBody": const 10 for Praos.Header (Conway), const 12 for
      // Leios.Header (Dijkstra). Definite with exactly that count, or indefinite and then exactly
      // that many items before the break (readRecordEnd below).
      int expected = dijkstra ? LEIOS_FIELDS : PRAOS_FIELDS;
      if (bodyFields >= 0 && bodyFields != expected) {
        throw new CborException(
            "header_body must have " + expected + " fields under rc-2026w41, got " + bodyFields);
      }
      bodyIndefinite = bodyFields < 0;
      twelve = dijkstra;
    } else if (bodyFields < 0) {
      // decodeRecordNamed's indefinite form, with exactly 10 items then the break. The consensus
      // decoder of the Leios node is definite-only ("TODO: support indef length lists").
      if (dijkstra) {
        throw new CborException("an indefinite-length header_body is not decoded in Dijkstra");
      }
      bodyIndefinite = true;
    } else if (bodyFields == LEIOS_FIELDS) {
      twelve = true;
    } else if (bodyFields != PRAOS_FIELDS) {
      throw new CborException(
          "header_body must have "
              + PRAOS_FIELDS
              + " or "
              + LEIOS_FIELDS
              + " fields, got "
              + bodyFields);
    }

    long blockNo = source.readUInt();
    long slot = source.readUInt();
    byte[] prevHash;
    if (source.peekMajorType() == 7) {
      source.readNull();
      prevHash = new byte[0];
    } else {
      prevHash = s.readFixedBytes(HASH_SIZE, v, "prev_hash");
    }
    byte[] issuer = s.readFixedBytes(32, v, "issuer_vkey");
    byte[] vrfVkey = s.readFixedBytes(32, v, "vrf_vkey");

    // vrf_result = [output, proof]
    boolean vrfIndefinite = false;
    if (v >= TxPartGrammar.RECORD_FIELDS_INSIDE_VERSION) {
      vrfIndefinite = s.readRecordHeader(2);
    } else {
      s.readArrayHeaderExact(2); // enforceSize "CertifiedVRF" 2: definite only below version 12
    }
    byte[] vrfOutput =
        v >= TxPartGrammar.RECORD_FIELDS_INSIDE_VERSION
            ? s.readFixedBytes(VRF_OUTPUT_SIZE_FROM_12, v, "vrf output")
            : s.readBytes(v);
    byte[] vrfProof = s.readFixedBytes(Vrf.PROOF_SIZE, v, "vrf proof");
    s.readRecordEnd(vrfIndefinite);

    long bodySize = s.readUInt32Exact();
    byte[] bodyHash = s.readFixedBytes(HASH_SIZE, v, "block_body_hash");

    boolean ocertIndefinite = s.readRecordHeader(4);
    byte[] hotVkey = s.readFixedBytes(Sum6Kes.VERIFICATION_KEY_SIZE, v, "hot_vkey");
    long counter = source.readUInt();
    long kesPeriod = source.readUInt();
    byte[] sigma = s.readFixedBytes(Ed25519.SIGNATURE_SIZE, v, "ocert sigma");
    s.readRecordEnd(ocertIndefinite);

    // protocol_version, or under w41 in Dijkstra header_version_info: two Word32, and only the
    // ProtVer major is a Version bounded by MaxVersion.
    boolean versionIndefinite = s.readRecordHeader(2);
    long major = s.readUInt32Exact();
    if (!leiosHeader && major > MAX_PROTOCOL_MAJOR) {
      throw new CborException(
          "protocol major " + major + " is above the maximum version " + MAX_PROTOCOL_MAJOR);
    }
    long minor = s.readUInt32Exact();
    s.readRecordEnd(versionIndefinite);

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
        if (leiosHeader) {
          // decodeRecordNamed "EbReferencesAnnouncement" (const 2): a SafeHash, which is
          // PackedBytes 32 over the versioned decodeBytes, and a Word32.
          boolean annIndefinite = s.readRecordHeader(2);
          announcedHash = s.readFixedBytes(HASH_SIZE, v, "eb_references_announcement hash");
          announcedSize = s.readUInt32Exact();
          s.readRecordEnd(annIndefinite);
        } else {
          s.readArrayHeaderExact(2); // enforceSize "EbAnnouncement" 2
          // The hash is read with plain cborg decodeBytes: definite at every version, any length.
          announcedHash = CborSegments.bytes(source.readByteStringDefinite());
          announcedSize = s.readUInt32Exact();
        }
        announcementRaw = summary ? null : source.copyBytes(annStart, source.position());
      }
    }
    s.readRecordEnd(bodyIndefinite);
    byte[] bodyBytes = summary ? null : source.copyBytes(bodyStart, source.position());

    byte[] signature = s.readFixedBytes(Sum6Kes.SIGNATURE_SIZE, v, "body_signature");
    s.readRecordEnd(headerIndefinite);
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
        sigma,
        major,
        minor,
        twelve,
        certified,
        announcedHash,
        announcedSize,
        announcementRaw,
        signature,
        leiosHeader);
  }

  /**
   * The leios-main Dijkstra header hash: Blake2b-256 over the original {@code header_body} bytes
   * followed by the raw KES signature (cardano-ledger {@code 40ab7c15} {@code Hash only header body
   * and signature}: {@code originalBytes (headerBody h) <> rawEncodeFixedSized (KES.getSig
   * headerSig)}). The body's bytes are the verbatim {@link Header#bodyBytes} (memoised upstream,
   * received as-is here); the signature is the decoded fixed-size bytes ({@link
   * Header#kesSignature}), which is what {@code rawEncodeFixedSized} re-encodes. Applies to the
   * Leios header at protocol version 12+, i.e. exactly under {@link Rules#W49}.
   */
  public static byte[] w49DijkstraHeaderHash(byte[] headerBodyBytes, byte[] kesSignature) {
    byte[] preimage = new byte[headerBodyBytes.length + kesSignature.length];
    System.arraycopy(headerBodyBytes, 0, preimage, 0, headerBodyBytes.length);
    System.arraycopy(kesSignature, 0, preimage, headerBodyBytes.length, kesSignature.length);
    return Blake2b.hash256(preimage);
  }

  /**
   * Whether the header at the start of {@code header} carries the 12-field Leios {@code
   * header_body}: reads only the two leading array heads (and the {@code 9f ff} prefix of the outer
   * form a Dijkstra header may take). {@code false} for anything that is not a Dijkstra header
   * shape.
   */
  public static boolean hasLeiosExtension(CborReader header) {
    long n = header.readArrayHeader();
    if (n != 2 && !(n < 0 && header.tryReadBreak())) {
      return false;
    }
    return header.readArrayHeader() == LEIOS_FIELDS;
  }
}
