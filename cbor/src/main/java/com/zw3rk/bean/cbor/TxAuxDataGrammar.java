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
package com.zw3rk.bean.cbor;

import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;

/**
 * The grammar of a transaction's {@code auxiliary_data} item, as cardano-ledger's decoder accepts
 * it — the aux-slot rule of {@link TxEnvelope#read} (WS73, ENV-SECURITY V11).
 *
 * <p>Upstream (cardano-ledger {@code a8202cd7f3}; the aux decoder is byte-identical at the Leios
 * pin {@code d93c6546}): {@code DecCBOR (Annotator (AlonzoTxAuxDataRaw era))}, {@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:210-300}, dispatched by {@code
 * decodeTxAuxDataByTokenType} ({@code :302-313}):
 *
 * <ul>
 *   <li>a <b>map</b> is Shelley metadata, {@code Map Word64 Metadatum};
 *   <li>a <b>list</b> is the {@code [metadata, [native_script]]} record — version 12 {@code
 *       decodeRecordNamed ... (const 2)} ({@code :253-257}); before 12 {@code RecD} ({@code
 *       :245-252}), whose header and break are read before the fields ({@code
 *       Decoding/Coders.hs:482}), so there an indefinite record is {@code 9f ff <metadata>
 *       <scripts>} and {@code 9f <metadata> <scripts> ff} is refused (WS75);
 *   <li>a <b>tag</b> must be 259 over a sparse map: key 0 metadata, 1 native scripts, 2..5 Plutus
 *       V1..V4 script lists, each language behind {@code guardPlutus} ({@code :258-300}); a
 *       duplicate or unknown key fails ({@code Decoding/Coders.hs:565-572}, {@code
 *       Decoding/Decoder.hs:1267-1273});
 *   <li>anything else fails ({@code "Failed to decode AlonzoTxAuxData"}, {@code :313}).
 * </ul>
 *
 * <p>Metadata ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:154-240}): a map
 * (definite or indefinite) whose keys are unsigned integers ({@code decodeWord64}) without
 * duplicates ({@code decodeMap} from version 9, {@code Decoder.hs:805-811}); a metadatum is an
 * integer of major type 0 or 1 (no bignum tag), a byte string or a text string of at most 64 bytes
 * (definite, or indefinite with definite chunks, each text chunk valid UTF-8), a list, or a map.
 *
 * <p>Native scripts: Conway's {@code Timelock} record-sum, tags 0..5 ({@code
 * eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:235-245}); Dijkstra adds tag 6, a
 * credential ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:291-315} at {@code
 * d93c6546}). A key or script hash is exactly 28 bytes ({@code packByteString},
 * cardano-crypto-class 2.5.1.0 {@code PackedBytes/Internal.hs:375-381}); an m-of-n count is an
 * {@code Int}; a slot is a {@code Word64}.
 *
 * <p>The decoder version is the era's ({@code eraProtVerLow}, {@code Core/Era.hs:259-260}): 9 for a
 * Conway transaction, 12 for Dijkstra. Version 12 additionally accepts indefinite byte strings for
 * hashes and Plutus scripts ({@code decodeBytes}/{@code decodeByteArray}, {@code
 * Decoder.hs:358-363, :1379-1385}), native-script tag 6, Plutus V4 (key 5, {@code
 * Plutus/Language.hs:643-651}). The indefinite {@code [metadata, scripts]} record is framed
 * differently by the two versions: version 9 accepts {@code 9f ff <metadata> <scripts>} and refuses
 * {@code 9f <metadata> <scripts> ff}, version 12 the reverse. So neither version accepts every aux
 * item the other does. Owner decision 2026-10-01 (WS75): replicate both exactly, per version (this
 * replaces WS73's refusal of the version-9 form at every version).
 *
 * <p>Nesting is walked with explicit stacks, so a deeply nested metadatum or native script (the
 * transaction size is the only bound upstream) cannot exhaust the Java stack.
 */
