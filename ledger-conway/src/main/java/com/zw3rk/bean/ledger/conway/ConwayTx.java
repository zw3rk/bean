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
package com.zw3rk.bean.ledger.conway;

import static com.zw3rk.bean.cbor.CborSegments.bytes;
import static com.zw3rk.bean.cbor.StrictCborReader.forEachItem;
import static com.zw3rk.bean.ledger.conway.ConwayCbor.forEachMapEntryNoDuplicateKeys;
import static com.zw3rk.bean.ledger.conway.ConwayCbor.forEachSetItem;
import static com.zw3rk.bean.ledger.conway.ConwayCbor.readCredential;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.BytesKey;
import com.zw3rk.bean.crypto.pq.PqSignatures;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Decoders for Conway transactions and witness sets, from the raw block body segments. Verified
 * against conway.cddl:
 *
 * <pre>
 *   transaction_body = { 0: set&lt;input&gt;, 1: [output], 2: coin(fee), ? ... }
 *   transaction_input = [ tx_id, index ]
 *   transaction_output = [addr, value, ?datum] / { 0:addr, 1:value, ? ... }
 *   value = coin / [coin, multiasset]
 *   transaction_witness_set = { ? 0: [ [vkey, signature] ], ? ... }
 * </pre>
 *
 * The transaction id is Blake2b-256 of the canonical transaction_body bytes. Certificates,
 * withdrawals, mint, datums and non-vkey witnesses are skipped for M2 phase-1 (multi-asset values
 * are flagged but not enumerated).
 */
public final class ConwayTx {

  private ConwayTx() {}

  /**
   * A decoded standalone transaction — the wire/submission form {@code transaction =
   * [transaction_body, transaction_witness_set, bool valid, auxiliary_data / null]} (conway.cddl),
   * as opposed to the parallel-array layout inside a block. The raw CBOR of each part is preserved
   * so the forge can splice it into a block body byte-for-byte (no re-encoding). {@code
   * rawAuxiliaryData} is {@code null} when the transaction carries none.
   */
  public record DecodedTransaction(
      Transaction body,
      WitnessSet witnessSet,
      byte[] rawBody,
      byte[] rawWitnessSet,
      byte[] rawAuxiliaryData,
      boolean valid) {}

  /**
   * The standalone Conway transaction {@code [transaction_body, transaction_witness_set, bool
   * valid, auxiliary_data / null]} as a definite four-element array over the <b>retained</b> parts
   * of {@code t} (cardano-ledger {@code a8202cd7f3} {@code Alonzo/Tx.hs:496-503}, {@code
   * toCBORForMempoolSubmission}: the body, the witness set and the auxiliary data are memoised, the
   * flag is written, {@code encodeNullStrictMaybe} for the auxiliary data). It is {@link
   * TxEnvelope#conway}, the one writer of this envelope. Never a hash input and never on the
   * forwarding or forge path: the transaction id and every other hash stay on the retained parts,
   * and the forge assembles block segments from them ({@code BlockForge.assembleBlock}).
   */
  public static byte[] encodeTransaction(DecodedTransaction t) {
    return TxEnvelope.conway(t.rawBody(), t.rawWitnessSet(), t.valid(), t.rawAuxiliaryData());
  }

  /**
   * Decode a standalone Conway transaction (as submitted over TxSubmission2 or by a client),
   * preserving each part's raw bytes. The decoded body/witnesses drive validation; the raw bytes
   * drive byte-for-byte block inclusion.
   */
  public static DecodedTransaction decodeTransaction(byte[] txCbor) {
    // Conway era (PV 9–11): a present redeemer container must be non-empty; the list form stays.
    // The aux slot is typed era-neutrally (decoder version 12, which accepts every aux item
    // version 9 does): this entry serves era-unknown callers and the Leios EB folds, whose closure
    // transactions upstream decodes at version 12 (WS73).
    // Governance is read by the Dijkstra (decoder version 12) rules: the caller does not know the
    // era, and the Leios EB folds decode a Dijkstra tip's closure transactions here. Both upstream
    // revisions read a Dijkstra hard_fork_initiation minor as a Word32 with major <= 13
    // (BaseTypes.hs:253-263, Procedures.hs:940/:956, Era.hs:140-141 at the pin). The major bound is
    // 13 at every version (Governance.Rules.verdict, union rule); the minor is NOT the widest: a
    // Conway transaction's minor is a Natural (conway-1.22.1.0 BaseTypes.hs:240-247), which only
    // decodeConwayTransaction and decodeTransaction(tx, major) read.
    return decode(9, TxEnvelope.read(txCbor), TxEnvelope.DIJKSTRA_DECODER_VERSION);
  }

  /**
   * As {@link #decodeTransaction(byte[])}, over an already-split envelope: the caller (a block or
   * mempool path holding {@code TxEnvelope.Parts}) skips the re-split and the witness/aux copies
   * and goes straight to the typed decode.
   */
  public static DecodedTransaction decodeTransactionParts(TxEnvelope.Parts parts) {
    return decode(9, parts, TxEnvelope.DIJKSTRA_DECODER_VERSION);
  }

  /**
   * As {@link #decodeTransaction(byte[])}, but at {@link TxEnvelope#CONWAY_DECODER_VERSION} (9)
   * rather than that entry's era-neutral (Dijkstra, 12) version — for a caller that already knows
   * the transaction is Conway, not merely "Conway or newer" (WS82). Below version 12 a body or
   * witness-set {@code RecD} record may be framed header-first ({@code 9f ff f1 … fk}); from 12
   * that framing is refused (WS75, D-ENV-RECD-QUIRK). {@link #decodeTransaction(byte[])} always
   * reads at 12, so it wrongly refuses a header-first Conway transaction; this entry reads it as
   * the node's own Conway decoder does. Used by {@code LedgerIndexingProjection}'s strict Conway
   * entries ({@code fromBlockSegments}, {@code fromStandalone}), whose source is Conway by
   * construction (a four-segment block body / four-element standalone envelope), never Dijkstra.
   */
  public static DecodedTransaction decodeConwayTransaction(byte[] txCbor) {
    return decode(
        TxEnvelope.CONWAY_DECODER_VERSION,
        TxEnvelope.read(txCbor, TxEnvelope.CONWAY_DECODER_VERSION),
        TxEnvelope.CONWAY_DECODER_VERSION);
  }

  /**
   * As {@link #decodeTransaction(byte[])}, with the redeemer-container rule for {@code
   * protocolMajor}. From PV 9 a present container must be non-empty, both forms. At PV 12 a non-map
   * container is refused ({@code List encoding of redeemers not supported starting with PV 12}).
   * Below PV 9 neither rule applies, so a historical decoder is not stricter than the network. One
   * parse of the witness bytes — not a second walk.
   *
   * <p>The envelope is read by {@link TxEnvelope#read}, the one grammar every bean envelope reader
   * shares (WS71, D-ENV-CONWAYTX): cardano-ledger {@code a8202cd7f3} {@code Alonzo/Tx.hs:537-553}.
   * The {@code is_valid} flag is present iff the token after the witness set is a bool, the record
   * is 4 with it and 3 without (so both the Conway 4-element and the Dijkstra 3-element form
   * decode, {@code valid = true} when the flag is absent), a definite header must equal that size,
   * an indefinite record must end on the break, and nothing may follow (the node decodes a
   * standalone tx / GenTx with {@code decodeFull}). This reader used the declared count only to
   * decide {@code n >= 4}, so it accepted a definite {@code 85}/{@code 82} header the network
   * refuses (V8) and refused the indefinite record the network accepts. {@code valid = false} is
   * kept as decoded: Conway allows it ({@code :545-549}); the mempool refuses it.
   *
   * <p>The auxiliary-data slot is typed as upstream types it for the era of {@code protocolMajor}
   * (WS73, ENV-SECURITY V11): a Conway-era transaction decodes at version 9, a Dijkstra one at 12
   * ({@code eraProtVerLow}, {@link TxEnvelope#decoderVersionFor}). Mempool admission and its
   * re-decode call this with the tip's major, so bean never admits — and so never relays — an aux
   * item the tip era's nodes cannot decode.
   */
  static DecodedTransaction decodeTransaction(byte[] txCbor, int protocolMajor) {
    int version = TxEnvelope.decoderVersionFor(protocolMajor);
    return decode(protocolMajor, TxEnvelope.read(txCbor, version), version);
  }

  private static DecodedTransaction decode(
      int protocolMajor, TxEnvelope.Parts envelope, int rulesVersion) {
    // The auxiliary-data slot is judged at the tip's major: unknown #6.259 keys are refused at
    // every version, each Plutus script key 2..5 needs the PV that introduced its language, and
    // from PV 12 no key repeats.
    requireValidMetadata(envelope.auxiliaryData(), rulesVersion);
    return new DecodedTransaction(
        decodeBody(
            envelope.body(),
            false,
            BodyLevel.TOP_LEVEL,
            Governance.Rules.verdict(rulesVersion),
            word64RatioTerms(rulesVersion),
            // The era-neutral entries pass 9: the era is unknown there (a Conway transaction may
            // carry tag 0/1), so only a caller that knows it is Dijkstra gets the refusal.
            protocolMajor >= TxEnvelope.DIJKSTRA_DECODER_VERSION,
            ConwayOutputCodec.POST_CONWAY_ADDRESS_VERSION,
            Integer.MAX_VALUE),
        decodeWitnessSet(envelope.witnessSet(), protocolMajor),
        envelope.body(),
        envelope.witnessSet(),
        envelope.auxiliaryData(),
        envelope.valid());
  }

  /**
   * The transaction body's declared {@code auxiliary_data_hash} (tx_body key 7), or {@code null}
   * when the body declares none — for validating it against the carried auxiliary data (TX-12): the
   * auxiliary data must hash (Blake2b-256) to this value, and a body declaring no hash must carry
   * no auxiliary data. A focused scan that reads only key 7 (skipping the rest).
   */
  public static byte[] auxDataHash(byte[] body) {
    CborReader r = bodyReader(body);
    byte[][] hash = {null};
    forEachMapEntryNoDuplicateKeys( // MEDIUM-01: node SparseKeyed rejects a duplicate body key
        r,
        key -> {
          if (key == 7) {
            hash[0] = bytes(r.readByteString());
          } else {
            r.skipValue();
          }
        });
    return hash[0];
  }

  /**
   * The transaction body's declared {@code script_data_hash} (tx_body key 11) — the Blake2b-256
   * "script integrity hash" binding the tx's redeemers, datums, and the language cost-models used,
   * or {@code null} when the body declares none (no Plutus scripts run). A focused scan that reads
   * only key 11 (skipping the rest), mirroring {@link #auxDataHash(byte[])}: the decoded {@link
   * Transaction} does not model this field (M2 phase-1 validation does not need it — phase-2 is
   * deferred), so a downstream read surface (an explorer's per-transaction view, say) re-parses it
   * from the body CBOR on demand rather than widening every {@code Transaction} constructor.
   */
  public static byte[] scriptDataHash(byte[] body) {
    CborReader r = bodyReader(body);
    byte[][] hash = {null};
    forEachMapEntryNoDuplicateKeys( // MEDIUM-01: node SparseKeyed rejects a duplicate body key
        r,
        key -> {
          if (key == 11) {
            hash[0] = bytes(r.readByteString());
          } else {
            r.skipValue();
          }
        });
    return hash[0];
  }

  /**
   * Maximum bytes of a single {@code transaction_metadatum} text/byte-string leaf (.size 0..64).
   */
  private static final int MAX_METADATUM_BYTES = 64;

  /**
   * TX-21: enforce the {@code transaction_metadatum} size rule — every text or byte-string leaf in
   * the transaction's metadata must be at most 64 bytes ({@code text/bytes .size (0..64)} in the
   * Conway CDDL). cardano-node rejects a transaction whose metadata exceeds this, so bean must too
   * or it would admit (and diffuse/forge) a transaction the network rejects. Throws {@link
   * IllegalStateException} on a violation; a no-op when there is no auxiliary data.
   *
   * <p>{@code rawAux} is the transaction's {@code auxiliary_data} CBOR. Only the <em>metadata</em>
   * portion is size-bounded: the native/Plutus scripts that share the auxiliary-data structure
   * carry legitimately larger byte strings, so we walk only the metadata map (Alonzo+ {@code
   * #6.259({0 ==> metadata, …})}; the bare map of Shelley; element 0 of the Allegra {@code
   * [metadata, scripts]} array). The walk is iterative (depth-safe — CBOR-DEPTH) since a metadatum
   * may nest maps/arrays arbitrarily within the transaction size.
   *
   * <p><b>What is not auxiliary data, or not a metadatum, is refused (T1).</b> The rule used to
   * return normally for an item of another shape and for a token it did not know, so a tag around a
   * byte string kept the string from the bound. Upstream reads none of them (cardano-ledger {@code
   * a8202cd7f3}): auxiliary data is a map, a list or a tag, {@code _ -> fail "Failed to decode
   * AlonzoTxAuxData"} ({@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs: 302-313});
   * the tag is 259 over a keyed map ({@code :221-227, :258-260}); and a metadatum is an integer of
   * major type 0 or 1, a byte string, a text string, a list or a map, {@code _ -> decodeError
   * "Unsupported token type"} ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:154-220}), which leaves out a tag (a
   * bignum too), a simple value and a float. {@code cardano-ledger-conway-1.22.1.0} has the same
   * rules ({@code Alonzo/TxAuxData.hs:220-223, :237-248}; {@code Metadata.hs:124-183}).
   */
  public static void requireValidMetadata(byte[] rawAux) {
    requireValidMetadata(rawAux, 0);
  }

  /**
   * As {@link #requireValidMetadata(byte[])}, judging the {@code #6.259} auxiliary-data map keys at
   * {@code protocolMajor}: upstream {@code auxDataMapDecoder} ({@code
   * Alonzo/TxAuxData.hs:226,258-301}) is {@code decodeSparseKeyed "AuxiliaryData"}, which rejects
   * any key outside {@code 0..5}, guards each Plutus script key {@code 2..5} on the protocol major
   * that introduced its language ({@link AuxiliaryDataRules#minMajorForAuxScriptKey}), and rejects
   * a repeated key at PV {@code >= 12} (below it the last value is kept). A {@code protocolMajor}
   * of {@code 0} (the 1-arg overload) applies only the version-independent key-domain check.
   */
  public static void requireValidMetadata(byte[] rawAux, int protocolMajor) {
    if (rawAux == null) {
      return;
    }
    CborReader r =
        new CborReader(
            MemorySegment.ofArray(
                TxPartGrammar.normalize(rawAux, TxPartGrammar.Part.AUXILIARY_DATA)));
    switch (r.peekMajorType()) {
      case 6 -> { // Alonzo+ : #6.259({ 0 ==> metadata, 1 ==> native, 2.. ==> plutus })
        long tag = r.readTag();
        if (tag != 259) {
          throw new IllegalStateException(
              "auxiliary_data tag must be 259, found " + Long.toUnsignedString(tag));
        }
        if (r.peekMajorType() != 5) {
          throw new IllegalStateException(
              "auxiliary_data under tag 259 is not a map (major type " + r.peekMajorType() + ")");
        }
        requireValidAuxMap(r, protocolMajor);
      }
      case 5 -> walkMetadata(r); // Shelley: the bare metadata map
      case 4 -> { // Allegra/Mary: [ metadata, [* native_script] ]
        long n = r.readArrayHeader();
        if (n != 0) {
          walkMetadata(r); // element 0 is the metadata map
        }
      }
      default ->
          throw new IllegalStateException(
              "auxiliary_data is neither a map, a list nor a tag (major type "
                  + r.peekMajorType()
                  + ")");
    }
  }