final class TxAuxDataGrammar {

  private TxAuxDataGrammar() {}

  private static final int MAX_METADATUM_BYTES = 64;

  /** The Shelley decoder version: the last one that reads a metadatum string of any length. */
  private static final int SHELLEY_DECODER_VERSION = 2;
  private static final int HASH_BYTES = 28;
  private static final int TAG_ALONZO_AUX_DATA = 259;
  private static final BigInteger INT_MIN = BigInteger.valueOf(Long.MIN_VALUE);
  private static final BigInteger INT_MAX = BigInteger.valueOf(Long.MAX_VALUE);

  /**
   * Read one auxiliary-data item at {@code r}'s cursor, as upstream's decoder at {@code version}
   * reads it, leaving the cursor just past it. {@code src} is the array {@code r} reads, from
   * offset 0. Throws {@link CborException} when upstream's decoder would fail.
   */
  static void read(CborReader r, byte[] src, int version) {
    switch (r.peekMajorType()) {
      case 5 -> metadata(r, src, version);
      case 4 -> record(r, src, version);
      case 6 -> alonzo(r, src, version);
      default ->
          throw new CborException(
              "auxiliary_data is neither a map, a list nor a tag (Failed to decode"
                  + " AlonzoTxAuxData)");
    }
  }

  /**
   * The {@code guardPlutus} gate for tag-259 Plutus script entries ({@code
   * Alonzo/TxAuxData.hs:277-321}): key 2 (PlutusV1) needs decoder version 5 (Alonzo), key 3
   * (PlutusV2) version 7 (Babbage), key 4 (PlutusV3) version 9 (Conway), key 5 (PlutusV4) version
   * 12 (Dijkstra). Package-visible: the transaction-part walk applies the same gate to a block's
   * auxiliary-data Plutus entries ({@link TxPartGrammar}).
   */
  static void guardPlutusAuxKey(int key, int version) throws CborException {
    int minVersion =
        switch (key) {
          case 2 -> 5; // PlutusV1 (Alonzo)
          case 3 -> 7; // PlutusV2 (Babbage)
          case 4 -> TxEnvelope.CONWAY_DECODER_VERSION; // PlutusV3 (Conway, 9)
          case 5 -> TxEnvelope.DIJKSTRA_DECODER_VERSION; // PlutusV4 (Dijkstra, 12)
          default -> 0;
        };
    if (version < minVersion) {
      throw new CborException(
          "PlutusV"
              + (key - 1)
              + " is not supported until major protocol version "
              + minVersion
              + " (guardPlutus)");
    }
  }

  /**
   * {@code [metadata, [native_script]]}: the Allegra/Mary form. Before version 12 a {@code RecD}
   * record: an indefinite header must be followed by the break at once and the two fields come
   * after it ({@code 9f ff <metadata> <scripts>}); from 12 the fields sit inside and the break
   * follows them.
   */
  private static void record(CborReader r, byte[] src, int version) {
    long n = r.readArrayHeader();
    if (n >= 0 && n != 2) {
      throw new CborException("auxiliary_data record has " + n + " fields; expected 2");
    }
    boolean headerFirst = version < TxEnvelope.DIJKSTRA_DECODER_VERSION;
    if (n < 0 && headerFirst && !r.tryReadBreak()) {
      throw new CborException(
          "Excess terms in array: before decoder version 12 the auxiliary_data record [metadata,"
              + " scripts] reads its break before its fields (RecD)");
    }
    metadata(r, src, version);
    nativeScripts(r, version);
    if (n < 0 && !headerFirst && !r.tryReadBreak()) {
      throw new CborException("excess terms in the auxiliary_data record");
    }
  }