  /**
   * Walk the {@code #6.259} auxiliary-data map, enforcing the key domain at {@code protocolMajor}:
   * keys are {@code 0..5} ({@code 0} metadata, {@code 1} native scripts, {@code 2..5} Plutus
   * scripts), each Plutus script key gated on the protocol major that introduced its language
   * ({@link AuxiliaryDataRules#minMajorForAuxScriptKey}), and no key repeats (HC7). Only the
   * metadata map (key {@code 0}) is size-bounded ({@link #walkMetadata}); the native scripts (key
   * {@code 1}) carry legitimately larger byte strings and are skipped, while the Plutus script
   * entries (keys {@code 2..5}) must hold a list of byte strings ({@code [PlutusBinary]}, {@code
   * Alonzo/TxAuxData.hs:277-321}).
   */
  private static void requireValidAuxMap(CborReader r, int protocolMajor) {
    // Keys are 0..5 (checked below), so one int bitmask replaces the HashSet: bit k is key k.
    int seenKeys = 0;
    long n = r.readMapHeader();
    boolean indef = n < 0;
    for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
      long key;
      int head = r.peekMajorType();
      if (head == 0) {
        key = r.readUInt();
      } else if (head == 1) {
        key = r.readInt();
      } else {
        throw new CborException("unknown auxiliary_data map key (major type " + head + ")");
      }
      if (key < 0 || key > 5) {
        throw new CborException("unknown auxiliary_data map key " + key);
      }
      if (key >= 2
          && key <= 5
          && protocolMajor > 0
          && protocolMajor < AuxiliaryDataRules.minMajorForAuxScriptKey(key)) {
        throw new CborException(AuxiliaryDataRules.auxScriptKeyMessage(key));
      }
      // HC7: no key repeats, at every version. Below 12 the map is the Coders SparseKeyed engine
      // (TagD 259 $ SparseKeyed, Alonzo/TxAuxData.hs:258-261 at a8202cd7f3, :221-223 at
      // cardano-ledger-conway-1.22.1.0), whose applyField refuses a repeated key unconditionally
      // (Coders.hs:565-571); from 12 decodeSparseKeyed does (Decoder.hs:1267-1276).
      int bit = 1 << (int) key;
      if ((seenKeys & bit) != 0) {
        throw new CborException("duplicate auxiliary_data map key " + key);
      }
      seenKeys |= bit;
      if (key == 0) {
        walkMetadata(r); // the metadata map — size-bounded
      } else if (key >= 2 && key <= 5) {
        // [PlutusBinary]: a list (definite or indefinite) of byte strings
        // (Alonzo/TxAuxData.hs:277-321), as the standalone aux reader reads it.
        long m = r.readArrayHeader();
        for (long j = 0; m < 0 ? !r.tryReadBreak() : j < m; j++) {
          r.readByteString();
        }
      } else {
        r.skipValue(); // native scripts — not size-bounded
      }
    }
  }

  /**
   * Walk the metadata, the {@code {label => metadatum}} map: a map whose every label is an unsigned
   * integer, each value walked by {@link #walkMetadataLeaves}.
   *
   * <p><b>The labels are {@code Word64} (J3).</b> Every form of auxiliary data holds {@code Map
   * Word64 Metadatum} (cardano-ledger {@code a8202cd7f3}: {@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/TxAuxData.hs:52-68}, {@code
   * eras/allegra/impl/src/Cardano/Ledger/Allegra/TxAuxData.hs:82}, {@code
   * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:125, :268-270, :291}), read by {@code
   * decodeMap decCBOR decCBOR} ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:473-475}) whose key
   * decoder is {@code decodeWord64} ({@code DecCBOR.hs:170-172}): major type 0. Metadata that is
   * not a map, and a text, byte-string, negative or container label, fail the decode. {@code
   * cardano-ledger-conway-1.22.1.0} has the same rule ({@code Shelley/TxAuxData.hs:53-69}, {@code
   * DecCBOR.hs:159-161, :405-407}). The walk used to read the labels with the metadatum switch, so
   * any metadatum passed as a label. A map nested in a metadatum is a {@code Metadatum} and keeps
   * keys of any metadatum kind.
   */
  private static void walkMetadata(CborReader r) {
    if (r.peekMajorType() != 5) {
      throw new IllegalStateException(
          "metadata is not a map (major type " + r.peekMajorType() + ")");
    }
    long n = r.readMapHeader();
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      if (r.peekMajorType() != 0) {
        throw new IllegalStateException(
            "metadata label is not an unsigned integer (major type " + r.peekMajorType() + ")");
      }
      r.readUInt();
      walkMetadataLeaves(r);
    }
  }

  /**
   * Walk exactly one metadatum iteratively, asserting every text/byte-string leaf — in keys and
   * values, at any nesting depth — is at most {@link #MAX_METADATUM_BYTES} bytes, and that every
   * token is one a metadatum has (an integer, a string, a list or a map). Frames track items still
   * to read at each container level ({@code [remaining, isMap]}; {@code remaining == -1} is an
   * indefinite container).
   */
  private static void walkMetadataLeaves(CborReader r) {
    // Fast path: a scalar root (integer, bytes, text) or an empty definite container carries no
    // nested leaves — bound it directly without allocating the frame stack. Anything else seeds
    // the root frame with its header already consumed and runs the iterative walk below.
    long[] root;
    switch (r.peekMajorType()) {
      case 0, 1 -> {
        r.skipValue(); // an integer leaf, any width
        return;
      }
      case 2 -> { // byte string leaf
        long len = r.readByteString().byteSize();
        if (len > MAX_METADATUM_BYTES) {
          throw new IllegalStateException(
              "metadatum byte string " + len + " > " + MAX_METADATUM_BYTES + " bytes");
        }
        return;
      }
      case 3 -> { // text string leaf — bounded by its UTF-8 byte length
        int len = r.readTextString().getBytes(StandardCharsets.UTF_8).length;
        if (len > MAX_METADATUM_BYTES) {
          throw new IllegalStateException(
              "metadatum text string " + len + " > " + MAX_METADATUM_BYTES + " bytes");
        }
        return;
      }
      case 4 -> {
        long n = r.readArrayHeader();
        if (n == 0) {
          return; // empty array — no leaves to bound
        }
        root = new long[] {n, 0};
      }
      case 5 -> {
        long n = r.readMapHeader();
        if (n == 0) {
          return; // empty map — no leaves to bound
        }
        root = new long[] {n, 1};
      }
      default -> root = new long[] {1, 0}; // one top-level item: the metadatum
    }
    Deque<long[]> stack = new ArrayDeque<>();
    stack.push(root);
    while (!stack.isEmpty()) {
      long[] top = stack.peek();
      if (top[0] == 0) {
        stack.pop(); // definite container exhausted
        continue;
      }
      boolean isMap = top[1] == 1;
      if (top[0] < 0) { // indefinite container: a break ends it (at a key position for a map)
        if (r.tryReadBreak()) {
          stack.pop();
          continue;
        }
      } else {
        top[0]--; // consume one item (or, for a map, one key+value pair)
      }
      if (isMap) {
        stack.push(new long[] {1, 0}); // the value, read after the key's subtree
      }
      switch (r.peekMajorType()) {
        case 2 -> { // byte string leaf
          long len = r.readByteString().byteSize();
          if (len > MAX_METADATUM_BYTES) {
            throw new IllegalStateException(
                "metadatum byte string " + len + " > " + MAX_METADATUM_BYTES + " bytes");
          }
        }
        case 3 -> { // text string leaf — bounded by its UTF-8 byte length
          int len = r.readTextString().getBytes(StandardCharsets.UTF_8).length;
          if (len > MAX_METADATUM_BYTES) {
            throw new IllegalStateException(
                "metadatum text string " + len + " > " + MAX_METADATUM_BYTES + " bytes");
          }
        }
        case 4 -> { // array metadatum
          long n = r.readArrayHeader();
          if (n != 0) {
            stack.push(new long[] {n, 0});
          }
        }
        case 5 -> { // map metadatum
          long n = r.readMapHeader();
          if (n != 0) {
            stack.push(new long[] {n, 1});
          }
        }
        case 0, 1 -> r.skipValue(); // an integer leaf, any width
        // A tag (a bignum included), a simple value or a float: no metadatum has one
        // (decodeMetadatum, Metadata.hs:219 at a8202cd7f3). Skipping it as a scalar let a tag carry
        // a string past the bound above (T1).
        default ->
            throw new IllegalStateException(
                "unsupported token in a metadatum (major type " + r.peekMajorType() + ")");
      }
    }
  }

  /** Decode the {@code transaction_bodies} block segment into transactions. */
  public static List<Transaction> decodeBodies(byte[] segment) {
    return decodeBodies(segment, false);
  }

  /**
   * Decode a transaction_bodies segment. {@code preConway} selects the value domain: pre-Conway
   * eras (Shelley through Babbage) decoded multi-asset/mint amounts with {@code decodeWord64} and
   * then pruned zeros, so real pre-Conway blocks carry 0-quantity output assets and 0 mint amounts
   * that Conway forbids ({@code positive_coin}/{@code nonZeroInt64}). Pass {@code true} when
   * decoding a pre-Conway block so those zero entries are pruned rather than rejected; the default
   * ({@code false}) is the strict Conway domain bean enforces at the tip.
   */
  public static List<Transaction> decodeBodies(byte[] segment, boolean preConway) {
    return decodeBodies(MemorySegment.ofArray(segment), preConway);
  }

  /**
   * Zero-copy overload of {@link #decodeBodies(byte[], boolean)}: decode a transaction_bodies
   * segment directly off a {@link MemorySegment} (e.g. a chunk slice), avoiding the top-level
   * {@code byte[]} copy of the whole segment. Each body is still materialised once (its bytes are
   * the txid hash input — see {@link #decodeBody}).
   */
  public static List<Transaction> decodeBodies(MemorySegment segment, boolean preConway) {
    return decodeBodies(segment, preConway, ConwayBlockBody.CONWAY_DECODER_VERSION);
  }

  /**
   * As {@link #decodeBodies(MemorySegment, boolean)}, for a block decoded at {@code
   * decoderVersion}: {@link ConwayBlockBody#CONWAY_DECODER_VERSION} for Shelley to Conway, 12 for
   * Dijkstra ({@code TxPartGrammar.decoderVersionOfBlockArm}). The two frame a {@code RecD} record
   * differently, so a Dijkstra body read at the Conway version is refused (WS77).
   */
  public static List<Transaction> decodeBodies(
      MemorySegment segment, boolean preConway, int decoderVersion) {
    CborReader r = new CborReader(segment);
    List<Transaction> txs = new ArrayList<>();
    // WS75: each body ends where the node's decoder ends it (TxPartGrammar), not at a structural
    // item boundary.
    forEachItem(
        r,
        () ->
            txs.add(
                decodeBody(
                    TxPartGrammar.readPart(r, TxPartGrammar.Part.BODY, decoderVersion),
                    preConway,
                    BodyLevel.TOP_LEVEL,
                    decoderVersion)));
    return txs;
  }

  /**
   * D-BODYREQ: which {@code SparseKeyed} {@code requiredFields} list a body is held to.
   *
   * <p>The list is era-stable from Allegra on and Shelley's is a superset of it, so one top-level
   * entry covers every era bean folds (cardano-ledger {@code a8202cd7f3}: Shelley {@code
   * TxBody.hs:138-142} {@code [(0,"inputs"),(1,"outputs"),(2,"fee"),(3,"ttl")]}; Allegra/Mary
   * {@code TxBody.hs:149-153}, Alonzo {@code :484-490}, Babbage {@code :564-571}, Conway {@code
   * :258-265} all {@code [(0,"inputs"),(1,"outputs"),(2,"fee")]}). Only Dijkstra splits the list,
   * and only by dropping the fee.
   */
  public enum BodyLevel {
    /** {@code transaction_body} — keys 0, 1 and 2 are all required. */
    TOP_LEVEL,
    /**
     * Dijkstra's {@code sub_transaction_body} — {@code SSubTx -> [(0,"inputs"),(1,"outputs")]}
     * ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:469-471}). A sub-transaction
     * carries no fee of its own (key 2 is forbidden there by presence), so requiring it would
     * refuse every legal sub-transaction.
     */
    SUB_TRANSACTION
  }

  /** Decode one transaction_body (its raw bytes also give the transaction id) — strict Conway. */
  public static Transaction decodeBody(byte[] body) {
    return decodeBody(body, false);
  }

  /**
   * Decode one transaction_body; {@code preConway} selects the value domain (see {@link
   * #decodeBodies(byte[], boolean)}).
   */
  public static Transaction decodeBody(byte[] body, boolean preConway) {
    return decodeBody(body, preConway, BodyLevel.TOP_LEVEL);
  }

  /**
   * {@link #decodeBody(byte[], boolean)} against an explicit required-field list (D-BODYREQ).
   *
   * <p>This is the re-read of a body that is already admitted or stored (the folds, the
   * projections, the replays): its governance is read by the archive rules ({@link
   * Governance.Rules#LENIENT}), so a fold never drops a transaction the verdict reader accepted and
   * a stored body never throws on a governance field. The verdict readers (wire, mempool, block
   * bodies) pass the decoder version to the overload below.
   */
  public static Transaction decodeBody(byte[] body, boolean preConway, BodyLevel level) {
    return decodeBody(
        body,
        preConway,
        level,
        Governance.Rules.LENIENT,
        false,
        false,
        ConwayOutputCodec.outputAddressVersion(preConway, TxEnvelope.CONWAY_DECODER_VERSION, false),
        Integer.MAX_VALUE);
  }

  /**
   * As {@link #decodeBody(byte[], boolean, BodyLevel)}, the verdict reader of a transaction decoded
   * at {@code decoderVersion}: 9 for every era up to Conway, 12 for Dijkstra ({@code
   * eraProtVerLow}). It reads governance by the verdict rules ({@link Governance.Rules#verdict}),
   * under which a {@code hard_fork_initiation} depends on the era only in its minor version (a
   * {@code Natural} below decoder version 12, a {@code Word32} from it; the major is at most 13 in
   * both). {@code preConway} decides the {@code Url} and {@code DnsName} bound (64 bytes before
   * decoder version 9, else 128).
   *
   * <p>For a pre-Conway body {@code decoderVersion} may be its era's own version (the block arm's,
   * {@code TxPartGrammar.decoderVersionOfBlockArm}: 2 Shelley .. 5 Alonzo, 7 Babbage), or 9 when
   * the era is not known; every rule above reads those alike (they change at 12 only). The outputs'
   * addresses read it: a Babbage body (7) is judged at version 7 when {@code
   * cardano.bean.ledger.babbageOutputsAtV7} is on ({@code ConwayOutputCodec#outputAddressVersion}).
   */
  public static Transaction decodeBody(
      byte[] body, boolean preConway, BodyLevel level, int decoderVersion) {
    // The Alonzo and Babbage SparseKeyed TxBody decoders reject fields from later eras.
    int maxBodyKey = Integer.MAX_VALUE;
    if (preConway && decoderVersion >= 5 && decoderVersion < TxEnvelope.CONWAY_DECODER_VERSION) {
      maxBodyKey = decoderVersion < 7 ? 15 : 18;
    }
    return decodeBody(
        body,
        preConway,
        level,
        Governance.Rules.verdict(decoderVersion),
        word64RatioTerms(decoderVersion),
        // This entry is called with the version of a known era (the block arm, the tip's major):
        // 12 is Dijkstra, whose certificate decoder refuses tags 0 and 1.
        decoderVersion >= TxEnvelope.DIJKSTRA_DECODER_VERSION,
        // A pre-Conway body's outputs are read at its era's version when the caller knows it.
        ConwayOutputCodec.outputAddressVersion(preConway, decoderVersion),
        maxBodyKey);
  }

  /**
   * Whether the terms of a bounded ratio (the pool margin) are {@code Word64} at {@code
   * decoderVersion}: from 12 a {@code BoundedRatio} is read by {@code decodeIntegralRational}, and
   * below it by {@code Plain.decodeRationalWithTag}, whose terms are any integer, a bignum included
   * ({@code libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:396-403, :419-428} at {@code
   * a8202cd7f3}; see {@link ConwayCbor#readRational(CborReader, boolean)}). The body re-read has no
   * version and takes the wider domain, so it never drops what a verdict reader accepted.
   */
  private static boolean word64RatioTerms(int decoderVersion) {
    return decoderVersion >= TxEnvelope.DIJKSTRA_DECODER_VERSION;
  }

  private static Transaction decodeBody(
      byte[] body,
      boolean preConway,
      BodyLevel level,
      Governance.Rules rules,
      boolean word64RatioTerms,
      boolean dijkstraEra,
      int outputAddressVersion,
      int maxBodyKey) {
    if (BODY_DUMP_ON_FAILURE) {
      try {
        return decodeBody0(
            body,
            preConway,
            level,
            rules,
            word64RatioTerms,
            dijkstraEra,
            outputAddressVersion,
            maxBodyKey);
      } catch (RuntimeException failed) {
        // MEASUREMENT ONLY, failure path only. A wire shape we cannot decode stops the follow
        // dead, and the exception alone names the field but not the BYTES -- which is exactly what
        // is needed to tell "upstream changed this field" from "we misaligned three fields back".
        // Bounded so one malformed body cannot flood a >5GB log.
        int n = Math.min(body.length, BODY_DUMP_MAX_BYTES);
        LOG.log(
            System.Logger.Level.WARNING,
            "🔬 Conway decoder refused this tx body ("
                + failed.getClass().getSimpleName()
                + ": "
                + failed.getMessage()
                + ") preConway="
                + preConway
                + " len="
                + body.length
                + " head="
                + HexFormat.of().formatHex(body, 0, n)
                + " — a Dijkstra block re-judges the body before this is a σ drop");
        throw failed;
      }
    }
    return decodeBody0(
        body,
        preConway,
        level,
        rules,
        word64RatioTerms,
        dijkstraEra,
        outputAddressVersion,
        maxBodyKey);
  }

  /**
   * HC1: a guarded {@code transaction_body} field that is supplied must not be empty.
   *
   * <p>Conway wraps body keys 4 (certificates), 5 (withdrawals), 9 (mint), 13 (collateral inputs),
   * 14 (required signers), 18 (reference inputs), 19 (voting procedures) and 20 (proposal
   * procedures) in {@code fieldGuarded (emptyFailure name "non-empty")}, and the failure aborts the
   * whole {@code SparseKeyed} decode ({@code eras/conway/impl/src/Cardano/Ledger/Conway/
   * TxBody.hs:197-253}, {@code libs/cardano-ledger-binary/.../Decoding/Coders.hs:138-152} at both
   * {@code a8202cd7f3} and {@code cardano-ledger-conway-1.22.1.0}). Dijkstra guards the same seven
   * keys this helper covers with {@code failOnNull} / {@code failOnMempty} (mint) ({@code
   * Dijkstra/TxBody.hs:372-428} at {@code d93c6546}, {@code 505fa722} and {@code 9df9f98c}; {@code
   * :364-420} at {@code a8202cd7f3}). The guard runs only for a key on the wire, so an absent field
   * stays legal. Key 14 has its own check in {@link #decodeKeyHashes} (Dijkstra drops it there).
   * Mint (key 9) is {@code (== mempty)}: an empty map, since a Conway mint never holds an empty
   * asset map or a zero (DUPASSET-4). Babbage and earlier bodies have no such guard ({@code
   * guarded} is false for them; Mary to Babbage prune a mint to empty instead).
   */
  private static void requireSuppliedNonEmpty(boolean guarded, boolean empty, String field) {
    if (guarded && empty) {
      throw new IllegalStateException("TxBody: '" + field + "' must be non-empty when supplied");
    }
  }

  /**
   * HC1 (the per-voter half of key 19): {@code VotingProcedures} is read by {@code decodeMapByKey},
   * and each voter's map must hold a vote: {@code when (null subMap) $ fail "VotingProcedures
   * require votes, but Voter: ... didn't have any"} ({@code eras/conway/impl/src/Cardano/Ledger/
   * Conway/Governance/Procedures.hs:439-446} at {@code a8202cd7f3}, {@code :403-410} at {@code
   * cardano-ledger-conway-1.22.1.0}; Dijkstra reuses the type: the same lines at {@code d93c6546},
   * {@code :447-454} at {@code 505fa722} and {@code 9df9f98c}).
   */
  private static void requireVotesPerVoter(boolean guarded, Governance.TxGovernance governance) {
    if (!guarded) {
      return;
    }
    for (Map.Entry<Governance.Voter, Map<Governance.GovActionId, Governance.Vote>> voter :
        governance.votes().entrySet()) {
      if (voter.getValue().isEmpty()) {
        throw new IllegalStateException(
            "VotingProcedures require votes, but Voter "
                + voter.getKey().role()
                + " "
                + HexFormat.of().formatHex(voter.getKey().hash())
                + " didn't have any");
      }
    }
  }

  /** The {@code unusedRequiredKeys} verdict for one missing {@code transaction_body} field. */
  private static void requireBodyKey(boolean present, int key, String field) {
    if (!present) {
      throw new IllegalStateException(
          "transaction_body is missing the required field " + field + " with key " + key);
    }
  }

  /**
   * Dump the raw body on a decode failure: {@code -Dcardano.bean.ledger.bodyDumpOnFailure}.
   *
   * <p>Off by default -- it logs transaction bytes, which is fine on a testnet and not something to
   * leave armed elsewhere.
   */
  private static final boolean BODY_DUMP_ON_FAILURE =
      Boolean.getBoolean("cardano.bean.ledger.bodyDumpOnFailure");

  private static final int BODY_DUMP_MAX_BYTES =
      Integer.getInteger("cardano.bean.ledger.bodyDumpMaxBytes", 512);

  /**
   * R5-S1-015: the {@link #decodeBody0} capture slots as one object. The body map decodes through a
   * lambda, which can only capture effectively-final locals — hence the previous 19 single-element
   * arrays. One state object captures the same way with one allocation, and the field defaults
   * below are the arrays' initial elements.
   */
  private static final class BodyDecodeState {
    final boolean[] required = new boolean[3]; // 0 inputs, 1 outputs, 2 fee
    long fee;
    long withdrawals;
    long donation;
    Certificates certificates = Certificates.NONE;
    Transaction.Output collateralReturn;
    long totalCollateral;
    boolean totalCollateralPresent;
    long validityStart = -1; // invalid_before (key 8); raw bits, see validityStartPresent
    boolean validityStartPresent;
    long validityEnd = -1; // invalid_hereafter (key 3); raw bits, see validityEndPresent
    boolean validityEndPresent;
    MultiAsset mint = MultiAsset.EMPTY;
    int networkId = -1; // network_id (key 15); -1 => not declared
    long currentTreasuryValue = -1; // current_treasury_value (key 21): raw bits when declared
    boolean currentTreasuryPresent; // whether key 21 appeared (SJust vs SNothing)
    boolean hasGovernanceActions;
    byte[] rawVotes;
    byte[] rawProposals;
    boolean proposalsFirst;
  }

  private static Transaction decodeBody0(
      byte[] body,
      boolean preConway,
      BodyLevel level,
      Governance.Rules rules,
      boolean word64RatioTerms,
      boolean dijkstraEra,
      int outputAddressVersion,
      int maxBodyKey) {
    // WS75: read the body through TxPartGrammar.normalize (a record framed header-first, valid
    // below decoder version 12, becomes a definite one); the transaction id stays Blake2b-256 of
    // the verbatim body below.
    CborReader r = bodyReader(body);
    // D-BODYREQ: SparseKeyed checks its requiredFields list AFTER the map is consumed
    // (decodeSparse, libs/cardano-ledger-binary/.../Decoding/Coders.hs:552-559 →
    // unusedRequiredKeys; the PV-12 engine's decodeSparseKeyed says "Missing required field(s)").
    // It is a PRESENCE check, not a non-default one: `{0: []}` counts as inputs supplied.
    BodyDecodeState state = new BodyDecodeState();
    List<Transaction.Input> inputs = new ArrayList<>();
    List<Transaction.Output> outputs = new ArrayList<>();
    List<Transaction.Input> collateralInputs = new ArrayList<>();
    // L2: presence of key 17 is tracked separately. `total == 0` cannot stand in for "absent" —
    // an explicit SJust 0 is a value the pinned Babbage rule still compares against the collected
    // balance, and conflating the two skipped that comparison entirely.
    List<byte[]> requiredSigners = new ArrayList<>();
    // The "absent" sentinel for these three optional fields is a NEGATIVE long. `readUInt` returns
    // the raw 64 bits, so a declared CBOR uint in [2^63, 2^64-1] also lands negative and used to
    // alias "not present" — bean then silently skipped the rule the field exists to trigger. Each
    // arm below now range-checks before assigning, so an accepted value is always >= 0 and the
    // sentinel is unambiguous (BEAN-AR2 cbor-Low, upgraded: three of the four were accept-invalid).
    // PLT2-1: presence of key 3 is tracked separately. The raw uint64 bits of 2^64-1 equal the
    // old -1 "absent" sentinel, and every value in [2^63, 2^64-1] lands negative — conflating
    // those with "absent" dropped a declared bound to OptionalLong.empty(), bypassing the
    // ForecastHorizon check on Plutus txs and breaking NativeScript.InvalidHereafter.
    List<Transaction.Input> referenceInputs = new ArrayList<>();
    // Key-credential witnesses authorized by withdrawals/certs/pool-owners (H-2).
    List<byte[]> requiredKeyWitnesses = new ArrayList<>();
    // Script-credential needs from certificates (certifying) plus governance voting/proposing
    // (TX-9/TX-10): the cert authorizing credentials, committee/DRep script voters, and
    // parameter-change/treasury-withdrawal guardrail policies.
    List<byte[]> requiredScriptWitnesses = new ArrayList<>();
    // Whether the tx carries governance actions (voting/proposal procedures, keys 19/20). When set,
    // the structured votes/proposals are decoded from the body (Governance.fromTxParts) below —
    // that
    // populates Transaction.governance, which the phase-2 TxInfo votes map (B5a) reads.
    // (The governance flags and the cut key-19/key-20 items now live on the state.)
    // The withdrawals (reward account ‖ coin): the network-id check (TX-6, phase-1) needs the
    // account headers; the phase-2 TxInfo withdrawals map needs the per-account coin (B3).
    List<Transaction.Withdrawal> withdrawalEntries = new ArrayList<>();
    // HC1: from Conway on, the verdict readers hold the guarded fields to non-empty when supplied
    // (see requireSuppliedNonEmpty). The re-read of a stored or admitted body keeps what it holds.
    boolean guardEmpty = !preConway && rules.verdict();
    // F3: the transaction_body is a SparseKeyed map in the node — a duplicate key is rejected.
    forEachMapEntryNoDuplicateKeys(
        r,
        key -> {
          if (key > maxBodyKey) {
            throw new IllegalStateException(
                "transaction_body key " + key + " is not valid in this era");
          }
          if (key >= 0 && key <= 2) {
            state.required[key] = true;
          }
          switch (key) {
            case 0 -> inputs.addAll(decodeInputs(r, preConway));
            case 1 ->
                outputs.addAll(
                    decodeOutputs(r, preConway, outputAddressVersion, !word64RatioTerms));
            case 2 -> {
              // Coin is decoded as Word64 (Coin.hs:108-112, Conway/TxBody.hs:226); a value >= 2^63
              // is kept as raw 64 bits and treated as unsigned by LedgerValidator and
              // ValueConservation.
              state.fee = r.readUInt();
            }
            // invalid_hereafter (ttl). PLT2-1: a declared value in [2^63, 2^64-1]
            // lands negative as a signed long but stays a huge bound as an unsigned SlotNo.
            // Upstream keeps it (`ValidityInterval _ (SJust top)`, `inInterval slot ... =
            // slot < top`, cardano-ledger 9edd1c66, eras/allegra/impl/.../Allegra/Scripts.hs)
            // and it is inside the interval for every representable chain slot — but on
            // Plutus txs the horizon translation rejects it with TimeTranslationPastHorizon,
            // and NativeScript.InvalidHereafter reads it. Presence is therefore tracked with
            // validityEndPresent, never with the sign of the raw bits.
            case 3 -> {
              state.validityEnd = r.readUInt();
              state.validityEndPresent = true;
            }
            case 4 -> {
              state.certificates =
                  decodeCertificates(
                      r,
                      requiredKeyWitnesses,
                      requiredScriptWitnesses,
                      preConway,
                      word64RatioTerms,
                      rules.verdict(),
                      dijkstraEra);
              requireSuppliedNonEmpty(
                  guardEmpty, state.certificates.certs().isEmpty(), "Certificates");
            }
            case 5 -> { // {reward_account => coin}
              state.withdrawals =
                  sumWithdrawals(r, requiredKeyWitnesses, withdrawalEntries, preConway);
              requireSuppliedNonEmpty(guardEmpty, withdrawalEntries.isEmpty(), "Withdrawals");
            }
            case 6 -> {
              // update (protocol-parameter update proposals) — present Shelley→Babbage, REMOVED in
              // Conway (governance replaced it). Skip it for a pre-Conway body; Conway has no key
              // 6,
              // so it is an unknown/malformed key there.
              if (!preConway) {
                throw new IllegalStateException(
                    "transaction_body key 6 (update) is not valid in Conway");
              }
              r.skipValue();
            }
            // TxAuxDataHash is a SafeHash, 32 bytes (Conway/TxBody.hs:137, a8202cd7f3; decoded as
            // a fixed-size hash by packByteString, DecCBOR.hs:547-553).
            case 7 -> ConwayCbor.readHash(r, 32, "auxiliary_data_hash");
            case 8 -> { // invalid_before
              // SlotNo is decoded as Word64 (Conway/TxBody.hs:230); presence is tracked with
              // validityStartPresent so a value >= 2^63 (which lands negative as a signed long)
              // is never confused with "absent" and is rejected unsigned at the UTXO validity rule
              // (LedgerValidator.requireValidityInterval) or horizon translation.
              state.validityStart = r.readUInt();
              state.validityStartPresent = true;
            }
            case 9 -> { // mint/burn (the mint amount domain; see requireSuppliedNonEmpty)
              state.mint = ConwayOutputCodec.decodeMultiAsset(r, true, preConway, true);
              requireSuppliedNonEmpty(guardEmpty, state.mint.isEmpty(), "Mint");
            }
            // ScriptIntegrityHash = SafeHash, 32 bytes (Alonzo/TxBody.hs:125, Conway/TxBody.hs:136,
            // a8202cd7f3); UTXOW checks it against the computed one (L-SDH).
            case 11 -> ConwayCbor.readHash(r, 32, "script_data_hash");
            case 13 -> { // collateral inputs
              collateralInputs.addAll(decodeInputs(r, preConway));
              requireSuppliedNonEmpty(guardEmpty, collateralInputs.isEmpty(), "Collateral Inputs");
            }
            // required_signers: Set (KeyHash Guard), each a 28-byte hash (Conway/TxBody.hs:134,
            // a8202cd7f3; DecCBOR.hs:547-553).
            case 14 ->
                requiredSigners.addAll(
                    decodeKeyHashes(r, preConway, guardCredentials(rules), rules.verdict()));
            case 15 -> { // network_id (0 testnet / 1 mainnet)
              long declaredNetwork = r.readUInt();
              if (declaredNetwork != 0 && declaredNetwork != 1) {
                // Upstream decodes this field as `StrictMaybe Network` and `Network` has exactly
                // two constructors: `fromCBOR = Plain.decodeWord8 >>= word8ToNetwork`, failing
                // with DecoderErrorCustom "Network" "Unknown network id" outside 0..1
                // (cardano-ledger 9edd1c66,
                // libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:884-904; field wiring
                // at eras/conway/impl/.../Conway/TxBody.hs:138, 233). bean narrowed the raw uint
                // with `(int)`, so 2^64-1 became -1 (read as "not declared", skipping
                // requireBodyNetworkId entirely) and any value whose low 32 bits were 0/1 — e.g.
                // 0x1_0000_0001 — was silently accepted AS a valid network id.
                throw new IllegalStateException(
                    "transaction_body key 15 (network_id) must be 0 or 1, got " + declaredNetwork);
              }
              state.networkId = (int) declaredNetwork;
            }
            case 16 ->
                state.collateralReturn =
                    ConwayOutputCodec.decodeSizedOutput(
                        r, preConway, outputAddressVersion, !word64RatioTerms); // collateral return
            // total_collateral: a Coin, decoded through Word64 with no version gate (cardano-ledger
            // a8202cd7f3, Conway/TxBody.hs:235; Coin.hs:108-112; Dijkstra at d93c6546,
            // Dijkstra/TxBody.hs:406-408). A value of 2^63 or more is kept as its raw 64 bits --
            // presence is the separate flag above -- and every reader treats it as unsigned. It is
            // read by exactly one rule, validateCollateralEqBalance (Babbage/Rules/Utxo.hs:251),
            // which feesOK reaches only `unless (null redeemers)` (:210-211; Dijkstra
            // Rules/Utxo.hs:270-278 `when (hasAnyRedeemers tx)`), so a transaction without
            // redeemers is valid with any value and refusing it here would reject a block every
            // stock node applies. LedgerValidator.requireCollateralRules compares it unsigned.
            case 17 -> {
              state.totalCollateral = r.readUInt();
              state.totalCollateralPresent = true;
            }
            case 18 -> { // reference_inputs (read, not spent)
              referenceInputs.addAll(decodeInputs(r, preConway));
              requireSuppliedNonEmpty(guardEmpty, referenceInputs.isEmpty(), "Reference Inputs");
            }
            case 19 -> { // voting_procedures: script voters (committee/drep) are scripts needed
              state.hasGovernanceActions = true;
              state.rawVotes = bytes(r.readRawItem());
              collectVotingScriptNeeds(state.rawVotes, requiredScriptWitnesses);
            }
            case 20 -> { // proposal_procedures: parameter-change/treasury-withdrawal guardrail
              // policy
              state.hasGovernanceActions = true;
              if (state.rawVotes == null) {
                state.proposalsFirst = true;
              }
              state.rawProposals = bytes(r.readRawItem());
              collectProposalScriptNeeds(state.rawProposals, requiredScriptWitnesses);
            }
            // current_treasury_value: a Coin, decoded through Word64 with no version gate
            // (cardano-ledger a8202cd7f3, Conway/TxBody.hs:254; Coin.hs:108-112; Dijkstra at
            // d93c6546, Dijkstra/TxBody.hs:430). A value of 2^63 or more is kept as its raw 64
            // bits; presence is the separate flag, because the raw bits of 2^64-1 equal the
            // absent sentinel -1. The ledger compares it with the actual treasury only on the
            // Phase2Valid arm (Conway/Rules/Ledger.hs:377-379; Dijkstra Rules/Ledger.hs:419-422,
            // SubLedger.hs:261-263), so an is_valid=false transaction is valid with any value
            // and refusing it here would reject a block every stock node applies. Every reader
            // treats the value as unsigned (LedgerValidator.requireTreasuryValue,
            // ScriptContextBuilder).
            case 21 -> {
              state.currentTreasuryValue = r.readUInt();
              state.currentTreasuryPresent = true;
            }
            case 22 -> { // treasury donation
              // PositiveCoin is decoded as Word64 (Coin.hs:114-120, Conway/TxBody.hs:255); a value
              // >= 2^63 is kept as raw 64 bits and treated as unsigned by LedgerValidator
              // (CoinAccumulator.add -> u64) and ValueConservation.u64. Zero is refused on the
              // verdict path (decodePositiveCoin).
              state.donation = r.readUInt();
              if (!preConway && rules.verdict() && state.donation == 0) {
                throw new IllegalStateException("Expected a positive Coin. Got 0 (Coin (0))");
              }
            }
            // Conway's decoder is strict: an out-of-range key is a malformed body, not skippable.
            default -> throw new IllegalStateException("unknown transaction_body key " + key);
          }
        });
    // HIGH-03: reject trailing bytes after the body map (node decodeFull is total). A no-op for
    // the internal envelope path (readRawItem bounds the body to one item); guards public callers.
    if (r.hasRemaining()) {
      throw new IllegalStateException("trailing bytes after transaction_body");
    }
    // D-BODYREQ: the requiredFields verdict, after the map (see the `required` declaration above).
    requireBodyKey(state.required[0], 0, "inputs");
    requireBodyKey(state.required[1], 1, "outputs");
    if (level == BodyLevel.TOP_LEVEL) {
      requireBodyKey(state.required[2], 2, "fee");
    }
    Transaction.Collateral collateral =
        collateralInputs.isEmpty()
                && state.collateralReturn == null
                && state.totalCollateral == 0
                && !state.totalCollateralPresent
            ? Transaction.Collateral.NONE
            : new Transaction.Collateral(
                collateralInputs,
                state.collateralReturn,
                state.totalCollateral,
                state.totalCollateralPresent);
    // PLT2-1: the end bound uses the explicit presence flag — a declared uint64 in
    // [2^63, 2^64-1] lands negative but is a real bound, not "unconstrained".
    Transaction.ValidityInterval validity =
        !state.validityStartPresent && !state.validityEndPresent
            ? Transaction.ValidityInterval.ALWAYS
            : new Transaction.ValidityInterval(
                state.validityStartPresent
                    ? java.util.OptionalLong.of(state.validityStart)
                    : java.util.OptionalLong.empty(),
                state.validityEndPresent
                    ? java.util.OptionalLong.of(state.validityEnd)
                    : java.util.OptionalLong.empty());
    // GOV: when the tx carries governance procedures, decode the structured proposals + votes for
    // per-tx GOV validation from the key-19/key-20 items cut above, in their encounter order —
    // the same decode GovState applies to followed blocks — so it is exercised only for
    // governance txs.
    Governance.TxGovernance governance =
        state.hasGovernanceActions
            ? Governance.fromTxParts(
                state.rawVotes, state.rawProposals, state.proposalsFirst, rules)
            : Governance.TxGovernance.EMPTY;
    if (state.rawVotes != null) {
      requireSuppliedNonEmpty(guardEmpty, governance.votes().isEmpty(), "VotingProcedures");
      requireVotesPerVoter(guardEmpty, governance);
    }
    if (state.rawProposals != null) {
      requireSuppliedNonEmpty(guardEmpty, governance.proposals().isEmpty(), "ProposalProcedures");
    }
    return new Transaction(
        Blake2b.hash256(body),
        inputs,
        outputs,
        state.fee,
        state.withdrawals,
        state.donation,
        state.certificates,
        collateral,
        requiredSigners,
        validity,
        state.mint,
        referenceInputs,
        state.networkId,
        state.currentTreasuryValue,
        requiredKeyWitnesses,
        withdrawalEntries,
        requiredScriptWitnesses,
        state.hasGovernanceActions,
        governance,
        state.currentTreasuryPresent);
  }

  /**
   * Decode {@code required_signers} (optional set tag 258) into 28-byte key hashes.
   *
   * <p>Two element shapes are accepted, because magic-164 serves both:
   *
   * <ul>
   *   <li>a bare {@code addr_keyhash} bytestring — the historical form;
   *   <li>a {@code credential} {@code [type, hash]} pair, type 0 = key, 1 = script.
   * </ul>
   *
   * <p>Captured 2026-09-05: the follow stopped dead at 04:54Z on {@code expected major type 2 but
   * found major type 4}, and the body dump showed field 14 as {@code d9 0102 81 8200 581c <28>} —
   * tag 258, one element, and that element the 2-element credential rather than a bytestring. The
   * same hash appears in the transaction's own output address, so it is a self-signed key
   * credential and the parse is coherent, not a misaligned read three fields back.
   *
   * <p><b>Only the KEY form contributes.</b> A script credential is script-authorized, so it is no
   * more a vkey-witness need here than a script-locked input is — the same exclusion the
   * certificate walk applies. Returning it would manufacture a witness requirement no signature can
   * ever satisfy and false-reject the transaction.
   *
   * <p><b>A signer named twice (E6).</b> The field is a set: {@code Set (KeyHash Guard)} read by
   * {@code decodeSet} ({@code Conway/TxBody.hs:134, :227-232}, {@code Decoding/Decoder.hs:942-952}
   * at {@code a8202cd7f3}; {@code cardano-ledger-conway-1.22.1.0}: {@code Decoder.hs:917-927}), and
   * in Dijkstra an {@code OSet (Credential Guard)} read by {@code decodeOSet} ({@code
   * Dijkstra/TxBody.hs:1422-1438}, {@code OSet/Strict.hs:109-110}). From decoder version 9 both
   * fail the decode when an element repeats; below it {@code decodeSet} is {@code Set.fromList} and
   * drops the repeat. The same split {@link #decodeInputs} makes. An element is compared as
   * decoded, its kind and its hash, so two spellings of one hash are one signer; a script
   * credential counts, though it adds no witness need.
   *
   * <p><b>A credential is a Dijkstra guard (Q9).</b> Before Dijkstra the field is a set of key
   * hashes, {@code Set (KeyHash Guard)} ({@code Conway/TxBody.hs:134}; {@code
   * Alonzo/TxBody.hs:168}, {@code Babbage/TxBody.hs:138}), read by {@code decodeSet decCBOR}
   * ({@code Decoding/DecCBOR.hs:469-471}): a {@code KeyHash} is a byte string, so an array element
   * fails the decode. Only Dijkstra's {@code decodeGuards} reads a credential ({@code
   * Dijkstra/TxBody.hs:1418-1438}). {@code cardano-ledger-conway-1.22.1.0} has the same ({@code
   * Conway/TxBody.hs:134}, {@code DecCBOR.hs:401-403}, {@code Dijkstra/TxBody.hs:1348-1368}). So an
   * array element is read only when {@code credentials} (see {@link #guardCredentials}).
   */
  private static List<byte[]> decodeKeyHashes(
      CborReader r, boolean preConway, boolean credentials, boolean verdict) {
    List<byte[]> hashes = new ArrayList<>();
    Set<Credential> seen = new HashSet<>();
    forEachSetItem(
        r,
        !preConway,
        () -> {
          if (r.peekMajorType() != 4) {
            byte[] hash =
                ConwayCbor.readHash(r, 28, "required_signers key hash"); // bare addr_keyhash
            if (firstRequiredSigner(seen, 0, hash, preConway)) {
              hashes.add(hash);
            }
            return;
          }
          // A Dijkstra guard credential: decodeRecordSum "Credential", either spelling
          // (Credential.hs:327-343, d93c6546). Only the Dijkstra body reaches this arm upstream;
          // Conway reads Set (KeyHash Guard) and refuses any array in required_signers
          // (Conway/TxBody.hs:134, a8202cd7f3), and so does this reader before Dijkstra (Q9).
          if (!credentials) {
            throw new IllegalStateException(
                "required_signers element is an array: a credential is a Dijkstra guard (decoder"
                    + " version 12); before it every element is a key hash");
          }
          long items = r.readArrayHeader();
          if (items >= 0 && items != 2) {
            throw new IllegalStateException(
                "required_signers credential must be [type, hash] but declares "
                    + items
                    + " items");
          }
          long kind = r.readUInt();
          byte[] hash = ConwayCbor.readHash(r, 28, "required_signers credential hash");
          RecordFraming.end(r, items, 2);
          if (kind != 0 && kind != 1) {
            throw new IllegalStateException(
                "required_signers credential type must be 0 (key) or 1 (script) but is " + kind);
          }
          if (firstRequiredSigner(seen, kind, hash, preConway) && kind == 0) {
            hashes.add(hash); // key credential — a real vkey-witness need
          }
          // kind == 1: script-authorized, contributes no vkey witness. Deliberately dropped.
        });
    // Conway's field is `fieldGuarded (emptyFailure "Required Signer Hashes" "non-empty") null`
    // (Conway/TxBody.hs:230-235, cardano-ledger 9df9f98c). Dijkstra's guards are an OSet read by
    // `decodeGuards` -> `decodeOSet` with no emptiness check (Dijkstra/TxBody.hs:1662-1678, :401),
    // so an empty set is valid there; `credentials` is true exactly for the verdict reader at
    // decoder version 12 (ZD1).
    if (!preConway && verdict && !credentials && seen.isEmpty()) {
      throw new IllegalStateException("required_signers cannot be empty in Conway");
    }
    return hashes;
  }

  /**
   * Whether a {@code required_signers} element may be a credential array (Q9): the verdict reader
   * of a Dijkstra transaction (decoder version 12, {@link Governance.Rules#verdict}), or the
   * re-read of an admitted or stored body ({@link Governance.Rules#LENIENT}), which takes the
   * widest form of each field. The verdict reader below version 12 (Shelley to Conway) reads key
   * hashes only.
   */
  private static boolean guardCredentials(Governance.Rules rules) {
    return !rules.verdict() || rules.word64RatioTerms(); // decoder version 12 and later
  }

  /**
   * Record one {@code required_signers} element. True the first time the element is seen. A repeat
   * is refused from Conway on and reported as not first in a pre-Conway body, whose decoder drops
   * it (see {@link #decodeKeyHashes}).
   */
  private static boolean firstRequiredSigner(
      Set<Credential> seen, long kind, byte[] hash, boolean preConway) {
    if (seen.add(kind == 0 ? Credential.keyHash(hash) : Credential.scriptHash(hash))) {
      return true;
    }
    if (preConway) {
      return false; // pre-Conway decodeSet collapses duplicates
    }
    throw new IllegalStateException(
        "duplicate required signer in set (Conway sets enforce no duplicates)");
  }

  /**
   * Collect the <em>script</em>-credential voters from a {@code voting_procedures} map
   * (cardano-ledger {@code getVoterScriptHash}). The Conway CDDL fixes {@code voter = [type, hash]}
   * for types 0..4, where type 1 = committee-hot script and type 3 = DRep script; both are voting
   * scripts needed (TX-9/TX-10). The parse is <em>strict</em>: an out-of-range voter type is a
   * malformed body (the node rejects it too), so we throw rather than risk an incomplete needed-set
   * — that guarantee is what lets the extraneous check enforce for governance txs. The bytes were
   * already consumed via {@code readRawItem}, so a throw here propagates to reject the whole tx.
   */
  private static void collectVotingScriptNeeds(byte[] raw, List<byte[]> scriptWitnesses) {
    CborReader r = new CborReader(MemorySegment.ofArray(raw));
    StrictCborReader sr = new StrictCborReader(r);
    long n = r.readMapHeader();
    Runnable entry =
        () -> {
          // decodeRecordSum "Voter" (Procedures.hs:384-392, a8202cd7f3), either spelling.
          boolean indef = sr.readRecordHeader(2); // voter = [type, hash]
          long type = r.readUInt();
          byte[] hash = bytes(r.readByteString());
          sr.readRecordEnd(indef);
          if (type == 1 || type == 3) {
            scriptWitnesses.add(hash); // committee-hot script / DRep script
          } else if (type != 0 && type != 2 && type != 4) {
            throw new IllegalStateException("unknown voter type " + type);
          }
          r.skipValue(); // inner { gov_action_id => voting_procedure }
        };
    if (n < 0) {
      while (!r.tryReadBreak()) {
        entry.run();
      }
    } else {
      for (long i = 0; i < n; i++) {
        entry.run();
      }
    }
  }

  /**
   * Collect the guardrail <em>policy</em> script hashes from a {@code proposal_procedures} set
   * (cardano-ledger {@code getProposalScriptHash}). {@code proposal_procedure = [deposit,
   * reward_account, gov_action, anchor]}; only {@code parameter_change} (gov_action 0) and {@code
   * treasury_withdrawals} (gov_action 2) carry a {@code guardrails_script_hash}, and per the Conway
   * CDDL it is the trailing element of the gov_action array. The parse is <em>strict</em>: an
   * out-of-range gov_action type (∉ 0..6) is a malformed body, so we throw rather than risk missing
   * a guardrail — that guarantee is what lets the extraneous check enforce for governance txs.
   */
  private static void collectProposalScriptNeeds(byte[] raw, List<byte[]> scriptWitnesses) {
    CborReader r = new CborReader(MemorySegment.ofArray(raw));
    StrictCborReader sr = new StrictCborReader(r);
    forEachSetItem(
        r,
        () -> {
          boolean indef = sr.readRecordHeader(4); // [deposit, reward_account, gov_action, anchor]
          r.skipValue(); // deposit
          r.skipValue(); // reward_account
          long len = r.readArrayHeader(); // gov_action = [type, ...]; -1 => indefinite
          // Full 64-bit range check (mirrors Governance.decodeGovAction): the raw (int) cast let
          // 0x1_0000_0005 alias to 5. Harmless for accept/reject (the structured decode via
          // Governance.fromTxBody already rejects an aliased type), but keep the gate consistent.
          long type = r.readUInt();
          if (type < 0 || type > 6) {
            throw new IllegalStateException("unknown gov_action type " + type);
          }
          if (len < 0) {
            // Indefinite: the guardrail is the LAST element, so keep the latest byte string seen.
            byte[] last = null;
            while (!r.tryReadBreak()) {
              if (r.peekMajorType() == 2) {
                last = bytes(r.readByteString());
              } else {
                last = null;
                r.skipValue(); // gov_action_id / pparam_update / withdrawals / nil policy
              }
            }
            if (last != null && (type == 0 || type == 2)) {
              scriptWitnesses.add(last); // guardrails_script_hash
            }
          } else {
            long rest = len - 1;
            for (long i = 0; i < rest; i++) {
              boolean trailingPolicy = i == rest - 1 && (type == 0 || type == 2);
              if (trailingPolicy && r.peekMajorType() == 2) {
                scriptWitnesses.add(bytes(r.readByteString())); // guardrails_script_hash
              } else {
                r.skipValue(); // gov_action_id / pparam_update / withdrawals / nil policy
              }
            }
          }
          r.skipValue(); // anchor
          sr.readRecordEnd(indef);
        });
  }

  /**
   * The size of a certificate, its tag included, where the constructor fixes it; {@code -1} for a
   * pool registration (10, or 11 with the {@code leios_key} slot) and for tag 19, which this reader
   * tolerates in any shape. {@code decodeRecordSum "ConwayTxCert"} with {@code
   * conwayTxCertDelegDecoder} ({@code eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:719-777}
   * at {@code a8202cd7f3}), {@code shelleyTxCertDelegDecoder} and {@code poolTxCertDecoder} ({@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:490-518}), and before Conway {@code
   * decodeRecordSum "ShelleyTxCert"} for tags 5 and 6 ({@code :475-487}). {@code
   * cardano-ledger-conway-1.22.1.0} has the same sizes ({@code Conway/TxCert.hs:647-705}, {@code
   * Shelley/TxCert.hs:472-515}).
   */
  private static int certificateSize(int tag) {
    return switch (tag) {
      case 0, 1, 6 -> 2;
      case 2, 4, 7, 8, 9, 14, 15, 17, 18 -> 3;
      case 5, 10, 11, 12, 16 -> 4;
      case 13 -> 5;
      default -> -1;
    };
  }

  /** The {@code matchSize} failure of a definite certificate that is not its constructor's size. */
  private static void requireCertificateSize(int tag, long declared, long size) {
    if (declared >= 0 && declared != size) {
      throw new IllegalStateException(
          "certificate "
              + tag
              + " has "
              + declared
              + " elements, expected "
              + size
              + " (matchSize)");
    }
  }

  /**
   * Decode the certificates of a body.
   *
   * <p>{@code exactSize} is the verdict reader's rule (A8): a certificate is a record-sum, so a
   * definite array must be the size of its constructor ({@code matchSize}, {@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:660-665, :1358-1365}
   * at {@code a8202cd7f3}; {@code cardano-ledger-conway-1.22.1.0}: {@code :635-640, :1235-1242})
   * and an indefinite one must end on the break. The size is compared before a field is read, so a
   * short certificate is refused where it stands and not on the bytes of the next one. Without
   * {@code exactSize}, the re-read of a stored or admitted body, a definite array keeps the
   * leniency it had: what it holds beyond the fields is skipped, and the anchor slot of tags 15, 16
   * and 18 may be missing.
   *
   * <p>Summarise a tx's certificates for deposit accounting and collect the key-credential
   * witnesses each one authorizes (H-2, mirroring cardano-ledger {@code getVKeyWitnessTxCert}): the
   * authorizing credential of (de)registration/delegation certs, a pool's cold key and all its
   * owners, a committee cold key, etc. Script credentials are script-authorized and excluded here
   * (deferred, like script-locked inputs). Tags with no required witness — bare stake_registration
   * (0) and reg_drep (16) — contribute none.
   */
  private static Certificates decodeCertificates(
      CborReader r,
      List<byte[]> witnesses,
      List<byte[]> scriptWitnesses,
      boolean preConway,
      boolean word64RatioTerms,
      boolean exactSize,
      boolean dijkstraEra) {
    int[] keyRegs = {0};
    int[] keyDeregs = {0};
    boolean[] poolReg = {false};
    long[] deposits = {0};
    long[] refunds = {0};
    List<Cert> certs = new ArrayList<>();
    forEachSetItem(
        r,
        !preConway,
        () -> {
          long fields = r.readArrayHeader(); // [tag, ...]
          // The node decodes the certificate tag as a bounded word and fails on any value outside
          // its closed set (invalidKey); a bare `(int) readUInt()` kept only the low 32
          // bits, so a hostile uint such as 0x1_0000_0001 aliased tag 1 and was dispatched as a
          // valid certificate the node rejects. Validate the full 64-bit argument before
          // narrowing (C-CRIT-01); CborException is the reject the decode paths already propagate.
          int tag = new StrictCborReader(r).readSmallTag(MAX_CERTIFICATE_TAG);
          if (dijkstraEra && (tag == 0 || tag == 1)) {
            // The Dijkstra certificate decoder fails the deposit-free registration and
            // deregistration (cardano-ledger 9df9f98c, eras/dijkstra/impl/src/Cardano/Ledger/
            // Dijkstra/TxCert.hs:241). One check here covers block and mempool.
            throw new IllegalStateException(
                "certificate tag "
                    + tag
                    + " (stake_registration/deregistration): Certificates without deposits are no"
                    + " longer supported (removed in Dijkstra)");
          }
          long rest = fields - 1;
          // ZD32: tags 7-18 are Conway's. Below it the certificate is `ShelleyTxCert`, whose
          // decoder reads tags 0-6 and fails on any other (`x -> invalidKey x`, cardano-ledger
          // 9df9f98c, Shelley/TxCert.hs:524-536); tags 5 and 6 and tag 19 are gated in their arms.
          if (preConway && tag >= 7 && tag <= 18) {
            throw new IllegalStateException(
                "certificate tag " + tag + " is not valid before Conway");
          }
          if (exactSize && certificateSize(tag) >= 0) {
            requireCertificateSize(tag, fields, certificateSize(tag));
          }
          switch (tag) {
            case 0 -> { // stake_registration => +keyDeposit (no required witness)
              keyRegs[0]++;
              Credential c = readCredential(r);
              certs.add(new Cert.RegStaking(c, java.util.OptionalLong.empty()));
              RecordFraming.end(r, fields, 2);
            }
            case 1 -> { // stake_deregistration => -keyDeposit; the credential authorizes
              keyDeregs[0]++;
              Credential c = readCredential(r);
              addCredWitness(c, witnesses, scriptWitnesses);
              certs.add(new Cert.UnRegStaking(c, java.util.OptionalLong.empty()));
              RecordFraming.end(r, fields, 2);
            }
            case 2 -> { // stake_delegation (to a pool): the credential authorizes
              Credential c = readCredential(r);
              addCredWitness(c, witnesses, scriptWitnesses);
              byte[] pool = ConwayCbor.readHash(r, 28, "pool key-hash");
              certs.add(new Cert.DelegStaking(c, new Cert.Delegatee.Stake(pool)));
              RecordFraming.end(r, fields, 3);
            }
            case 9 -> { // vote_deleg (to a DRep): the credential authorizes
              Credential c = readCredential(r);
              addCredWitness(c, witnesses, scriptWitnesses);
              Cert.DRep drep = readDRep(r);
              certs.add(new Cert.DelegStaking(c, new Cert.Delegatee.Vote(drep)));
              RecordFraming.end(r, fields, 3);
            }
            case 10 -> { // stake_vote_deleg: the credential authorizes
              Credential c = readCredential(r);
              addCredWitness(c, witnesses, scriptWitnesses);
              byte[] pool = ConwayCbor.readHash(r, 28, "pool key-hash");
              Cert.DRep drep = readDRep(r);
              certs.add(new Cert.DelegStaking(c, new Cert.Delegatee.StakeVote(pool, drep)));
              RecordFraming.end(r, fields, 4);
            }
            case 3 -> { // pool_registration: the operator (cold) key and every owner authorize
              poolReg[0] = true; // poolDeposit is conditional on untracked state (see conservation)
              byte[] operator = ConwayCbor.readHash(r, 28, "pool operator key-hash");
              witnesses.add(operator);
              byte[] vrf = ConwayCbor.readHash(r, 32, "pool vrf key-hash");
              // OPTIONAL leios_key (Leios prototype-2026w30, protocol version >= 12 => Dijkstra):
              // consume it before pledge, else every later field shifts by one. This pass collects
              // witnesses only, so the captured key bytes are discarded here — the fold reader in
              // StakeDelegationCerts is the one that carries them onto the PoolParameters. See
              // PoolParameters#readOptionalLeiosKey and lode/research/leios/w30-delta.md. Below
              // decoder version 12 the slot does not exist: the part walk refuses it there (Q2).
              PoolParameters.LeiosKeySlot leiosKeySlot = PoolParameters.readOptionalLeiosKey(r);
              int leiosKeyFields = leiosKeySlot.consumed();
              if (exactSize) {
                // 1 + 9 parameters, plus the slot when it is there (poolTxCertDecoder,
                // Shelley/TxCert.hs:509-512; decodeStakePoolParamsFlat, StakePool.hs:694-710).
                requireCertificateSize(tag, fields, 10 + leiosKeyFields);
              }
              // Pool params (script-invisible — captured for pool_dim, Workstream A):
              long pledge = r.readUInt();
              long cost = r.readUInt();
              Ratio marginExact = StakeDelegationCerts.readUnitInterval(r, word64RatioTerms);
              double margin =
                  marginExact.numerator().doubleValue() / marginExact.denominator().doubleValue();
              byte[] rewardAccount = readPoolRewardAccount(r); // an account address (N8, Q16)
              List<byte[]> owners = new ArrayList<>();
              // sppOwners is a Set (KeyHash Staking) (State/StakePool.hs:461, a8202cd7f3), read by
              // decodeSet (Decoding/Decoder.hs:942-952; cardano-ledger-conway-1.22.1.0: :917-927):
              // from decoder version 9 a repeated owner fails the decode, below it the repeat is
              // dropped (Set.fromList). The same split decodeInputs makes; the owners are compared
              // as decoded hashes, so two spellings of one hash are one owner (Q4).
              Set<BytesKey> seenOwners = new HashSet<>();
              forEachSetItem(
                  r,
                  !preConway,
                  () -> {
                    byte[] owner = ConwayCbor.readHash(r, 28, "pool owner key-hash");
                    if (!seenOwners.add(BytesKey.of(owner))) {
                      if (preConway) {
                        return; // pre-Conway decodeSet collapses duplicates
                      }
                      throw new IllegalStateException(
                          "duplicate pool owner in set (Conway sets enforce no duplicates)");
                    }
                    witnesses.add(owner);
                    owners.add(owner);
                  });
              List<String> relays = new ArrayList<>();
              List<Cert.PoolRelay> wireRelays = new ArrayList<>();
              forEachItem(
                  r,
                  () -> {
                    Cert.PoolRelay relay = decodeRelay(r, preConway);
                    wireRelays.add(relay);
                    relays.add(relayDisplay(relay));
                  });
              certs.add(
                  new Cert.PoolRegister(
                      operator,
                      vrf,
                      readPoolMetadata(r, preConway),
                      pledge,
                      cost,
                      margin,
                      rewardAccount,
                      owners,
                      relays,
                      marginExact,
                      wireRelays,
                      leiosKeySlot.rawKey()));
              // 9 params consumed (operator, vrf, pledge, cost, margin, reward, owners, relays,
              // metadata) plus the optional leios_key slot. Drain any trailing field a future era
              // might append, so the reader stays positioned for the next cert — the same defensive
              // skip every sibling case does (forward-compat, ADR-0012 era-agnostic). rest == 9 for
              // deployed Conway → a no-op; rest == 10 for a pv-12 cert carrying a leios_key.
              RecordFraming.end(r, fields, 10 + leiosKeyFields);
            }
            case 4 -> { // pool_retirement: the pool (cold) key authorizes
              byte[] pool = ConwayCbor.readHash(r, 28, "pool cold key-hash");
              witnesses.add(pool);
              long epoch = r.readUInt();
              certs.add(new Cert.PoolRetire(pool, epoch));
              RecordFraming.end(r, fields, 3);
            }
            case 7 -> { // reg_cert: credential authorizes, then explicit deposit
              Credential c = readCredential(r);
              addCredWitness(c, witnesses, scriptWitnesses);
              long deposit = r.readUInt();
              deposits[0] += deposit;
              certs.add(new Cert.RegStaking(c, java.util.OptionalLong.of(deposit)));
              RecordFraming.end(r, fields, 3);
            }
            case 8 -> { // unreg_cert: credential authorizes, then refund
              Credential c = readCredential(r);
              addCredWitness(c, witnesses, scriptWitnesses);
              long refund = r.readUInt();
              refunds[0] += refund;
              certs.add(new Cert.UnRegStaking(c, java.util.OptionalLong.of(refund)));
              RecordFraming.end(r, fields, 3);
            }
            case 17 -> { // unreg_drep_cert: credential authorizes, then refund
              Credential c = readCredential(r);
              addCredWitness(c, witnesses, scriptWitnesses);
              long refund = r.readUInt();
              refunds[0] += refund;
              certs.add(new Cert.UnRegDRep(c, refund));
              RecordFraming.end(r, fields, 3);
            }
            case 16 -> { // reg_drep_cert: credential authorizes, then deposit, then anchor.
              // A script-credential DRep registration needs the script as a certifying witness, a
              // key credential a vkey witness — upstream Conway getScriptWitnessConwayTxCert /
              // getVKeyWitnessConwayTxCert: `ConwayRegDRep cred _ _ -> credScriptHash cred` (and
              // credKeyHashWitness). The "no witness" exception is for ConwayRegCert _ SNothing
              // (stake registration without a deposit, tag 0) only — never DRep registration.
              Credential c = readCredential(r);
              addCredWitness(c, witnesses, scriptWitnesses);
              long deposit = r.readUInt();
              deposits[0] += deposit;
              // Capture the off-chain metadata anchor ([url, hash] / nil) for the metadata archive
              // (Workstream E) — script-invisible, but of interest to an observing consumer.
              // Upstream reads size 4 with decodeNullStrictMaybe (Conway/TxCert.hs:752-756): the
              // indefinite spelling always carries the anchor slot, then breaks.
              boolean hasAnchor = fields < 0 || rest - 2 >= 1;
              Cert.Anchor anchor = null;
              if (hasAnchor) {
                anchor = readAnchor(r);
              }
              certs.add(new Cert.RegDRep(c, deposit, Optional.ofNullable(anchor)));
              RecordFraming.end(r, fields, hasAnchor ? 4 : 3);
            }
            case 18 -> { // update_drep: the credential authorizes; anchor kept
              Credential c = readCredential(r);
              addCredWitness(c, witnesses, scriptWitnesses);
              // The anchor slot is anchor / nil (Conway/TxCert.hs:747-763); it is read, so its
              // size and range are checked, and kept (NDC-13: the certificate encoder writes it
              // back; the ledger state does not retain it).
              boolean hasAnchor = fields < 0 || fields - 2 >= 1;
              Cert.Anchor anchor = hasAnchor ? readAnchor(r) : null;
              certs.add(new Cert.UpdateDRep(c, Optional.ofNullable(anchor)));
              RecordFraming.end(r, fields, hasAnchor ? 3 : 2);
            }
            case 14 -> { // auth_committee_hot: the cold credential authorizes
              Credential cold = readCredential(r);
              addCredWitness(cold, witnesses, scriptWitnesses);
              Credential hot = readCredential(r);
              certs.add(new Cert.AuthHotCommittee(cold, hot));
              RecordFraming.end(r, fields, 3);
            }
            case 15 -> { // resign_committee_cold: the cold credential authorizes; anchor kept
              Credential cold = readCredential(r);
              addCredWitness(cold, witnesses, scriptWitnesses);
              boolean hasAnchor = fields < 0 || fields - 2 >= 1; // anchor / nil, read and kept
              Cert.Anchor anchor = hasAnchor ? readAnchor(r) : null;
              certs.add(new Cert.ResignColdCommittee(cold, Optional.ofNullable(anchor)));
              RecordFraming.end(r, fields, hasAnchor ? 3 : 2);
            }
            case 11 -> { // stake_reg_deleg (to a pool): credential authorizes, then deposit
              Credential c = readCredential(r);
              addCredWitness(c, witnesses, scriptWitnesses);
              byte[] pool = ConwayCbor.readHash(r, 28, "pool key-hash");
              long deposit = r.readUInt();
              deposits[0] += deposit;
              certs.add(new Cert.RegDeleg(c, new Cert.Delegatee.Stake(pool), deposit));
              RecordFraming.end(r, fields, 4);
            }
            case 12 -> { // vote_reg_deleg (to a DRep): credential authorizes, then deposit
              Credential c = readCredential(r);
              addCredWitness(c, witnesses, scriptWitnesses);
              Cert.DRep drep = readDRep(r);
              long deposit = r.readUInt();
              deposits[0] += deposit;
              certs.add(new Cert.RegDeleg(c, new Cert.Delegatee.Vote(drep), deposit));
              RecordFraming.end(r, fields, 4);
            }
            case 13 -> { // stake_vote_reg_deleg: credential authorizes, pool, drep, then deposit
              Credential c = readCredential(r);
              addCredWitness(c, witnesses, scriptWitnesses);
              byte[] pool = ConwayCbor.readHash(r, 28, "pool key-hash");
              Cert.DRep drep = readDRep(r);
              long deposit = r.readUInt();
              deposits[0] += deposit;
              certs.add(new Cert.RegDeleg(c, new Cert.Delegatee.StakeVote(pool, drep), deposit));
              RecordFraming.end(r, fields, 5);
            }
            case 5 -> {
              // genesis_key_delegation [5, genesishash, genesis_delegate_hash, vrf_keyhash] —
              // Shelley→Babbage only (removed in Conway). No deposit; the position is modelled
              // (PLT37-1: DCertGenesis, Plutus Constr 5 []) so V1/V2 txInfoDCert keeps its 1:1
              // order, while conservation still ignores it.
              if (!preConway) {
                throw new IllegalStateException(
                    "certificate tag 5 (genesis_key_delegation) is not valid in Conway");
              }
              skipUnmodelledCertificate(r, fields, 4, exactSize);
              certs.add(new Cert.GenesisDelegCert());
            }
            case 6 -> {
              // move_instantaneous_rewards [6, {pot, {credential => coin}}] — Shelley→Babbage only
              // (removed in Conway). Moves reserves/treasury into reward accounts; no tx UTxO
              // deposit, so it does not enter the (UTxO) value-conservation balance. The
              // position is modelled (PLT37-1: DCertMir, Plutus Constr 6 []) so V1/V2
              // txInfoDCert keeps its 1:1 order.
              if (!preConway) {
                throw new IllegalStateException(
                    "certificate tag 6 (move_instantaneous_rewards) is not valid in Conway");
              }
              skipMirCertificate(r, fields, exactSize);
              certs.add(new Cert.MirCert());
            }
            case 19 -> {
              // bls_key_registration_cert = (19, pool_keyhash, bls_pubkey, bls_possession_proof)
              // — the dedicated Leios voting-key registration (cardano-ledger#6048), Dijkstra-only
              // upstream. Shelley..Babbage never carried it, so reject it there the way tags 5/6
              // are rejected from Conway on. From Conway on it is accepted below W49; at W49 the
              // tag does not exist (cardano-ledger #6290 moved the key into pool_params) and
              // decodeLeiosKeyRegistration refuses it outright.
              // NB it did NOT ship in prototype-2026w36 either — see MAX_CERTIFICATE_TAG. No
              // network produces this certificate, so this arm is unreachable in practice.
              if (preConway) {
                throw new IllegalStateException(
                    "certificate tag 19 (bls_key_registration) is not valid before Conway");
              }
              decodeLeiosKeyRegistration(r, rest, witnesses, certs, exactSize);
            }
            default -> throw new IllegalStateException("unknown certificate tag " + tag);
          }
        });
    if (!preConway && exactSize && certs.size() > 1) {
      Set<BytesKey> seenCerts = new HashSet<>(certs.size());
      for (Cert c : certs) {
        if (!(c instanceof Cert.LeiosKeyRegister)
            && !seenCerts.add(BytesKey.of(ConwayEncoders.certificate(c)))) {
          throw new IllegalStateException("duplicate certificate in OSet");
        }
      }
    }
    return new Certificates(keyRegs[0], keyDeregs[0], poolReg[0], deposits[0], refunds[0], certs);
  }

  /**
   * Skip the fields of a certificate this pass does not model (the pre-Conway tags 5 and 6), the
   * tag already read. With {@code exactSize} the {@code size - 1} fields are skipped and the record
   * closed: a definite header was compared with {@code size} before, an indefinite array must break
   * here. Without it, whatever the array holds is skipped.
   */
  private static void skipUnmodelledCertificate(
      CborReader r, long declared, int size, boolean exactSize) {
    if (!exactSize) {
      RecordFraming.skipRest(r, declared, 1);
      return;
    }
    for (int i = 1; i < size; i++) {
      r.skipValue();
    }
    RecordFraming.end(r, declared, size);
  }

  /**
   * Skip a pre-Conway {@code move_instantaneous_rewards} certificate after its tag, as {@link
   * #skipUnmodelledCertificate} does, but read its source pot first (Q17): {@code MIRPot} is 0 (the
   * reserves) or 1 (the treasury), and any other word fails the decode of the transaction ({@code
   * decodeWord >>= \case 0 -> ReservesMIR; 1 -> TreasuryMIR; k -> invalidKey k}, cardano-ledger
   * {@code a8202cd7f3}, {@code eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:325-330};
   * {@code cardano-ledger-conway-1.22.1.0} {@code :324-329}). The pot is the first field of the
   * {@code [pot, distribution / coin]} record ({@code decodeRecordNamed "MIRCert"}, {@code
   * :376-378}); the rest of the certificate is skipped as before. The stake fold reads the pot with
   * the same rule ({@link StakeDelegationCerts#readMirPot}).
   */
  private static void skipMirCertificate(CborReader r, long declared, boolean exactSize) {
    // With exactSize the record is [6, payload] (its size checked before), so the payload is read
    // as skipUnmodelledCertificate reads it; the lenient re-read takes whatever the array holds.
    boolean payload = exactSize || (declared < 0 ? !r.atBreak() : declared >= 2);
    if (payload) {
      CborReader mir = new CborReader(MemorySegment.ofArray(bytes(r.readRawItem())));
      mir.readArrayHeader(); // [pot, distribution / coin]
      StakeDelegationCerts.readMirPot(mir);
    }
    if (exactSize) {
      RecordFraming.end(r, declared, 2);
    } else {
      RecordFraming.skipRest(r, declared, payload ? 2 : 1);
    }
  }

  /**
   * The largest certificate tag bean's cert decoder dispatches. 0..18 is the deployed Conway set;
   * <b>19</b> is the speculative Dijkstra {@code bls_key_registration_cert} of cardano-ledger#6048.
   * Tag 20 and up still throw — the alias guard (C-CRIT-01) is unchanged.
   *
   * <p><b>CORRECTION (verified at the respin pins): tag 19 did NOT ship.</b> The earlier note here
   * said raising this bound was "the whole reason the follow survives the respin". That was written
   * against an open pull request. At cardano-ledger {@code
   * 1587f21a7d1306dc590c2749a5c66232ef66aad0} — the {@code prototype-2026w36} pin — the {@code
   * certificate} union of {@code eras/dijkstra/impl/cddl/data/dijkstra.cddl:38-55} still stops at
   * the fourteen Conway arms, and {@code pool_params:466-482} still carries {@code ? bls_key :
   * bls_key/ nil}. So a BLS voting key still rides in the pool registration on BOTH the deployed
   * network and the respin, and no node on either produces a tag-19 certificate.
   *
   * <p>The support below is therefore <b>inert, not load-bearing</b>: it can only ever fire on a
   * transaction no network produces, and the {@code pool_params} slot remains the real key source
   * (see {@code LeiosBlsStakeLoader.join}, which prefers the dedicated map only when it holds an
   * active key). Its one residual cost used to be that bean's mempool would ADMIT a tag-19
   * transaction whose proof of possession the network rejects; since D-POP {@link LedgerValidator}
   * runs the shared {@link LeiosKeyRegistrationRule} at admission (both halves, when a cert state
   * is wired) and at block apply (the proof only). Removing the support is a real change — five
   * test classes, a ledger-state map and a checkpoint-format field — so it is left standing and
   * recorded here rather than half-removed; re-verify against the merged era before anything is
   * built on it.
   */
  private static final int MAX_CERTIFICATE_TAG = 19;

  /** Logged, rate-free: an unrecognised-but-tolerated certificate must never be silent. */
  private static final System.Logger LOG = System.getLogger(ConwayTx.class.getName());

  /**
   * Decode a {@code bls_key_registration_cert} body — the fields after the tag.
   *
   * <p><b>Why this never throws on a shape it does not recognise.</b> cardano-ledger#6048 is still
   * an open pull request; its field layout can move before the release is cut. A decoder that
   * insisted on the surveyed layout would turn a layout change into the very outage raising the tag
   * bound was meant to prevent. So every remaining field is consumed as a <em>raw item</em> first —
   * which leaves the reader correctly positioned for the next certificate whatever the fields turn
   * out to be — and only then interpreted. A body that does not match the surveyed shape yields no
   * {@link Cert}, is logged as tolerated-but-unmodelled, and the block continues.
   *
   * <p><b>Why there is no Conway/Dijkstra gate.</b> Upstream the certificate is Dijkstra-only, so
   * accepting it inside a Conway block is a (very unlikely) over-acceptance. bean has no reliable
   * era signal at this point: the shared cert decoder is reached from the segregated body decode,
   * the CIP-176 non-segregated Dijkstra decode, standalone Dijkstra transactions, the mempool and
   * several projections, and the segregated shape itself is <em>not</em> a Conway marker — the
   * magic-164 legacy Leios ranking block is a six-segment segregated Dijkstra body. Threading an
   * era flag through all of those and getting one of them wrong reintroduces the outage on the one
   * chain that will actually carry these certificates, which is a far worse trade. The sibling
   * Dijkstra-only shape ({@code pool_params.leios_key}) is read by this decoder without a gate for
   * the same reason; its gate is in the part walk, which knows the decoder version ({@code
   * TxPartGrammar}, Q2). The pre-Conway arm above is gated because <em>that</em> era signal is
   * explicit and reliable.
   *
   * <p><b>The verdict reader refuses any other shape (T12).</b> No Haskell decoder reads tag 19:
   * cardano-ledger {@code a8202cd7f3} {@code Conway/TxCert.hs:719-726, :728-764} and {@code
   * Dijkstra/TxCert.hs:238-249} end in {@code invalidKey}, as do {@code
   * cardano-ledger-conway-1.22.1.0} ({@code Conway/TxCert.hs:647-654, :656-692}, {@code
   * Dijkstra/TxCert.hs:206-217}) and the Leios node's {@code d93c6546} ({@code
   * Dijkstra/TxCert.hs:239-250}). Below decoder version 12 the part walk refuses every tag 19
   * (X23); at 12 bean reads the surveyed layout. A tag-19 certificate of another shape is refused
   * by every tree, and the owner ruled on 2026-10-13 that a transaction decode error refuses the
   * block, so with {@code exactSize} (the verdict reader) such a certificate fails the decode. It
   * used to be logged and skipped while the rest of the transaction applied. Without {@code
   * exactSize}, the re-read of an admitted or stored body, the tolerance above is kept.
   *
   * <p><b>W49.</b> The {@code leios-main} line has no tag-19 certificate (cardano-ledger <a
   * href="https://github.com/IntersectMBO/cardano-ledger/pull/6290">#6290</a> moved the key into
   * {@code pool_params}), so a W49-armed process refuses the tag outright: {@code exactSize} fails
   * the decode, the tolerant re-read warns past it, and in neither case does a key or a proof reach
   * ledger state.
   */
  private static void decodeLeiosKeyRegistration(
      CborReader r, long rest, List<byte[]> witnesses, List<Cert> certs, boolean exactSize) {
    List<byte[]> fields = new ArrayList<>();
    if (rest < 0) { // indefinite-length certificate array — read to its break
      while (!r.tryReadBreak()) {
        fields.add(bytes(r.readRawItem()));
      }
    } else {
      for (long i = 0; i < rest; i++) {
        fields.add(bytes(r.readRawItem()));
      }
    }
    // W49 (leios-main) has no tag-19 certificate: the BLS key moves into pool_params
    // (dijkstra.cddl:488, cardano-ledger #6290), and the tag-19 rule is gone with the certificate.
    // A W49 process refuses the tag outright — exactSize (admission) fails the decode, the tolerant
    // re-read warns past it — so no tag-19 key or proof can reach ledger state on a W49 network.
    if (LeiosPrototype.active().atLeast(LeiosPrototype.W49)) {
      if (exactSize) {
        throw new IllegalStateException(
            "bls_key_registration_cert (tag 19) does not exist on W49 networks (cardano-ledger"
                + " #6290 moved the BLS key into pool_params): refusing "
                + fields.size()
                + " field(s)");
      }
      LOG.log(
          System.Logger.Level.WARNING,
          "tolerated a bls_key_registration_cert (tag 19) on a W49 network: the tag does not"
              + " exist there (cardano-ledger #6290) — decoded past it so the follow continues,"
              + " but the key does NOT reach ledger state.");
      return;
    }
    byte[] poolId = byteStringOfSize(fields, 0, 28);
    byte[] blsPubKey = byteStringOfSize(fields, 1, PoolParameters.leiosPubkeySize());
    byte[] blsPop = byteStringOfSize(fields, 2, PoolParameters.leiosPossessionProofSize());
    if (poolId != null) {
      // The pool cold key authorises, exactly as for tags 3/4: a bare 28-byte pool key-hash added
      // to `witnesses`, NOT addCredWitness — upstream's getScriptWitnessDijkstraTxCert returns
      // Nothing for this certificate, so a script credential can never stand in for the cold key.
      // (This is the tag-16 reg_drep witness gap in mirror image: there the miss was omitting a
      // needed script witness, here it would be admitting one that must not exist.)
      witnesses.add(poolId);
    }
    if (fields.size() == 3 && poolId != null && blsPubKey != null && blsPop != null) {
      certs.add(new Cert.LeiosKeyRegister(poolId, blsPubKey, blsPop));
      return;
    }
    if (exactSize) {
      throw new IllegalStateException(
          "bls_key_registration_cert (tag 19) is not [19, bytes .size 28, bytes .size 96, bytes"
              + " .size 48]: "
              + fields.size()
              + " field(s), pool_keyhash="
              + (poolId == null ? "malformed" : "ok")
              + ", bls_pubkey="
              + (blsPubKey == null ? "malformed" : "ok")
              + ", bls_possession_proof="
              + (blsPop == null ? "malformed" : "ok"));
    }
    LOG.log(
        System.Logger.Level.WARNING,
        "tolerated an unrecognised bls_key_registration_cert (tag 19): "
            + fields.size()
            + " field(s), pool_keyhash="
            + (poolId == null ? "malformed" : "ok")
            + ", bls_pubkey="
            + (blsPubKey == null ? "malformed" : "ok")
            + ", bls_possession_proof="
            + (blsPop == null ? "malformed" : "ok")
            + " — decoded past it so the follow continues, but the key does NOT reach ledger state."
            + " Expected (19, bytes .size 28, bytes .size 96, bytes .size 48) per"
            + " cardano-ledger#6048; re-verify the layout at the release pin");
  }

  /**
   * The payload of raw CBOR item {@code index}, when it is a definite-length byte string of exactly
   * {@code size} bytes; {@code null} for anything else (absent, wrong major type, wrong length,
   * malformed). Never throws — the caller tolerates every {@code null}.
   */
  private static byte[] byteStringOfSize(List<byte[]> rawItems, int index, int size) {
    if (index >= rawItems.size()) {
      return null;
    }
    try {
      CborReader item = new CborReader(MemorySegment.ofArray(rawItems.get(index)));
      if (item.peekMajorType() != 2) {
        return null;
      }
      byte[] value = bytes(item.readByteString());
      return value.length == size ? value : null;
    } catch (RuntimeException e) {
      return null;
    }
  }

  /**
   * Collect a certificate credential's witness need: a <em>key</em> credential (type 0) must be
   * vkey-witnessed (added to {@code witnesses}); a <em>script</em> credential (type 1) is a
   * certifying-script need (TX-9/TX-10) — its hash is collected into {@code scriptWitnesses} so its
   * native script can be checked for satisfaction and presence (Plutus/reference scripts deferred).
   */
  private static void addCredWitness(
      Credential c, List<byte[]> witnesses, List<byte[]> scriptWitnesses) {
    if (c.isScript()) {
      scriptWitnesses.add(c.hash());
    } else {
      witnesses.add(c.hash());
    }
  }

  /** Read a {@code drep} ({@code [0,keyhash] / [1,scripthash] / [2] / [3]}). */
  private static Cert.DRep readDRep(CborReader r) {
    // decodeRecordSum "DRep" / Summands "DRep" (DRep.hs:90-109, a8202cd7f3), either spelling.
    long fields = r.readArrayHeader(); // [type] or [type, hash]; -1 => indefinite
    // drep is the closed set 0..3 upstream — validate the full 64-bit argument before narrowing,
    // else a uint ≥ 2^32 whose low 32 bits land in 0..3 aliases a valid variant (C-CRIT-01).
    int type = new StrictCborReader(r).readSmallTag(3);
    Cert.DRep drep =
        switch (type) {
          case 0 -> new Cert.DRep.Cred(Credential.keyHash(bytes(r.readByteString())));
          case 1 -> new Cert.DRep.Cred(Credential.scriptHash(bytes(r.readByteString())));
          case 2 -> new Cert.DRep.AlwaysAbstain();
          case 3 -> new Cert.DRep.AlwaysNoConfidence();
          default -> throw new IllegalStateException("unknown drep type " + type);
        };
    // A definite header must declare exactly the variant's arity (matchSize in decodeRecordSum:
    // [0, hash] / [1, hash] are 2, [2] / [3] are 1); an indefinite one must break right after.
    int arity = type < 2 ? 2 : 1;
    if (fields >= 0 && fields != arity) {
      throw new IllegalStateException(
          "drep type " + type + " must declare " + arity + " items but declares " + fields);
    }
    RecordFraming.end(r, fields, arity);
    return drep;
  }

  /**
   * The relays of a stored pool registration, decoded from the verbatim {@code [* relay]} array it
   * was registered with, as the same lossless {@link Cert.PoolRelay} values the certificate decode
   * builds. For {@link PoolParamsFingerprint}.
   */
  static List<Cert.PoolRelay> decodeWireRelays(byte[] rawRelays) {
    CborReader r = new CborReader(java.lang.foreign.MemorySegment.ofArray(rawRelays));
    List<Cert.PoolRelay> relays = new ArrayList<>();
    StrictCborReader.forEachItem(r, () -> relays.add(decodeRelay(r, false)));
    return relays;
  }

  /** The metadata of a stored pool registration ({@code [url, hash] / null}), or {@code null}. */
  static Cert.PoolRegister.MetadataRef decodeRawMetadata(byte[] rawMetadata) {
    return readPoolMetadata(
        new CborReader(java.lang.foreign.MemorySegment.ofArray(rawMetadata)), false);
  }

  /**
   * Decode one {@code relay} with the checks the Haskell type makes, keeping every part the wire
   * carried ({@link Cert.PoolRelay}; {@link #relayDisplay} derives pool_dim's topology string). The
   * sigma fold's reader ({@link Relay}) takes a superset of what this accepts (it ignores an
   * unknown tag and does not bound a DNS name) and applies the same {@code Word16} port domain, so
   * a relay the verdict accepts is never dropped by the fold; {@code
   * RelayAndPoolMetadataBoundsTest} pins that.
   */
  private static Cert.PoolRelay decodeRelay(CborReader r, boolean preConway) {
    // decodeRecordSum "StakePoolRelay" (State/StakePool.hs:435-449, a8202cd7f3): tags 0, 1 and 2
    // only, of exactly 4, 3 and 2 elements. A port is a Word16, an IPv4 address 4 bytes, an IPv6
    // address 16, a DnsName at most 128 bytes (64 before decoder version 9).
    long n = r.readArrayHeader();
    long tag = r.readUInt();
    // The declared length is compared with the tag's arity before any field is read: a short
    // definite relay followed by another relay must be refused here, not fail on the over-read
    // (which the block path contains, adopting a block the network refuses).
    int read = tag == 0 ? 4 : tag == 1 ? 3 : tag == 2 ? 2 : -1;
    if (read < 0) {
      throw new TxFieldRefused("unknown relay tag " + tag);
    }
    if (n >= 0 && n != read) {
      throw new TxFieldRefused("relay " + tag + " has " + n + " elements, expected " + read);
    }
    Cert.PoolRelay relay;
    int dnsBound = ConwayCbor.textBound(preConway);
    switch ((int) tag) {
      case 0 -> { // single_host_addr = [0, port/nil, ipv4/nil, ipv6/nil]
        java.util.OptionalInt port = readOptPort(r);
        byte[] ipv4 = readOptAddress(r, 4, "relay ipv4 address");
        byte[] ipv6 = readOptAddress(r, 16, "relay ipv6 address");
        relay = new Cert.PoolRelay.SingleHostAddr(port, ipv4, ipv6);
      }
      case 1 -> { // single_host_name = [1, port/nil, dns_name]
        java.util.OptionalInt port = readOptPort(r);
        String dns = ConwayCbor.readBoundedText(r, dnsBound, "relay dns_name");
        relay = new Cert.PoolRelay.SingleHostName(port, dns);
      }
      case 2 -> { // multi_host_name = [2, dns_name]
        relay =
            new Cert.PoolRelay.MultiHostName(
                ConwayCbor.readBoundedText(r, dnsBound, "relay dns_name"));
      }
      default -> throw new TxFieldRefused("unknown relay tag " + tag);
    }
    if (n < 0 && !r.tryReadBreak()) {
      throw new TxFieldRefused("excess terms in an indefinite relay " + tag);
    }
    return relay;
  }

  /**
   * The display string of a relay for pool_dim's topology column: {@code host[:port]}, the IPv4
   * dotted, else the IPv6 as hex, else the DNS name. Unchanged from the string the decoder built
   * before the relay was kept whole.
   */
  private static String relayDisplay(Cert.PoolRelay relay) {
    return switch (relay) {
      case Cert.PoolRelay.SingleHostAddr a -> {
        String host =
            a.ipv4() != null
                ? dotted(a.ipv4())
                : (a.ipv6() != null ? HexFormat.of().formatHex(a.ipv6()) : "");
        yield (a.port().isEmpty() || host.isEmpty()) ? host : host + ":" + a.port().getAsInt();
      }
      case Cert.PoolRelay.SingleHostName h ->
          h.port().isEmpty() ? h.dnsName() : h.dnsName() + ":" + h.port().getAsInt();
      case Cert.PoolRelay.MultiHostName m -> m.dnsName();
    };
  }

  private static String dotted(byte[] b) {
    return (b[0] & 0xff) + "." + (b[1] & 0xff) + "." + (b[2] & 0xff) + "." + (b[3] & 0xff);
  }

  /** A {@code port / nil}: the Word16 port, or empty when nil. */
  private static java.util.OptionalInt readOptPort(CborReader r) {
    if (r.peekMajorType() == 7) {
      r.readNull();
      return java.util.OptionalInt.empty();
    }
    return java.util.OptionalInt.of(ConwayCbor.readWord16(r, "relay port"));
  }

  /** A {@code bytes(size) / nil} IP address, {@code null} on nil. */
  private static byte[] readOptAddress(CborReader r, int size, String what) {
    if (r.peekMajorType() == 7) {
      r.readNull();
      return null;
    }
    return ConwayCbor.readHash(r, size, what);
  }

  /**
   * Read a pool-registration {@code pool_metadata = [url, metadata_hash] / null} — the off-chain
   * metadata pointer SMASH resolves. {@code null} (the pool registered without metadata) returns
   * {@code null}; otherwise the URL + its Blake2b-256 hash.
   */
  private static Cert.PoolRegister.MetadataRef readPoolMetadata(CborReader r, boolean preConway) {
    if (r.peekMajorType() == 7) { // null (major type 7 simple value)
      r.readNull();
      return null;
    }
    // decodeRecordNamed "PoolMetadata" (const 2) (StakePool.hs:631-633, a8202cd7f3), either
    // spelling.
    StrictCborReader sr = new StrictCborReader(r);
    boolean indef = sr.readRecordHeader(2); // [url, metadata_hash]
    // Url: text of at most 128 bytes (64 before decoder version 9); the hash is a ByteArray with no
    // size bound at decode (State/StakePool.hs:322-325, :631-633; BaseTypes.hs:679-686).
    String url =
        ConwayCbor.readBoundedText(r, ConwayCbor.textBound(preConway), "pool metadata url");
    byte[] hash = bytes(r.readByteString());
    sr.readRecordEnd(indef);
    return new Cert.PoolRegister.MetadataRef(url, hash);
  }

  /**
   * Read a governance/DRep {@code anchor = [anchor_url, anchor_data_hash] / nil} — the same shape
   * as a pool's metadata pointer. {@code nil} returns {@code null}.
   *
   * <p>{@link ConwayCbor.AnchorUrl#TEXT}, because this anchor rides a <em>certificate</em> on the
   * wire: upstream's {@code Url} is a {@code Text} newtype, so a byte-string url fails the node's
   * decode and admitting one here would make bean accept (and diffuse, and forge on) a transaction
   * the network drops at deserialization. {@code Governance} decodes the same structure with the
   * looser {@link ConwayCbor.AnchorUrl#TEXT_OR_BYTES} — see that enum for why the axis is explicit.
   */
  private static Cert.Anchor readAnchor(CborReader r) {
    return ConwayCbor.readAnchorOrNil(r, ConwayCbor.AnchorUrl.TEXT);
  }

  /**
   * Sum the coins in a withdrawals map {@code { reward_account => coin }}, recording each {@code
   * (account, coin)} entry (for the phase-2 TxInfo withdrawals map) and collecting each reward
   * account's key-credential witness (H-2): withdrawing from a key-credential reward account
   * requires that key to sign. Entries are recorded in CBOR wire order; the ScriptContext encoder
   * re-sorts them into the ledger's {@code Ord RewardAccount} order.
   *
   * <p><b>A repeated reward account fails the decode (A-MED-18).</b> Upstream's {@code Withdrawals}
   * newtype derives {@code DecCBOR} from {@code Map RewardAccount Coin} (cardano-ledger {@code
   * Address.hs}), and {@code decodeMapByKey} selects {@code decodeMapEnforceNoDuplicates} at
   * decoder version ≥ 9 — Conway — which does {@code fail "Duplicate key detected in the Map"}. So
   * {@code {A: 10, A: 10}} drops the transaction at deserialization on cardano-node, while bean
   * summed it to 20, emitted two {@code Withdrawal} entries, and admitted + diffused it. Pre-Conway
   * (decoder version 2..8) the same field went through {@code decodeIsListByKey}, which builds the
   * map without failing, so a multi-era replay <em>collapses</em> the repeat instead of rejecting —
   * the same era-split {@link #decodeInputs} already makes for {@code set<transaction_input>}.
   *
   * <p><b>The collapse keeps the last coin (V1).</b> At decoder versions 2 to 8 {@code
   * decodeMapByKey} is {@code Map.fromList <$> decodeCollection}, the pairs in wire order, and
   * {@code Map.fromList} keeps the last value of a repeated key (cardano-ledger {@code a8202cd7f3},
   * {@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:762-768,
   * :800-820}; {@code Withdrawals}, {@code libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:
   * 980-982}; {@code cardano-ledger-conway-1.22.1.0}: {@code Decoder.hs:737-743, :775-795}, {@code
   * Address.hs:973-975}). The repeat replaces the coin of the account's entry, which keeps its
   * first position and its one witness; this reader used to keep the first coin.
   */
  private static long sumWithdrawals(
      CborReader r,
      List<byte[]> witnesses,
      List<Transaction.Withdrawal> entries,
      boolean preConway) {
    // Retain the legacy uint64 aggregate for callers of Transaction.withdrawals(). Value
    // conservation must sum the entries exactly; this aggregate can wrap modulo 2^64.
    long total = 0;
    // Reward accounts are byte strings whose Java equality is reference-based: dedupe on content,
    // exactly as decodeInputs does for (tx_id, index). The value is the account's index in
    // `entries`, for the pre-Conway last-wins replacement.
    Map<BytesKey, Integer> seen = new HashMap<>();
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      byte[] account = readRewardAccount(r);
      long coin = r.readUInt();
      Integer earlier = seen.putIfAbsent(BytesKey.of(account), entries.size());
      if (earlier != null) {
        if (preConway) {
          // pre-Conway decodeIsListByKey builds the map without failing, and the last coin wins
          total += coin - entries.get(earlier).coin();
          entries.set(earlier, new Transaction.Withdrawal(account, coin));
          continue;
        }
        throw new IllegalStateException(
            "duplicate reward account in withdrawals map (Conway maps enforce no duplicates)");
      }
      entries.add(new Transaction.Withdrawal(account, coin));
      addRewardAccountWitness(account, witnesses);
      total += coin;
    }
    return total;
  }

  /**
   * Read a {@code reward_account} — a 29-byte stake address (1 header byte ‖ 28-byte credential) —
   * rejecting any other length. cardano-node's {@code RewardAcnt} decoder requires it (the
   * wrong-length-hash / Poison-Piggy class); accepting a malformed one would admit a withdrawal the
   * network rejects at decode. Found by the tx-fuzzer (lode/research/fuzzing/).
   *
   * <p>Also the reader of a pool registration's reward account (N8), the same Haskell type: {@code
   * sppAccountAddress} is an {@code AccountAddress} ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:460, :706} at cardano-ledger
   * {@code a8202cd7f3}), whose decoder leaves no byte over ({@code decodeAccountAddressT}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:938-955}; {@code
   * cardano-ledger-conway-1.22.1.0}: {@code Address.hs:931-948}). The stake fold's reader ({@code
   * StakeDelegationCerts}) applies the same length.
   */
  private static byte[] readRewardAccount(CborReader r) {
    byte[] account = bytes(r.readByteString());
    if (account.length != 29) {
      throw new IllegalStateException(
          "reward_account must be 29 bytes (header + hash28), got " + account.length);
    }
    return account;
  }

  /**
   * Read a pool registration's reward account: 29 bytes ({@link #readRewardAccount}) whose header
   * is an account address's, {@code e0}, {@code e1}, {@code f0} or {@code f1} (Q16). {@code
   * sppAccountAddress} is an {@code AccountAddress}, decoded by {@code fromCborAccountAddress},
   * whose {@code decodeAccountAddressT} fails unless {@code header .&. 0b11101110 == 0b11100000}
   * (cardano-ledger {@code a8202cd7f3}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:387-389, :930-932, :944-947}; {@code
   * cardano-ledger-conway-1.22.1.0}: {@code :387-389, :923-925, :937-940}), at every decoder
   * version. So a registration whose account is, say, an enterprise address does not decode, and
   * nor does its block. The stake fold's reader ({@code StakeDelegationCerts}) applies the same
   * rule.
   */
  private static byte[] readPoolRewardAccount(CborReader r) {
    byte[] account = readRewardAccount(r);
    if (!Addresses.isAccountAddress(account)) {
      throw new IllegalStateException(
          "pool reward_account is not an account address (header e0, e1, f0 or f1): header "
              + String.format("%02x", account[0] & 0xff));
    }
    return account;
  }

  /**
   * A reward account is a 29-byte stake address (header ‖ 28-byte hash); require its key-hash
   * unless the credential is a script (header bit 4 set — script-authorized, deferred).
   */
  private static void addRewardAccountWitness(byte[] rewardAccount, List<byte[]> witnesses) {
    if (rewardAccount.length == 29 && (rewardAccount[0] & 0x10) == 0) {
      witnesses.add(Arrays.copyOfRange(rewardAccount, 1, 29));
    }
  }

  /** Decode the {@code transaction_witness_sets} block segment. */
  public static List<WitnessSet> decodeWitnessSets(byte[] segment) {
    return decodeWitnessSets(MemorySegment.ofArray(segment));
  }

  /**
   * Zero-copy overload of {@link #decodeWitnessSets(byte[])}: decode the witness-sets segment
   * directly off a {@link MemorySegment} (e.g. a chunk slice), avoiding the top-level {@code
   * byte[]} copy. The per-witness key/signature byte strings are still materialised into the
   * returned sets.
   */
  public static List<WitnessSet> decodeWitnessSets(MemorySegment segment) {
    return decodeWitnessSets(segment, 9);
  }

  /**
   * As {@link #decodeWitnessSets(MemorySegment, int)}, for a block decoded at {@code
   * decoderVersion}: each witness set ends where the node's decoder at that version ends it ({@link
   * TxPartGrammar}) and is read normalized, so a redeemer's {@code ex_units} framed header-first
   * ({@code 9f ff mem steps}, valid below 12) is read, not misplaced (WS77).
   */
  public static List<WitnessSet> decodeWitnessSets(
      MemorySegment segment, int protocolMajor, int decoderVersion) {
    CborReader r = new CborReader(segment);
    List<WitnessSet> sets = new ArrayList<>();
    forEachItem(
        r,
        () ->
            sets.add(
                decodeWitnessSet(
                    TxPartGrammar.readPart(r, TxPartGrammar.Part.WITNESS_SET, decoderVersion),
                    protocolMajor)));
    return sets;
  }

  /**
   * As {@link #decodeWitnessSets(MemorySegment)}, at {@code protocolMajor}. See {@link
   * #decodeTransaction(byte[], int)}.
   */
  public static List<WitnessSet> decodeWitnessSets(MemorySegment segment, int protocolMajor) {
    CborReader r = new CborReader(segment);
    List<WitnessSet> sets = new ArrayList<>();
    forEachItem(r, () -> sets.add(decodeWitnessSet(r, protocolMajor)));
    return sets;
  }

  /**
   * The verbatim transaction bodies of a {@code transaction_bodies} block segment of a Shelley to
   * Conway block, each ending where the node's decoder (version 9) ends it — not {@link #rawItems},
   * which a header-first record ({@code 9f ff f1 … fk}) misplaces (WS75, TxPartGrammar).
   */
  public static List<byte[]> rawBodies(byte[] bodiesSegment) {
    return TxPartGrammar.items(
        bodiesSegment, TxPartGrammar.Part.BODY, ConwayBlockBody.CONWAY_DECODER_VERSION);
  }

  /** As {@link #rawBodies}, for a {@code transaction_witness_sets} segment. */
  public static List<byte[]> rawWitnessSets(byte[] witnessSetsSegment) {
    return TxPartGrammar.items(
        witnessSetsSegment, TxPartGrammar.Part.WITNESS_SET, ConwayBlockBody.CONWAY_DECODER_VERSION);
  }

  /**
   * Split an array into the raw CBOR bytes of each element, at structural item boundaries. Not for
   * a block's {@code transaction_bodies} or {@code transaction_witness_sets} segment: use {@link
   * #rawBodies} / {@link #rawWitnessSets} (WS75).
   */
  public static List<byte[]> rawItems(byte[] arraySegment) {
    CborReader r = new CborReader(MemorySegment.ofArray(arraySegment));
    List<byte[]> items = new ArrayList<>();
    forEachItem(r, () -> items.add(bytes(r.readRawItem())));
    return items;
  }

  /** The transaction id — Blake2b-256 of the transaction body's CBOR (the key its outputs use). */
  public static byte[] txId(byte[] bodyBytes) {
    return Blake2b.hash256(bodyBytes);
  }

  /**
   * The raw CBOR of each transaction output (body key 1), in order — for re-serving outputs created
   * by a followed block as UTxO entries without re-encoding (the block's bytes are already the
   * era's TxOut form).
   */
  public static List<byte[]> rawOutputs(byte[] bodyBytes) {
    // WS75: the outputs are cut from the normalized body, so a value record framed header-first
    // comes back definite (same length) — the form every bean TxOut reader decodes.
    byte[] outputsArray = rawAtBodyKey(bodyBytes, 1);
    return outputsArray == null ? List.of() : rawItems(outputsArray);
  }

  /** The raw CBOR of the collateral-return output (body key 16), or {@code null} if absent. */
  public static byte[] rawCollateralReturn(byte[] bodyBytes) {
    return rawAtBodyKey(bodyBytes, 16);
  }

  /**
   * As {@link #rawOutputs}, but each output's <b>original</b> bytes: the slices the transaction
   * carries, a value record framed header-first included (WS80). The items are found in the
   * normalized view and cut from {@code bodyBytes}; the normalization keeps every output's length
   * and offset ({@link TxPartGrammar#normalize}). For a reader of the bytes, normalize them first
   * ({@link TxPartGrammar#normalizeOutput}).
   */
  public static List<byte[]> originalOutputs(byte[] bodyBytes) {
    long[] at = rangeAtBodyKey(bodyBytes, 1);
    if (at == null) {
      return List.of();
    }
    byte[] view = TxPartGrammar.normalize(bodyBytes, TxPartGrammar.Part.BODY);
    CborReader r = new CborReader(MemorySegment.ofArray(view), at[0], at[1]);
    List<byte[]> items = new ArrayList<>();
    forEachItem(
        r,
        () -> {
          long start = r.position();
          r.skipValue();
          items.add(Arrays.copyOfRange(bodyBytes, (int) start, (int) r.position()));
        });
    return items;
  }

  /** As {@link #rawCollateralReturn}, the original bytes (see {@link #originalOutputs}). */
  public static byte[] originalCollateralReturn(byte[] bodyBytes) {
    long[] at = rangeAtBodyKey(bodyBytes, 16);
    return at == null ? null : Arrays.copyOfRange(bodyBytes, (int) at[0], (int) at[1]);
  }

  /**
   * The distinct transaction inputs at body map {@code key} (0 = spent inputs, 13 = collateral
   * inputs), decoded <em>leniently</em> for era-agnostic UTxO replay: only the requested key is
   * read, so the body may carry any other (era-specific) keys this strict Conway decoder would
   * reject — e.g. key 6 {@code update}, present in Alonzo/Babbage bodies but removed in Conway.
   * Returns an empty list when the key is absent.
   *
   * <p>Crucially it mirrors <em>pre-Conway</em> {@code decodeSet}, which silently collapses
   * duplicate array elements; only Conway's {@code decodeSetEnforceNoDuplicates} (TX-14, see {@link
   * #decodeInputs}) rejects them. Real historical Babbage transactions on Preview carry duplicate
   * input array elements, so a strict decode would (wrongly) reject a chain block. Here we return
   * the <em>distinct</em> inputs, order preserved, never throwing — the set of UTxO entries to
   * consume.
   *
   * <p>This does not weaken {@link #decodeBody}/{@link #decodeInputs}: those remain strict for
   * Conway validation and its negative tests. This is a replay-only projection.
   */
  public static List<Transaction.Input> bodyInputs(byte[] bodyBytes, int key) {
    byte[] raw = rawAtBodyKey(bodyBytes, key);
    if (raw == null) {
      return List.of();
    }
    CborReader r = new CborReader(MemorySegment.ofArray(raw));
    List<Transaction.Input> inputs = new ArrayList<>();
    // Transaction.Input implements content-based equals/hashCode; dedupe on the value itself.
    Set<Transaction.Input> seen = new HashSet<>();
    StrictCborReader sr = new StrictCborReader(r);
    forEachSetItem(
        r,
        () -> {
          boolean indef = sr.readRecordHeader(2); // [tx_id, index]
          byte[] txId = bytes(r.readByteString());
          long index = r.readUInt();
          sr.readRecordEnd(indef);
          Transaction.Input in = new Transaction.Input(txId, index);
          if (seen.add(in)) {
            inputs.add(in);
          }
        });
    return inputs;
  }

  /** The {@code [start, end)} offsets of the body map value at {@code wantKey}, or {@code null}. */
  private static long[] rangeAtBodyKey(byte[] bodyBytes, int wantKey) {
    CborReader r = bodyReader(bodyBytes);
    long n = r.readMapHeader();
    boolean indef = n < 0;
    for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
      long key = r.readUInt();
      long start = r.position();
      r.skipValue();
      if (key == wantKey) {
        return new long[] {start, r.position()};
      }
    }
    return null;
  }

  /**
   * The raw CBOR of the transaction-body map value at {@code wantKey}, or {@code null} if absent.
   */
  private static byte[] rawAtBodyKey(byte[] bodyBytes, int wantKey) {
    CborReader r = bodyReader(bodyBytes);
    long n = r.readMapHeader();
    boolean indef = n < 0;
    for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
      long key = r.readUInt();
      if (key == wantKey) {
        return bytes(r.readRawItem());
      }
      r.skipValue();
    }
    return null;
  }

  /** Decode a single witness set from its raw bytes, under the Conway (PV 9) redeemer rule. */
  public static WitnessSet decodeWitnessSet(byte[] witnessBytes) {
    return decodeWitnessSet(witnessBytes, 9);
  }

  /**
   * As {@link #decodeWitnessSet(byte[])}, at {@code protocolMajor}. From PV 9 a present redeemer
   * container must be non-empty, and so must a present vkey-witness or Plutus-script field, and a
   * Plutus-script field holds no script twice. At PV 12 the list form of the redeemers is refused,
   * and a vkey witness held twice. Below PV 9 the historical decoder is unchanged. The list form
   * stays legal on this Conway decoder below PV 12.
   */
  public static WitnessSet decodeWitnessSet(byte[] witnessBytes, int protocolMajor) {
    return decodeWitnessSet(witnessBytes, protocolMajor, false);
  }

  /**
   * As {@link #decodeWitnessSet(byte[], int)}, for a transaction of the Leios prototype {@code
   * generation}: from {@link LeiosPrototype#W42} at protocol version 12 or later a redeemer tag 6
   * is a guarding redeemer ({@link WitnessSet.Redeemer.Tag#GUARD}), as the Dijkstra purpose decoder
   * reads it (cardano-ledger {@code 505fa722} {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:173-182}, {@code 6 ->
   * DijkstraGuarding}). Before W41 tag 6 stays refused, the owner's deferral of 2026-10-14 (no W36
   * transaction can carry a valid guarding redeemer), and below 12 it is not a Conway tag ({@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/Scripts.hs:292-300} at the pin {@code a8202cd7f3}).
   * Witness-set key 8 is not read here: it stays an unknown key of this Conway decoder.
   */
  public static WitnessSet decodeWitnessSet(
      byte[] witnessBytes, int protocolMajor, LeiosPrototype generation) {
    return decodeWitnessSet(
        witnessBytes, protocolMajor, protocolMajor >= 12 && generation.atLeast(LeiosPrototype.W42));
  }

  private static WitnessSet decodeWitnessSet(
      byte[] witnessBytes, int protocolMajor, boolean guardingRedeemers) {
    CborReader r =
        new CborReader(
            MemorySegment.ofArray(
                TxPartGrammar.normalize(witnessBytes, TxPartGrammar.Part.WITNESS_SET)));
    WitnessSet decoded = decodeWitnessSet(r, protocolMajor, guardingRedeemers);
    // The witness set is one item (the node's decodeFull is total). A reader that stopped early —
    // a record whose break was left behind ends a list, then the map, one level too soon — must not
    // pass with the rest of the set silently dropped (a script or a witness lost).
    if (r.hasRemaining()) {
      throw new IllegalStateException("trailing bytes after transaction_witness_set");
    }
    return decoded;
  }

  /**
   * A reader over {@code body} as bean's structural decoders need it: {@link
   * TxPartGrammar#normalize}d, so a record framed header-first ({@code 9f ff f1 … fk}, valid below
   * decoder version 12) reads as the definite record it is (WS75). Item lengths are unchanged;
   * anything hashed (the transaction id) is hashed over the verbatim {@code body}.
   */
  static CborReader bodyReader(byte[] body) {
    return new CborReader(
        MemorySegment.ofArray(TxPartGrammar.normalize(body, TxPartGrammar.Part.BODY)));
  }

  /**
   * Decode the {@code auxiliary_data_set} block segment — a map {@code {tx_index =>
   * auxiliary_data}} — into the raw aux-data bytes by index (transactions without aux data are
   * absent).
   */
  public static Map<Integer, byte[]> decodeAuxiliaryDataSet(byte[] segment) {
    // WS75: each value ends where the node's decoder (version 9) ends it — a list form framed
    // header-first (`9f ff <metadata> <scripts>`) is valid there (TxPartGrammar).
    return new HashMap<>(
        TxPartGrammar.auxiliaryDataSet(segment, ConwayBlockBody.CONWAY_DECODER_VERSION));
  }

  /**
   * Decode the {@code invalid_transactions} block segment: the indices of transactions that failed
   * phase-2 (so their collateral, not their inputs, is consumed). Callers skip applying these for
   * now.
   */
  public static Set<Integer> decodeInvalidTransactions(byte[] segment) {
    return decodeInvalidTransactions(MemorySegment.ofArray(segment));
  }

  /**
   * Zero-copy overload of {@link #decodeInvalidTransactions(byte[])} over a {@link MemorySegment}.
   */
  public static Set<Integer> decodeInvalidTransactions(MemorySegment segment) {
    CborReader r = new CborReader(segment);
    Set<Integer> invalid = new HashSet<>();
    StrictCborReader sr = new StrictCborReader(r);
    forEachItem(r, () -> invalid.add(sr.readWord32()));
    return invalid;
  }

  // ----- internals -----

  private static List<Transaction.Input> decodeInputs(CborReader r, boolean preConway) {
    List<Transaction.Input> inputs = new ArrayList<>();
    // Conway (decoder version 9+) decodes these `set<transaction_input>` fields with
    // decodeSetEnforceNoDuplicates: a duplicate element FAILS to decode, so cardano-node rejects
    // the whole transaction at deserialization. We mirror that — collect into a List but throw on
    // a repeated (tx_id, index) — so bean does not admit/diffuse a duplicate-input transaction the
    // network rejects (TX-14, audit 2026-06-13). Applies to inputs (key 0), collateral inputs
    // (key 13) and reference inputs (key 18), the three set-typed input fields. (Transaction.Input
    // is a record over a byte[] with content-based equals/hashCode, so we dedupe on the value.)
    //
    // Pre-Conway (preConway=true) those fields used plain decodeSet, which silently COLLAPSES
    // duplicate elements — real historical Babbage transactions carry duplicate input array
    // elements — so for a multi-era replay we dedupe (skip the repeat) instead of rejecting.
    Set<Transaction.Input> seen = new HashSet<>();
    StrictCborReader sr = new StrictCborReader(r);
    forEachSetItem(
        r,
        !preConway,
        () -> {
          // decodeRecordNamed "TxIn" (const 2), either spelling (TxIn.hs:126-131, a8202cd7f3).
          boolean indef = sr.readRecordHeader(2); // [tx_id, index]
          // transaction_id is hash32 — exactly 32 bytes. cardano-node's Hash decoder rejects any
          // other length (it does NOT truncate); a wrong-length id is off-grammar and would never
          // resolve to a real UTxO, so reject it here rather than admit/diffuse a tx the network
          // drops at deserialization. This is the Poison-Piggy class (over-length hash mishandled);
          // found by the tx-fuzzer (lode/research/fuzzing/), regression
          // Regression_input_txid_length.
          byte[] txId = ConwayCbor.readHash(r, 32, "transaction_id");
          // The index is a TxIx = Word16 at every decoder version at the pin (BaseTypes.hs:925-928,
          // TxIn.hs:126-131; cardano-ledger f25728ecfd).
          long index = ConwayCbor.readWord16(r, "transaction input index");
          sr.readRecordEnd(indef);
          Transaction.Input in = new Transaction.Input(txId, index);
          if (!seen.add(in)) {
            if (preConway) {
              return; // pre-Conway decodeSet collapses duplicates
            }
            throw new IllegalStateException(
                "duplicate transaction input in set (Conway sets enforce no duplicates)");
          }
          inputs.add(in);
        });
    return inputs;
  }

  private static List<Transaction.Output> decodeOutputs(
      CborReader r, boolean preConway, int addressVersion, boolean allowEmptyMultiAssetTop) {
    List<Transaction.Output> outputs = new ArrayList<>();
    forEachItem(
        r,
        () ->
            outputs.add(
                ConwayOutputCodec.decodeSizedOutput(
                    r, preConway, addressVersion, allowEmptyMultiAssetTop)));
    return outputs;
  }

  /**
   * Decode a single raw Conway TxOut (the verbatim CBOR the off-heap {@code RawUtxoStore} keeps) to
   * a resolved {@link UtxoEntry}. The TxOut wire codec lives in {@link ConwayOutputCodec}; this is
   * the established public entry point the off-heap UTxO view and the tests call.
   */
  public static UtxoEntry decodeTxOutEntry(byte[] conwayTxOut) {
    return ConwayOutputCodec.decodeTxOutEntry(conwayTxOut);
  }

  private static WitnessSet decodeWitnessSet(CborReader r, int protocolMajor) {
    return decodeWitnessSet(r, protocolMajor, false);
  }

  /**
   * A vkey-witness dedup key: the 32-byte key and 64-byte signature compared by content, with the
   * combined hash memoized at construction so set probes never rehash the arrays.
   */
  private record VkeyWitKey(byte[] vkey, byte[] sig, int hash) {
    VkeyWitKey(byte[] vkey, byte[] sig) {
      this(vkey, sig, 31 * Arrays.hashCode(vkey) + Arrays.hashCode(sig));
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof VkeyWitKey k && Arrays.equals(vkey, k.vkey) && Arrays.equals(sig, k.sig);
    }

    @Override
    public int hashCode() {
      return hash;
    }
  }

  private static WitnessSet decodeWitnessSet(
      CborReader r, int protocolMajor, boolean guardingRedeemers) {
    List<WitnessSet.VkeyWitness> vkeyWitnesses = new ArrayList<>();
    List<WitnessSet.BootstrapWitness> bootstrapWitnesses = new ArrayList<>();
    boolean[] bootstrapWitnessesPresent = {false};
    List<WitnessSet.NativeScriptWitness> nativeScripts = new ArrayList<>();
    List<WitnessSet.PlutusScript> plutusV1 = new ArrayList<>();
    List<WitnessSet.PlutusScript> plutusV2 = new ArrayList<>();
    List<WitnessSet.PlutusScript> plutusV3 = new ArrayList<>();
    List<byte[]> plutusDatums = new ArrayList<>();
    List<WitnessSet.Redeemer> redeemers = new ArrayList<>();
    // F3: the witness_set is a SparseKeyed map in the node — a duplicate key is rejected.
    forEachMapEntryNoDuplicateKeys(
        r,
        key -> {
          switch (key) {
            case 0 -> { // vkey witnesses
              // decodeRecordNamed "WitVKey" (const 2) (Keys/WitVKey.hs:106-110, a8202cd7f3).
              StrictCborReader sr = new StrictCborReader(r);
              // From PV 12 the field holds no witness twice (A7): addrWitsSetDecoder is then
              // decodeNonEmptySetLikeEnforceNoDuplicates (Alonzo/TxWits.hs:616-627), and two
              // witnesses are one element when key and signature are equal (WitVKey.hs:61,
              // :71-81). Below 12 it is Set.fromList, which keeps one of them: no failure, and
              // the copies kept here verify alike. The same key under another signature is a
              // second element at every version.
              Set<VkeyWitKey> seen = protocolMajor >= 12 ? new HashSet<>() : null;
              forEachSetItem(
                  r,
                  protocolMajor >= 9,
                  () -> {
                    boolean indef = sr.readRecordHeader(2);
                    // Context-free decode (gouroboros ledger/common/witness.go): each field
                    // is the classical Ed25519 length (Keys/WitVKey.hs:106-109) or a
                    // well-formed CIP-0206 object; whether the network accepts the object
                    // is PqWitnessValidator's decision at validation, not the decoder's.
                    byte[] vkey = bytes(r.readByteString());
                    // IOG profile (armed at boot only on an IOG network): a raw ML-DSA-44 key
                    // is the field's shape there; acceptance is PqWitnessValidator's gate.
                    boolean iogVkey =
                        PqWitnessValidator.iogDecodeArmed()
                            && vkey.length == PqWitnessValidator.IOG_VKEY_SIZE;
                    if (vkey.length != 32
                        && !iogVkey
                        && !PqSignatures.isSignaturePublicKeyObject(vkey)) {
                      throw new TxFieldRefused(
                          "vkey witness vkey must be 32 bytes or a post-quantum key object, got "
                              + vkey.length
                              + " bytes");
                    }
                    byte[] signature = bytes(r.readByteString());
                    boolean iogSig =
                        PqWitnessValidator.iogDecodeArmed()
                            && signature.length == PqWitnessValidator.IOG_SIG_SIZE;
                    if (signature.length != 64
                        && !iogSig
                        && !PqSignatures.isSignatureObject(signature)) {
                      throw new TxFieldRefused(
                          "vkey witness signature must be 64 bytes or a post-quantum signature"
                              + " object, got "
                              + signature.length
                              + " bytes");
                    }
                    sr.readRecordEnd(indef);
                    if (seen != null && !seen.add(new VkeyWitKey(vkey, signature))) {
                      throw new IllegalStateException(
                          "duplicate vkey witness in set (from PV 12 the set enforces no"
                              + " duplicates)");
                    }
                    vkeyWitnesses.add(new WitnessSet.VkeyWitness(vkey, signature));
                  });
              requireNonEmptyField(protocolMajor, vkeyWitnesses.isEmpty(), "vkey witnesses");
            }
            case 1 -> { // native_scripts
              // From PV 12 a native-script field holds no script twice: nativeScriptsDecoder is
              // noDuplicateNonEmptySetAsMapDecoderAnn keyed by hashScript (Alonzo/TxWits.hs:700-715
              // at 505fa722). The scripts hash by their canonical definite-length encoding, so a
              // script framed definitely and the same script framed indefinitely are one element.
              Set<BytesKey> seenNativeScriptHashes = protocolMajor >= 12 ? new HashSet<>() : null;
              forEachSetItem(
                  r,
                  protocolMajor >= 9,
                  () -> {
                    byte[] raw = bytes(r.readRawItem());
                    NativeScript decoded = NativeScript.decodeChecked(raw, protocolMajor);
                    if (seenNativeScriptHashes != null
                        && !seenNativeScriptHashes.add(
                            BytesKey.of(NativeScript.hashOf(canonicalNativeScript(decoded))))) {
                      throw new CborException("duplicate native_script in witness_set key 1");
                    }
                    nativeScripts.add(
                        new WitnessSet.NativeScriptWitness(NativeScript.hashOf(raw), decoded, raw));
                  });
              requireNonEmptyField(protocolMajor, nativeScripts.isEmpty(), "native scripts");
            }
            case 2 -> { // bootstrap_witness (set): every item decodes, or the set does not
              bootstrapWitnessesPresent[0] = true;
              // From PV 12 the key-2 reader enforces no duplicates by address root
              // (addrWitsSetDecoder, Alonzo/TxWits.hs:630-658 at 505fa722): two witnesses are one
              // element when the Byron address root their vkey, chain code and attributes rebuild
              // is equal, whatever their wire framing.
              Set<BytesKey> seenRoots = protocolMajor >= 12 ? new HashSet<>() : null;
              forEachSetItem(
                  r,
                  protocolMajor >= 9,
                  () -> {
                    WitnessSet.BootstrapWitness bw =
                        decodeBootstrapWitness(bytes(r.readRawItem()), protocolMajor);
                    if (seenRoots != null
                        && bw instanceof WitnessSet.BootstrapWitness.Valid v
                        && !seenRoots.add(BytesKey.of(v.addressRoot()))) {
                      throw new CborException("duplicate bootstrap_witness address root");
                    }
                    bootstrapWitnesses.add(bw);
                  });
              requireNonEmptyField(
                  protocolMajor, bootstrapWitnesses.isEmpty(), "bootstrap witnesses");
            }
            case 3 -> { // plutus_v1_script (set)
              readPlutusScripts(r, protocolMajor, WitnessSet.PlutusScript.Language.V1, plutusV1);
              requireNonEmptyField(protocolMajor, plutusV1.isEmpty(), "Plutus V1 scripts");
            }
            case 4 -> { // plutus_data (set / list)
              // From PV 12 the key-4 reader is noDuplicatesDatsDecoder
              // (noDuplicateNonEmptySetAsMapDecoderAnn keyed by hashData, Alonzo/TxWits.hs:334-362
              // at 505fa722). Below PV 12 Map.fromElems hashData collapses duplicates without
              // failing.
              Set<BytesKey> seenDatumHashes = protocolMajor >= 12 ? new HashSet<>() : null;
              forEachSetItem(
                  r,
                  protocolMajor >= 9,
                  () -> {
                    byte[] rawDatum = bytes(r.readRawItem());
                    if (seenDatumHashes != null
                        && !seenDatumHashes.add(BytesKey.of(Blake2b.hash256(rawDatum)))) {
                      throw new CborException("duplicate plutus_data hash in witness_set key 4");
                    }
                    plutusDatums.add(rawDatum);
                  });
              requireNonEmptyField(protocolMajor, plutusDatums.isEmpty(), "Plutus data");
            }
            case 5 -> { // redeemers. PV12 refuses a non-map here; the list form stays legal below.
              if (protocolMajor >= 12 && r.peekMajorType() != 5) {
                throw new IllegalStateException(
                    "List encoding of redeemers not supported starting with PV 12");
              }
              decodeRedeemers(r, redeemers, protocolMajor >= 9, guardingRedeemers);
            }
            case 6 -> { // plutus_v2_script (set)
              readPlutusScripts(r, protocolMajor, WitnessSet.PlutusScript.Language.V2, plutusV2);
              requireNonEmptyField(protocolMajor, plutusV2.isEmpty(), "Plutus V2 scripts");
            }
            case 7 -> { // plutus_v3_script (set)
              readPlutusScripts(r, protocolMajor, WitnessSet.PlutusScript.Language.V3, plutusV3);
              requireNonEmptyField(protocolMajor, plutusV3.isEmpty(), "Plutus V3 scripts");
            }
            // F4: the witness_set is a SparseKeyed map in the node — an unknown key is rejected,
            // not
            // skipped (mirrors the strict transaction_body default above).
            default -> throw new IllegalStateException("unknown witness_set key " + key);
          }
        });
    return new WitnessSet(
        vkeyWitnesses,
        bootstrapWitnesses,
        bootstrapWitnessesPresent[0],
        nativeScripts,
        plutusV1,
        plutusV2,
        plutusV3,
        plutusDatums,
        redeemers);
  }

  /**
   * From PV 9 a vkey-witness field and a Plutus-script field that are present are not empty (A7).
   * Key 0 is then {@code addrWitsSetDecoder}, {@code decodeNonEmptyList} below decoder version 12
   * and {@code decodeNonEmptySetLikeEnforceNoDuplicates} from it ({@code Alonzo/TxWits.hs:616-627}
   * at {@code a8202cd7f3}; {@code "Empty list found, expected non-empty"}, {@code
   * Decoding/Decoder.hs:545-550}); keys 3, 6 and 7 are {@code scriptDecoderV9} ({@code
   * TxWits.hs:737-754}, {@code "Empty list of scripts is not allowed"}). {@code
   * cardano-ledger-conway-1.22.1.0} has the same rules ({@code TxWits.hs:610-625, :700-722}). Below
   * PV 9 the readers are {@code decodeList} and {@code scriptDecoder}, which take an empty list, so
   * the historical decoder is unchanged. The field is empty in each of its spellings: a definite or
   * an indefinite list, under the set tag or not.
   *
   * <p>The native-script, bootstrap-witness and datum fields (keys 1, 2 and 4) have the same rule
   * (J2): {@code nativeScriptsDecoder} ({@code TxWits.hs:689-705}), {@code setOrListWitsDecoder}
   * ({@code :629-635}, {@code addrWitsSetDecoder} from 9) and the {@code TxDatsRaw} reader ({@code
   * :337-356}) are a non-empty list from decoder version 9 and {@code decodeList} below it; the
   * relays' tag has the same ({@code TxWits.hs:329-348, :610-648, :663-679}).
   */
  private static void requireNonEmptyField(int protocolMajor, boolean empty, String field) {
    if (empty && protocolMajor >= 9) {
      throw new IllegalStateException(
          "the " + field + " field is present and empty (not allowed from PV 9)");
    }
  }

  /**
   * Read a Plutus-script witness field (key 3, 6 or 7) of {@code language} into {@code out}.
   *
   * <p><b>From PV 9 the field holds no script twice (E7).</b> Its reader is then {@code
   * scriptDecoderV9}, {@code decodeMapLikeEnforceNoDuplicates} keyed by the script hash, which
   * fails when the map is smaller than the number of scripts read (cardano-ledger {@code
   * a8202cd7f3}, {@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:733-754}; {@code
   * Decoding/Decoder.hs:824-846, :1033-1053}; {@code cardano-ledger-conway-1.22.1.0}: {@code
   * TxWits.hs:700-722}, {@code Decoder.hs:799-821, :1008-1028}). The hash covers the language tag
   * and the bytes ({@link WitnessSet.PlutusScript#scriptHash}), so within one field two scripts are
   * one element exactly when their bytes are equal, and the bytes are compared. Below PV 9 the
   * reader is {@code scriptDecoder}, {@code Map.fromList} ({@code TxWits.hs:756-764}), which keeps
   * one of them without failing; the copies kept here have one hash, so the historical decoder is
   * unchanged.
   */
  private static void readPlutusScripts(
      CborReader r,
      int protocolMajor,
      WitnessSet.PlutusScript.Language language,
      List<WitnessSet.PlutusScript> out) {
    Set<java.nio.ByteBuffer> seen = protocolMajor >= 9 ? new HashSet<>() : null;
    forEachSetItem(
        r,
        protocolMajor >= 9,
        () -> {
          byte[] script = bytes(r.readByteString());
          if (seen != null && !seen.add(java.nio.ByteBuffer.wrap(script))) {
            throw new IllegalStateException(
                "Plutus "
                    + language
                    + " script held twice in the witness set (from PV 9 the"
                    + " field enforces no duplicates)");
          }
          out.add(new WitnessSet.PlutusScript(language, script));
        });
  }

  /**
   * Decode one bootstrap witness, the bytes of one item of witness-set key 2.
   *
   * <p><b>An item that does not decode fails the witness set (X16).</b> Upstream reads it with
   * {@code decodeRecordNamed "BootstrapWitness" (const 4)}: four fields, a key, a signature, a
   * chain code and the attributes ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Keys/Bootstrap.hs:109-113} at {@code a8202cd7f3};
   * {@code cardano-ledger-conway-1.22.1.0}: {@code :85-88}), and a witness set holding an item that
   * decoder fails does not decode, which fails the block ({@code
   * Alonzo/BlockBody/Internal.hs:221-230}). This reader used to keep such an item as {@code
   * BootstrapWitness.Malformed} for a later, default-off rule to judge, so with the default posture
   * the transaction was applied. The owner ruled on 2026-10-13 that every transaction decode error
   * refuses the block; the exception now propagates.
   */
  private static WitnessSet.BootstrapWitness decodeBootstrapWitness(byte[] raw) {
    return decodeBootstrapWitness(raw, 0);
  }

  private static WitnessSet.BootstrapWitness decodeBootstrapWitness(byte[] raw, int protocolMajor) {
    CborReader witness = new CborReader(MemorySegment.ofArray(raw));
    // decodeRecordNamed "BootstrapWitness" (const 4) (Keys/Bootstrap.hs:109-113, a8202cd7f3),
    // either spelling; a wrong arity throws.
    StrictCborReader sr = new StrictCborReader(witness);
    boolean indef = sr.readRecordHeader(4);
    byte[] vkey = bytes(witness.readByteString());
    byte[] signature = bytes(witness.readByteString());
    byte[] chainCode = bytes(witness.readByteString());
    // From PV 12 DecCBOR ChainCode enforces a 32-byte chain code (Keys/Bootstrap.hs:79-85 at
    // 505fa722); below it any byte-string length enters bootstrapWitKeyHash verbatim.
    if (protocolMajor >= 12 && chainCode.length != 32) {
      throw new CborException(
          "bootstrap_witness chain_code must be 32 bytes, got " + chainCode.length);
    }
    byte[] attributes = bytes(witness.readByteString());
    sr.readRecordEnd(indef);
    if (witness.hasRemaining()) {
      throw new IllegalStateException("trailing bytes after bootstrap witness");
    }
    if (vkey.length != 32) {
      throw new IllegalStateException(
          "bootstrap witness vkey must be 32 bytes, got " + vkey.length);
    }
    if (signature.length != 64) {
      throw new IllegalStateException(
          "bootstrap witness signature must be 64 bytes, got " + signature.length);
    }
    return new WitnessSet.BootstrapWitness.Valid(vkey, signature, chainCode, attributes);
  }

  /**
   * The canonical definite-length encoding of a decoded native script, for duplicate detection
   * only: two scripts that differ only in wire framing (a definite array header versus an
   * indefinite one, nested or not) encode identically, so from PV 12 they are one set element. The
   * stored witness keeps the verbatim bytes (and their hash); this never leaves the decoder.
   * Package-visible for its byte-identity test.
   */
  static byte[] canonicalNativeScript(NativeScript script) {
    CborWriter w = new CborWriter();
    writeCanonicalNativeScript(w, script);
    return w.toByteArray();
  }

  /**
   * Write {@code root} canonically, ITERATIVELY (CBOR-DEPTH). The native-script grammar has no
   * depth limit upstream (only {@code maxTxSize}), and a {@code script_all} level costs 3 bytes, so
   * a peer transaction nests hundreds of thousands of levels. The recursive form of this walk spent
   * one JVM frame per level and overflowed a 1 MiB thread stack at about 5 000 levels — a real
   * preprod transaction (slot 133883340) nests 5 383 — and the {@link StackOverflowError} escaped
   * every {@code catch (RuntimeException)} on the admission path.
   *
   * <p>Every header is definite, so nothing is written after a node's children: a pre-order walk
   * that writes a node's header and then its children left to right writes exactly the bytes of the
   * recursive form. The work-stack holds the scripts still to write, the next one on top, so its
   * size is bounded by the number of nodes of the tree (the decoder already holds them all).
   */
  private static void writeCanonicalNativeScript(CborWriter w, NativeScript root) {
    Deque<NativeScript> pending = new ArrayDeque<>();
    pending.push(root);
    while (!pending.isEmpty()) {
      List<NativeScript> children =
          switch (pending.pop()) {
            case NativeScript.Signature s -> {
              w.writeArrayHeader(2).writeUInt(0).writeBytes(s.keyHash());
              yield List.of();
            }
            case NativeScript.All a -> {
              w.writeArrayHeader(2).writeUInt(1);
              w.writeArrayHeader(a.scripts().size());
              yield a.scripts();
            }
            case NativeScript.Any a -> {
              w.writeArrayHeader(2).writeUInt(2);
              w.writeArrayHeader(a.scripts().size());
              yield a.scripts();
            }
            case NativeScript.MOf m -> {
              w.writeArrayHeader(3).writeUInt(3).writeInt(m.required());
              w.writeArrayHeader(m.scripts().size());
              yield m.scripts();
            }
            case NativeScript.InvalidBefore b -> {
              w.writeArrayHeader(2).writeUInt(4).writeUInt(b.slot());
              yield List.of();
            }
            case NativeScript.InvalidHereafter h -> {
              w.writeArrayHeader(2).writeUInt(5).writeUInt(h.slot());
              yield List.of();
            }
            case NativeScript.RequireGuard g -> {
              Credential c = g.credential();
              w.writeArrayHeader(2)
                  .writeUInt(6)
                  .writeArrayHeader(2)
                  .writeUInt(c.isScript() ? 1 : 0)
                  .writeBytes(c.hash());
              yield List.of();
            }
          };
      // Push the children last-first so the first child is written next.
      for (ListIterator<NativeScript> it = children.listIterator(children.size());
          it.hasPrevious(); ) {
        pending.push(it.previous());
      }
    }
  }

  /**
   * True when a container header just read is empty, definite ({@code count == 0}) or indefinite
   * and already at the break. {@code tryReadBreak} does not consume a real element, so a non-empty
   * indefinite container stays positioned on its first entry.
   */
  private static boolean emptyHeader(long count, CborReader r) {
    if (count == 0) {
      return true;
    }
    return count < 0 && r.tryReadBreak();
  }

  /**
   * Decode the redeemers witness (witness-set key 5). Conway encodes redeemers as a map {@code {
   * [tag, index] => [data, ex_units] }}; earlier eras use an array {@code [ [tag, index, data,
   * ex_units], ... ]} (optionally set-tagged). Either way each redeemer carries one plutus_data and
   * ex_units {@code [mem, steps]}.
   *
   * <p><b>Deduplicate by {@code (tag, index)} — last-wins.</b> The node stores redeemers as a
   * {@code Map RdmrPtr (Data, ExUnits)} (Alonzo {@code TxWits.hs}: {@code RedeemersRaw (Map RdmrPtr
   * (Data era, ExUnits))}); the <em>legacy array</em> decoder is {@code RedeemersRaw . Map.fromList
   * <$> decodeList …}, and {@code Data.Map.fromList} keeps the <b>last</b> value for a duplicate
   * key. So a transaction whose wire redeemer <em>list</em> carries the same {@code RdmrPtr (tag,
   * index)} more than once collapses, at the node, to a single redeemer — the last one. Bean
   * previously kept every wire entry in a flat list, so it evaluated the duplicates too: the extra
   * entries inflated the V2/V3 {@code txInfoRedeemers} map a script folds over (a constant
   * safe-direction ExBudget over-count — the all-era soak's V2-SPEND +66-mem cluster) and, worse, a
   * duplicate {@code RdmrPtr} carrying a <em>different</em> redeemer {@code Data} (e.g. a
   * multi-redeemer minting policy whose later "wrong-redeemer" copies error) made bean reject a
   * transaction the chain accepted (the V1-MINT +5342-cpu cluster — bean ran the discarded
   * error-path copies). Mirror the node: fold into a {@code (tag,index) -> redeemer} map,
   * last-wins. Both the eval loop and the {@code ScriptContextBuilder} redeemers map then see
   * exactly the node's deduplicated set. Regression: {@code
   * Regression_duplicate_redeemer_pointer_dedup}.
   *
   * <p>From PV 9 ({@code requireNonEmpty}) a present container must be non-empty, both forms
   * (cardano-ledger {@code a8202cd7f3}, {@code Alonzo/TxWits.hs:552-583}: {@code Expected redeemers
   * map to be non-empty} / {@code Empty list found, expected non-empty}). The list form stays legal
   * here. Conway decode is also used below PV 12. PV 12's list refusal is the witness-set arm and
   * the Dijkstra decoders, not this method. A malformed value throws; nothing here catches {@code
   * CborException}.
   *
   * <p><b>WS51 M3: the legacy array form takes NO tag, at any protocol version.</b> Redeemers are
   * not a {@code set<…>} in the Conway CDDL, so the {@code ConwayCbor.forEachSetItem} pairing (an
   * optional tag that must be 258 when present) does not apply here — bean's rewrite of this branch
   * kept it anyway, over-lenient. Upstream's decoder ({@code Alonzo/TxWits.hs:552-563}) dispatches
   * on {@code peekTokenType}: only {@code TypeMapLenIndef}/{@code TypeMapLen} take the map form;
   * anything else — a tag token included — falls to {@code decodeListRedeemers}, whose {@code
   * decodeList} = {@code decodeCollection decodeListLenOrIndef} (cardano-ledger-binary {@code
   * Decoder.hs:536-551}) reads a list-length token directly and fails on a tag. So a
   * tag-258-wrapped legacy list must fail to decode here too — the natural {@link
   * com.zw3rk.bean.cbor.CborException} from {@link CborReader#readArrayHeader()} finding a tag
   * where it expects an array header does exactly that, with no special-cased rejection needed.
   *
   * <p>{@code guardingRedeemers}: tag 6 is the Dijkstra guarding purpose ({@link
   * #decodeWitnessSet(byte[], int, LeiosPrototype)}); otherwise it is refused, as tags 7 and above
   * always are.
   */
  private static void decodeRedeemers(
      CborReader r,
      List<WitnessSet.Redeemer> out,
      boolean requireNonEmpty,
      boolean guardingRedeemers) {
    // R5-S1-016: the (tag, index) -> out-position fold without boxing: an open-addressed
    // primitive table of (tag.ordinal() << 32) | index keys to the entries this call appends (from
    // base), last-wins by overwriting in place, first-seen order otherwise — exactly the node's
    // Map.fromList RdmrPtr fold the LinkedHashMap expressed.
    int base = out.size();
    RedeemerPointerTable ptrs = new RedeemerPointerTable();
    int ptrLen = 0;
    // R7-S1-09: StrictCborReader is a stateless facade over `r`, so one instance serves every
    // redeemer below; the ex-units pair likewise reuses one two-slot array instead of
    // allocating per redeemer.
    StrictCborReader sr = new StrictCborReader(r);
    long[] units = new long[2];
    // The map arm is the Haskell token-type dispatch (RedeemersRaw, Alonzo/TxWits.hs:556-562 at
    // 6176e413): TypeMapLen and TypeMapLenIndef take it; an 8-byte definite head (cborg
    // TypeMapLen64, 0xBB) is not listed and falls to the list arm, which refuses the major
    // mismatch. A major-type check alone would take the map arm for 0xBB.
    if (r.peekMajorType() == 5 && r.peekHeadByte() != 0xBB) { // Conway map form
      long n = r.readMapHeader();
      boolean indef = n < 0;
      if (requireNonEmpty && emptyHeader(n, r)) {
        throw new IllegalStateException("Expected redeemers map to be non-empty");
      }
      for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
        // key: [tag, index] is a CBORGroup (PlutusPurpose AsIx): decodeRecordNamed, either spelling
        // (Group.hs:33-35, Conway/Scripts.hs:292, a8202cd7f3).
        // `sr` is hoisted above (one stateless facade for the whole call).
        boolean keyIndef = sr.readRecordHeader(2);
        // redeemer_tag is 0..5 in Conway, 6 (guarding) in Dijkstra — the node decodes it as a Word8
        // enum —
        // validate the full 64-bit argument before narrowing, else a uint ≥ 2^32 whose low 32
        // bits land in 0..5 aliases a valid tag (C-CRIT-01). StrictRedeemerTagCheck remains the
        // independent default-off monitor for this domain.
        int tag = sr.readSmallTag(6);
        int index = sr.readWord32();
        sr.readRecordEnd(keyIndef);
        // value: [data, ex_units] is the pair instance, decodeTuple 2 (Alonzo/TxWits.hs:574-578).
        // Its indefinite spelling is refused below decoder version 12 by TxPartGrammar, which
        // judges the part at the decoder version of the decode (DecCBOR.hs:289-302); this typed
        // reader sees only parts the walk has admitted, so it reads both spellings.
        boolean valueIndef = sr.readRecordHeader(2);
        byte[] data = bytes(r.readRawItem());
        readExUnits(sr, units);
        sr.readRecordEnd(valueIndef);
        long mem = units[0];
        long steps = units[1];
        WitnessSet.Redeemer red = redeemer(tag, index, data, mem, steps, guardingRedeemers);
        long ptr = ((long) red.tag().ordinal() << 32) | (index & 0xFFFF_FFFFL);
        int at = ptrs.putIfAbsent(ptr, ptrLen);
        if (at >= 0) {
          out.set(base + at, red);
        } else {
          ptrLen++;
          out.add(red);
        }
      }
    } else { // legacy array form. Legal below PV 12. NO tag accepted here (WS51 M3) — a tag token
      // falls straight through to readArrayHeader() below, which refuses it.
      long n = r.readArrayHeader();
      boolean indef = n < 0;
      if (requireNonEmpty && emptyHeader(n, r)) {
        throw new IllegalStateException("Empty list found, expected non-empty");
      }
      for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
        // decodeRecordNamed "Redeemer" (const 4) (Alonzo/TxWits.hs:591-599), either spelling.
        // `sr` is hoisted above (one stateless facade for the whole call).
        boolean redeemerIndef = sr.readRecordHeader(4); // [tag, index, data, ex_units]
        // Full-64-bit tag and index domain check, exactly as the map-form branch above
        // (C-CRIT-01, DEF-02).
        int tag = sr.readSmallTag(6);
        int index = sr.readWord32();
        byte[] data = bytes(r.readRawItem());
        readExUnits(sr, units);
        sr.readRecordEnd(redeemerIndef);
        long mem = units[0];
        long steps = units[1];
        WitnessSet.Redeemer red = redeemer(tag, index, data, mem, steps, guardingRedeemers);
        long ptr = ((long) red.tag().ordinal() << 32) | (index & 0xFFFF_FFFFL);
        int at = ptrs.putIfAbsent(ptr, ptrLen);
        if (at >= 0) {
          out.set(base + at, red);
        } else {
          ptrLen++;
          out.add(red);
        }
      }
    }
  }

  /**
   * The (tag, index) pointer set of one {@code decodeRedeemers} call: keys are {@code
   * (tag.ordinal() << 32) | index}, values the entry's position. Linear probing, first-seen order
   * preserved by the caller (positions only grow) and last-wins by overwriting in place.
   */
  private static final class RedeemerPointerTable {
    private long[] keys = new long[16];
    private int[] values = new int[16];
    private boolean[] used = new boolean[16];
    private int size;

    int putIfAbsent(long key, int value) {
      if ((size + 1) * 2 > keys.length) {
        rehash();
      }
      int mask = keys.length - 1;
      int slot = mix(key) & mask;
      while (used[slot]) {
        if (keys[slot] == key) {
          return values[slot];
        }
        slot = (slot + 1) & mask;
      }
      used[slot] = true;
      keys[slot] = key;
      values[slot] = value;
      size++;
      return -1;
    }

    private void rehash() {
      long[] oldKeys = keys;
      int[] oldValues = values;
      boolean[] oldUsed = used;
      int newCap = oldKeys.length << 1;
      keys = new long[newCap];
      values = new int[newCap];
      used = new boolean[newCap];
      int mask = newCap - 1;
      for (int i = 0; i < oldKeys.length; i++) {
        if (oldUsed[i]) {
          int slot = mix(oldKeys[i]) & mask;
          while (used[slot]) {
            slot = (slot + 1) & mask;
          }
          used[slot] = true;
          keys[slot] = oldKeys[i];
          values[slot] = oldValues[i];
        }
      }
    }

    private static int mix(long k) {
      int h = Long.hashCode(k) * 0x9E3779B9;
      return h ^ (h >>> 16);
    }
  }

  /**
   * {@code ex_units = [mem, steps]}: {@code decodeRecordNamed "ExUnits" (const 2)} ({@code
   * Plutus/ExUnits.hs:208-230}, a8202cd7f3). Below decoder version 12 upstream reads it as RecD, so
   * only the definite and the header-first form are valid there; {@code TxPartGrammar} gates that,
   * and this reader, which sees only admitted parts, reads both spellings.
   */
  private static void readExUnits(StrictCborReader sr, long[] units) {
    boolean indef = sr.readRecordHeader(2);
    units[0] = readExecutionUnit(sr, "memory");
    units[1] = readExecutionUnit(sr, "steps");
    sr.readRecordEnd(indef);
  }

  private static long readExecutionUnit(StrictCborReader sr, String dimension) {
    try {
      return sr.readUInt63();
    } catch (RuntimeException outsideDomain) {
      throw new IllegalStateException(
          "redeemer execution-unit " + dimension + " is outside 0..2^63-1", outsideDomain);
    }
  }

  private static WitnessSet.Redeemer redeemer(
      int tag, int index, byte[] data, long mem, long steps, boolean guardingRedeemers) {
    WitnessSet.Redeemer.Tag t =
        switch (tag) {
          case 0 -> WitnessSet.Redeemer.Tag.SPEND;
          case 1 -> WitnessSet.Redeemer.Tag.MINT;
          case 2 -> WitnessSet.Redeemer.Tag.CERT;
          case 3 -> WitnessSet.Redeemer.Tag.REWARD;
          case 4 -> WitnessSet.Redeemer.Tag.VOTE; // Conway voting redeemer
          case 5 -> WitnessSet.Redeemer.Tag.PROPOSE; // Conway proposing redeemer
          // Dijkstra guarding redeemer, from W41 at PV 12 only (decodeWitnessSet(byte[], int,
          // LeiosPrototype)); every other decode still refuses it.
          case 6 -> {
            if (!guardingRedeemers) {
              throw new IllegalStateException("unknown redeemer tag " + tag);
            }
            yield WitnessSet.Redeemer.Tag.GUARD;
          }
          default -> throw new IllegalStateException("unknown redeemer tag " + tag);
        };
    // A redeemer carries no datum of its own — the datum comes from the spent output, resolved at
    // phase-2 time. Store the redeemer's plutus_data as the redeemer payload.
    return new WitnessSet.Redeemer(t, index, new byte[0], data, mem, steps);
  }
}