  /** Tag 259 over the sparse map {@code {? 0: metadata, ? 1: scripts, ? 2..5: plutus}}. */
  private static void alonzo(CborReader r, byte[] src, int version) {
    long tag = r.readTag();
    if (tag != TAG_ALONZO_AUX_DATA) {
      throw new CborException(
          "auxiliary_data tag must be 259, found " + Long.toUnsignedString(tag));
    }
    long n = r.readMapHeader();
    boolean[] seen = new boolean[6];
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      long key = word(r, "auxiliary_data field key");
      if (key < 0 || key > 5) {
        throw new CborException("unknown auxiliary_data field key " + Long.toUnsignedString(key));
      }
      if (seen[(int) key]) {
        throw new CborException("duplicate auxiliary_data field key " + key);
      }
      seen[(int) key] = true;
      switch ((int) key) {
        case 0 -> metadata(r, src, version);
        case 1 -> nativeScripts(r, version);
        case 2, 3, 4, 5 -> {
          guardPlutusAuxKey((int) key, version);
          plutusScripts(r, version);
        }
        default -> plutusScripts(r, version); // unreachable: keys are validated to 0..5 above
      }
    }
  }

  /**
   * {@code Map Word64 Metadatum}: duplicate labels fail from decoder version 9 ({@code decodeMap}
   * at {@code Decoding/Decoder.hs:805-811}); below 9 the last pair wins ({@code IntMap.fromList}).
   */
  private static void metadata(CborReader r, byte[] src, int version) {
    long n = r.readMapHeader();
    Set<Long> labels =
        (version >= TxEnvelope.CONWAY_DECODER_VERSION && n != 0) ? new HashSet<>() : null;
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      long label = word(r, "metadata label");
      if (labels != null && !labels.add(label)) {
        throw new CborException("duplicate metadata label " + Long.toUnsignedString(label));
      }
      metadatum(r, src, version > SHELLEY_DECODER_VERSION);
    }
  }

  /**
   * One metadatum, nested lists and maps walked with an explicit stack. A frame is {@code
   * {remaining, isMap, itemsRead}}; {@code remaining < 0} is indefinite. In an indefinite map the
   * break may only stand where a key would ({@code decodeMapIndefLen}).
   *
   * <p>{@code checkSizes} is upstream's {@code dv > natVersion @2} (cardano-ledger {@code
   * 9df9f98c}, {@code cardano-ledger-core/.../Metadata.hs:154-185}, ZD111): the 64-byte bound on a
   * byte string or text is enforced from decoder version 3 (Allegra); the Shelley decoder (2)
   * reads any length.
   */
  private static void metadatum(CborReader r, byte[] src, boolean checkSizes) {
    Deque<long[]> frames = null;
    while (true) {
      switch (r.peekMajorType()) {
        case 0, 1 -> r.skipValue(); // any width, discarded; tags 2/3 (bignums) are major 6
        case 2 -> {
          // Walk definite or indefinite chunks without materialising a concatenated copy;
          // fail as soon as the total exceeds 64 (readByteStringLength never allocates).
          long size = r.readByteStringLength();
          if (checkSizes && size > MAX_METADATUM_BYTES) {
            // The TX-21 wording (ConwayTx.requireValidMetadata), now raised at decode as upstream.
            throw new CborException(
                "metadatum byte string " + size + " > " + MAX_METADATUM_BYTES + " bytes");
          }
        }
        case 3 -> text(r, src, checkSizes);
        case 4 -> {
          if (frames == null) {
            frames = new ArrayDeque<>();
          }
          frames.push(new long[] {r.readArrayHeader(), 0, 0});
        }
        case 5 -> {
          long pairs = r.readMapHeader();
          if (pairs > Long.MAX_VALUE / 2) {
            throw new CborException("metadatum map count exceeds the supported range");
          }
          if (frames == null) {
            frames = new ArrayDeque<>();
          }
          frames.push(new long[] {pairs < 0 ? -1 : pairs * 2, 1, 0});
        }
        default -> throw new CborException("unsupported token in a metadatum");
      }
      if (frames == null) {
        return;
      }
      // Close every finished container; stop where the next item is due.
      while (true) {
        long[] f = frames.peek();
        if (f == null) {
          return;
        }
        if (f[0] == 0) {
          frames.pop();
          continue;
        }
        if (f[0] < 0 && r.atBreak()) {
          if (f[1] == 1 && (f[2] & 1) == 1) {
            throw new CborException("indefinite metadatum map ends after a key");
          }
          r.tryReadBreak();
          frames.pop();
          continue;
        }
        if (f[0] > 0) {
          f[0]--;
        }
        f[2]++;
        break;
      }
    }
  }

  /**
   * A metadatum text string: definite, or indefinite with definite chunks; each chunk must be valid
   * UTF-8 on its own ({@code decodeStringIndefLen} decodes every chunk with {@code
   * decodeStringDefinite}); the total is at most 64 bytes.
   */
  private static void text(CborReader r, byte[] src, boolean checkSizes) {
    long start = r.position();
    long total;
    if ((src[(int) start] & 0xFF) == 0x7F) {
      // skipValue checks every chunk is a definite text string (RFC 8949 3.2.3); walk them again
      // to check each one's UTF-8 on its own.
      r.skipValue();
      CborReader chunks = new CborReader(MemorySegment.ofArray(src), start + 1, r.position());
      total = 0;
      while (!chunks.tryReadBreak()) {
        total += utf8Chunk(chunks, src);
      }
    } else {
      total = utf8Chunk(r, src);
    }
    if (checkSizes && total > MAX_METADATUM_BYTES) {
      throw new CborException(
          "metadatum text string " + total + " > " + MAX_METADATUM_BYTES + " bytes");
    }
  }

  /**
   * One UTF-8 decoder per thread: a fresh {@code CharsetDecoder} per chunk costs an allocation and
   * its internal state on every metadatum string. {@code CharsetDecoder.decode(ByteBuffer)} resets
   * the decoder automatically, so sharing is safe.
   */
  private static final ThreadLocal<java.nio.charset.CharsetDecoder> UTF8_DECODER =
      ThreadLocal.withInitial(
          () ->
              StandardCharsets.UTF_8
                  .newDecoder()
                  .onMalformedInput(CodingErrorAction.REPORT)
                  .onUnmappableCharacter(CodingErrorAction.REPORT));

  /** Consume one definite text string, check it is valid UTF-8, return its length in bytes. */
  private static long utf8Chunk(CborReader r, byte[] src) {
    long start = r.position();
    r.skipValue();
    long end = r.position();
    int headerBytes =
        switch (src[(int) start] & 0x1F) {
          case 24 -> 2;
          case 25 -> 3;
          case 26 -> 5;
          case 27 -> 9;
          default -> 1;
        };
    int from = (int) start + headerBytes;
    int length = (int) end - from;
    try {
      UTF8_DECODER.get().decode(ByteBuffer.wrap(src, from, length));
    } catch (CharacterCodingException e) {
      throw new CborException("metadatum text is not valid UTF-8");
    }
    return length;
  }

  /**
   * A list (definite or indefinite) of Plutus script byte strings.
   *
   * <p>Package-visible: the transaction-part walk reads a block's tag-259 auxiliary-data Plutus
   * script entries (keys 2..5) through it ({@link TxPartGrammar}), so the rule is the same on the
   * wire and in a block, as {@link #nativeScripts} is for native scripts.
   */
  static void plutusScripts(CborReader r, int version) {
    long n = r.readArrayHeader();
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      bytes(r, version, "a Plutus script");
    }
  }

  /**
   * A list of native scripts, each the era's record-sum, walked with an explicit stack. A {@code
   * LIST} frame counts the scripts left ({@code < 0}: indefinite); a {@code CLOSE} frame checks the
   * record a nested script list belongs to once that list ends ({@code decodeRecordSum}: a definite
   * header must equal the record size, an indefinite one must end on the break).
   *
   * <p>Package-visible: the transaction-part walk reads the scripts of a block's auxiliary data
   * through it ({@link TxPartGrammar}), so the rule is the same on the wire and in a block. It
   * reads {@code r} only, at any offset.
   */
  static void nativeScripts(CborReader r, int version) {
    scripts(r, version, r.readArrayHeader());
  }

  /**
   * One native script filling all of {@code script}: the era's record-sum at decoder {@code
   * version}, nothing after it ({@code Allegra/Scripts.hs:235-245} at {@code a8202cd7f3}; tag 6, a
   * credential, from version 12, {@code Dijkstra/Scripts.hs:291-315} at {@code d93c6546}). Throws
   * {@link CborException} when upstream's decoder would fail.
   */
  static void nativeScript(byte[] script, int version) {
    CborReader r = new CborReader(MemorySegment.ofArray(script));
    scripts(r, version, 1);
    if (r.hasRemaining()) {
      throw new CborException("bytes after the native script (leftover bytes)");
    }
  }

  /**
   * The content of a {@code script_ref} ({@code #6.24} already peeled): one {@code [type, script]}
   * record-sum of exactly two fields, nothing after it, read at decoder {@code version} as {@code
   * decodeCIC "Script"} reads it (cardano-ledger {@code a8202cd7f3}, {@code
   * eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:640, :657-660, :769-776}; leftover bytes
   * are {@code DecoderErrorLeftover}, {@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/
   * Decoding.hs:120-126, :177-178}; {@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs:
   * 695-702, :728-759}). Type 0 is one native script; types 1..3 are a Plutus byte string (definite
   * below 12), except type 3 (Plutus V3) needs decoder version 9: {@code
   * ledgerLanguageIntroducedIn} is Chang for V3 ({@code SerialisedScript.hs:256-259}), so a Babbage
   * (7/8) block refuses it; type 4 (Plutus V4) exists from 12 only ({@code
   * Conway/Scripts.hs:100-105}, {@code Dijkstra/Scripts.hs:471-476} at {@code d93c6546}); any other
   * type fails ({@code Invalid n}). Throws {@link CborException} when upstream's decoder would
   * fail.
   */
  static void scriptRefPayload(byte[] payload, int version) {
    scriptRefPayload(MemorySegment.ofArray(payload), version);
  }

  static void scriptRefPayload(MemorySegment payload, int version) {
    CborReader r = new CborReader(payload);
    if (!r.hasRemaining() || r.peekMajorType() != 4) {
      throw new CborException("script_ref content is not a [type, script] record");
    }
    long declared = r.readArrayHeader();
    long type = word(r, "script type");
    if (type == 3 && version < TxEnvelope.CONWAY_DECODER_VERSION) {
      // ledgerLanguageIntroducedIn PlutusV3 is Chang (protocol major 9,
      // SerialisedScript.hs:256-259): a Babbage (7/8) decoder has no V3 arm, so a V3 script_ref
      // on such a block fails the decode instead of judging well-formed.
      throw new CborException(
          "PlutusV3 is not supported before major protocol version 9"
              + " (ledgerLanguageIntroducedIn)");
    }
    if (type == 0) {
      scripts(r, version, 1);
    } else if ((type >= 1 && type <= 3)
        || (type == 4 && version >= TxEnvelope.DIJKSTRA_DECODER_VERSION)) {
      bytes(r, version, "a Plutus script");
    } else {
      throw new CborException("unknown script type " + Long.toUnsignedString(type));
    }
    closeRecord(r, declared, 2);
    if (r.hasRemaining()) {
      throw new CborException("script_ref content has bytes after the script (leftover bytes)");
    }
  }

  private static void scripts(CborReader r, int version, long count) {
    final long list = 0;
    final long close = 1;
    Deque<long[]> frames = new ArrayDeque<>();
    frames.push(new long[] {list, count});
    while (!frames.isEmpty()) {
      long[] f = frames.peek();
      if (f[0] == close) {
        frames.pop();
        closeRecord(r, f[1], f[2]);
        continue;
      }
      if (f[1] == 0 || (f[1] < 0 && r.tryReadBreak())) {
        frames.pop();
        continue;
      }
      if (f[1] > 0) {
        f[1]--;
      }
      long declared = r.readArrayHeader();
      long tag = word(r, "native script tag");
      if (tag == 0) { // RequireSignature keyhash
        hash(r, version);
        closeRecord(r, declared, 2);
      } else if (tag == 1 || tag == 2) { // RequireAllOf / RequireAnyOf [scripts]
        frames.push(new long[] {close, declared, 2});
        frames.push(new long[] {list, r.readArrayHeader()});
      } else if (tag == 3) { // RequireMOf int [scripts]
        BigInteger m = r.peekMajorType() <= 1 ? r.readBigInteger() : null;
        if (m == null || m.compareTo(INT_MIN) < 0 || m.compareTo(INT_MAX) > 0) {
          throw new CborException("native script m-of-n count is not an Int");
        }
        frames.push(new long[] {close, declared, 3});
        frames.push(new long[] {list, r.readArrayHeader()});
      } else if (tag == 4 || tag == 5) { // TimeStart / TimeExpire slot
        word(r, "native script slot");
        closeRecord(r, declared, 2);
      } else if (tag == 6 && version >= TxEnvelope.DIJKSTRA_DECODER_VERSION) {
        credential(r, version); // Dijkstra RequireGuard
        closeRecord(r, declared, 2);
      } else {
        throw new CborException("unknown native script tag " + Long.toUnsignedString(tag));
      }
    }
  }

  /** {@code [0, keyhash] / [1, scripthash]} ({@code Credential.hs:336-343}, version 12). */
  private static void credential(CborReader r, int version) {
    long declared = r.readArrayHeader();
    long tag = word(r, "credential tag");
    if (tag != 0 && tag != 1) {
      throw new CborException("unknown credential tag " + Long.toUnsignedString(tag));
    }
    hash(r, version);
    closeRecord(r, declared, 2);
  }

  private static void closeRecord(CborReader r, long declared, long size) {
    if (declared >= 0 ? declared != size : !r.tryReadBreak()) {
      throw new CborException(
          "record-sum size mismatch: declared "
              + (declared < 0 ? "indefinite" : Long.toString(declared))
              + ", decoded "
              + size);
    }
  }

  /** A 28-byte hash. */
  private static void hash(CborReader r, int version) {
    if (bytes(r, version, "a hash") != HASH_BYTES) {
      throw new CborException("a key or script hash must be 28 bytes");
    }
  }

  /**
   * A byte string: definite only before version 12 ({@code decodeBytesDefinite}); definite or
   * indefinite from 12 ({@code decodeBytesDefOrIndef}) unless cardano-ledger #6326 is armed ({@link
   * TxPartGrammar#refusesChunkedStrings}). Returns its length.
   */
  private static long bytes(CborReader r, int version, String what) {
    if (r.peekMajorType() != 2) {
      throw new CborException(what + " must be a byte string");
    }
    if (TxPartGrammar.refusesChunkedStrings(version) && r.atIndefiniteStringHead()) {
      throw new CborException(
          what
              + " must be a definite byte string (below decoder version 12, and at every version"
              + " under cardano-ledger #6326)");
    }
    // From version 12 an indefinite byte string walks its chunks without allocating a
    // concatenated copy; the definite form advances without even slicing.
    return r.readByteStringLength();
  }

  /** An unsigned integer of any width ({@code decodeWord} / {@code decodeWord64}). */
  private static long word(CborReader r, String what) {
    if (r.peekMajorType() != 0) {
      throw new CborException(what + " must be an unsigned integer");
    }
    return r.readUInt();
  }
}
