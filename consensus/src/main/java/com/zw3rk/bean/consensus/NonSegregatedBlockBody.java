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
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.blockfetch.DijkstraNonSegregatedBody;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The Dijkstra-era (CIP-176) <b>non-segregated</b> block body and its consensus body hash.
 *
 * <p>This is the forward (M7 hard-fork) Dijkstra block-body shape from the frozen-ish upstream
 * {@code cardano-ledger} CDDL, and it is structurally different from every prior era:
 *
 * <pre>
 *   block      = [header, block_body]
 *   block_body = [ invalid_transactions : invalid_transactions / nil
 *                , transactions         : [* transaction]
 *                , leios_certificate    : leios_certificate / nil
 *                , peras_certificate    : peras_certificate / nil ]
 *   transaction = [transaction_body, transaction_witness_set, auxiliary_data / nil]
 * </pre>
 *
 * <p><b>4-field body (task #167 / #5889).</b> The current leios-prototype {@code dijkstra.cddl}
 * {@code block_body} is a <b>4-element</b> array — a {@code leios_certificate / nil} slot sits
 * between {@code transactions} and {@code peras_certificate} (both cert slots are {@code
 * StrictMaybe}, absent ⇒ CBOR {@code nil}). An earlier bean model omitted {@code leios_certificate}
 * (a 3-field body); this now matches upstream so a non-segregated Dijkstra body round-trips its
 * trailing {@code peras_certificate : nil}. NB: this is the forward non-segregated shape; the live
 * Leios-testnet forge still emits the segregated 6-segment ranking block ({@link
 * com.zw3rk.bean.consensus.leios.DijkstraBlock}), which already carries both cert slots.
 *
 * <p>The transactions are <b>not segregated</b> into parallel witness arrays — each {@code
 * transaction} keeps its body+witness+aux together (CIP-176). Crucially, the {@code
 * block_body_hash} the header commits to is therefore <b>NOT</b> the Conway/Leios-prototype
 * merkle-of-segments hash. Upstream ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs}) computes it as:
 *
 * <pre>
 *   hashBlockBody (MkDijkstraBlockBody m) = extractHash $ getMemoBytesHash m
 * </pre>
 *
 * i.e. a single {@code Blake2b256} over the <b>flat CBOR serialization of the whole {@code
 * block_body} array</b> (the {@code MemoBytes}-memoized original bytes). Contrast {@link
 * SegwitBlock#computedBodyHash()} (Alonzo→Conway) and the Leios-prototype ranking block, which both
 * compute {@code Blake2b256( ‖ Blake2b256(segmentᵢ) )} over separate witness segments.
 *
 * <p><b>Do not follow the stale CDDL inline comment</b> {@code block_body_hash : hash32 ; merkle
 * triple root} — it predates the non-segregated reshaping and describes the old construction. See
 * {@code lode/research/dijkstra/block-body-formats.md} and {@code lode/plan/dijkstra-hardfork.md}
 * §6.
 *
 * <p>This class is deliberately <b>tx-body-agnostic</b>: it preserves each transaction (and the two
 * optional fields) as raw CBOR bytes and never decodes their interior. The body hash is over the
 * body's own serialized bytes, so it is correct regardless of the in-flux Dijkstra tx-body
 * novelties (guards / sub_transactions / direct_deposits / account_balance_intervals), which are
 * the separate {@code ledger-dijkstra} work stream's concern. That keeps this consensus-critical
 * hash primitive independent of the moving ledger spec (rule: gate byte codecs on the freeze, but
 * the body-array framing + flat-hash construction is stable).
 *
 * <p>{@code byte[]} accessors return internal references — treat as read-only.
 */
public record NonSegregatedBlockBody(
    byte[] rawBody,
    Optional<byte[]> invalidTransactions,
    List<byte[]> transactions,
    Optional<byte[]> leiosCertificate,
    Optional<byte[]> perasCertificate) {

  /**
   * The number of top-level fields in a {@code prototype-2026w35} Dijkstra {@code block_body} array
   * (#167: was 3).
   */
  private static final int BODY_FIELDS = 4;

  /**
   * The number of top-level fields in a {@code prototype-2026w36} {@code block_body}: {@code [[*
   * block_transaction], leios_certificate/nil, peras_certificate/nil]}. {@code
   * invalid_transactions} is gone — its information rides on each transaction's trailing {@code
   * bool} instead (cardano-ledger {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0}, {@code
   * eras/dijkstra/impl/cddl/data/dijkstra.cddl:3-9,109-113}).
   */
  private static final int W36_BODY_FIELDS = 3;

  /** CBOR major type 4 — an array (the {@code transactions} field). */
  private static final int MAJOR_ARRAY = 4;

  /** CBOR null (0xF6) — a {@code StrictMaybe} that is {@code Nothing} / an absent field. */
  private static final byte CBOR_NULL = (byte) 0xF6;

  public NonSegregatedBlockBody {
    rawBody = rawBody.clone();
    invalidTransactions = invalidTransactions.map(byte[]::clone);
    transactions = transactions.stream().map(byte[]::clone).toList();
    leiosCertificate = leiosCertificate.map(byte[]::clone);
    perasCertificate = perasCertificate.map(byte[]::clone);
  }

  /** A defensive copy of the verbatim serialized {@code block_body} bytes (the hash preimage). */
  @Override
  public byte[] rawBody() {
    return rawBody.clone();
  }

  /**
   * The Dijkstra {@code block_body_hash} = {@code Blake2b256(rawBody)} — a single Blake2b-256 over
   * the flat CBOR bytes of the {@code [invalid_transactions, transactions, peras_certificate]}
   * array. This is the value a Dijkstra header's {@code block_body_hash} must equal, and the value
   * a forger must commit to. NOT a merkle-of-segments hash (see the class doc).
   */
  public byte[] bodyHash() {
    return Blake2b.hash256(rawBody);
  }

  /**
   * Decode a Dijkstra non-segregated {@code block_body} array, preserving the original bytes for
   * hashing (CBOR-in-CBOR discipline — the body hash is over exactly these bytes, never a
   * re-encode) and each transaction / optional field as raw CBOR.
   *
   * @throws IllegalArgumentException if the bytes are not a 3-element {@code block_body} array
   *     whose middle field is a transactions array
   */
  public static NonSegregatedBlockBody decode(byte[] blockBody) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(blockBody));
      long fields = r.readArrayHeader();
      if (fields < 0) {
        // CON3-1: an indefinite-length outer array (0x9F ... 0xFF) carries no arity, but
        // upstream's decodeRecordNamed accepts the indefinite form too — and
        // FetchedBlockVerifier already pins these exact bytes. Split the items, require 3
        // (w36) or 4 (w35), and decode the definite re-framing below. The record still keeps
        // the VERBATIM wire bytes (the hash preimage), never the re-encode.
        r = new CborReader(MemorySegment.ofArray(definiteOuter(r)));
        fields = r.readArrayHeader();
      }
      if (fields != BODY_FIELDS && fields != W36_BODY_FIELDS) {
        throw new IllegalArgumentException(
            "Dijkstra block_body must be a "
                + W36_BODY_FIELDS
                + "-element (prototype-2026w36) or "
                + BODY_FIELDS
                + "-element (prototype-2026w35) array, got "
                + (fields < 0 ? "an indefinite-length array" : fields + " elements"));
      }

      // w35 carries validity out of band in a leading index set; w36 has no such field at all.
      Optional<byte[]> invalid =
          fields == BODY_FIELDS ? readStrictMaybe(r) : Optional.<byte[]>empty();

      if (r.peekMajorType() != MAJOR_ARRAY) {
        throw new IllegalArgumentException(
            "Dijkstra block_body transactions field must be an array");
      }
      long txCount = r.readArrayHeader();
      // #6365 (W51A): upstream's DijkstraBlockBodyRaw decoder refuses more than maxBound :: Word16
      // transactions (TxIx is a Word16) before decoding any of them. The definite header decides
      // here; the indefinite loop below counts as it reads and refuses at the same bound.
      boolean word16Cap =
          com.zw3rk.bean.ledger.conway.LeiosPrototype.active()
              .capsTransactionsPerBlockAtWord16Max();
      if (word16Cap && txCount > com.zw3rk.bean.ledger.conway.LeiosPrototype.MAX_TXS_PER_BLOCK) {
        throw new IllegalArgumentException(
            "Number of transactions "
                + txCount
                + " exceeded "
                + com.zw3rk.bean.ledger.conway.LeiosPrototype.MAX_TXS_PER_BLOCK);
      }
      List<byte[]> txs =
          txCount >= 0
              ? new ArrayList<>(
                  Math.min((int) Math.min(txCount, Integer.MAX_VALUE), blockBody.length))
              : new ArrayList<>();
      if (txCount < 0) {
        // Indefinite-length transactions array (CBOR `9f … ff`, upstream's `decodeListLenOrIndef`
        // returning Nothing): the network emits these (prototype-2026w36). Read elements until the
        // break, exactly as upstream's `decodeListLikeWithCount` does (cardano-ledger
        // d93c654699c8f10c883a625168f65dd387abc695,
        // libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:985-1000:
        // `Nothing -> loop (\_ -> decodeBreakOr) 0 mempty`). Looping `i < txCount` here with
        // txCount == -1 never runs — every transaction was silently skipped and the next field read
        // (leios_certificate) consumed transaction 0's bytes instead (WS72 §7 / WS84).
        while (!r.tryReadBreak()) {
          txs.add(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
          if (word16Cap
              && txs.size() > com.zw3rk.bean.ledger.conway.LeiosPrototype.MAX_TXS_PER_BLOCK) {
            throw new IllegalArgumentException(
                "Number of transactions "
                    + txs.size()
                    + " exceeded "
                    + com.zw3rk.bean.ledger.conway.LeiosPrototype.MAX_TXS_PER_BLOCK);
          }
        }
      } else {
        for (long i = 0; i < txCount; i++) {
          txs.add(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
        }
      }

      Optional<byte[]> leiosCert = readStrictMaybe(r);
      Optional<byte[]> peras = readStrictMaybe(r);

      return new NonSegregatedBlockBody(blockBody, invalid, txs, leiosCert, peras);
    } catch (IllegalArgumentException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("malformed Dijkstra block_body", e);
    }
  }

  /**
   * Assemble a non-segregated {@code block_body} from its parts — the inverse of {@link #decode}
   * and the forge-path direction. Delegates to the ONE canonical serializer {@link
   * DijkstraNonSegregatedBody#serialize} that the block-fetch <b>verify</b> path also uses, so the
   * forge's committed {@code block_body_hash} and a verifier's recomputed hash can never diverge.
   * Each part is spliced in verbatim (no re-encode) and the {@code transactions} field is a
   * definite-length array — the exact framing the header commits (see {@link
   * DijkstraNonSegregatedBody}). An empty {@code Optional} encodes the field as CBOR {@code null}.
   */
  public static byte[] assemble(
      Optional<byte[]> invalidTransactions,
      List<byte[]> transactions,
      Optional<byte[]> leiosCertificate,
      Optional<byte[]> perasCertificate) {
    return DijkstraNonSegregatedBody.serialize(
        invalidTransactions, transactions, leiosCertificate, perasCertificate);
  }

  /**
   * Encode one non-segregated {@code transaction = [transaction_body, transaction_witness_set,
   * auxiliary_data / nil]} from its Conway-shaped raw parts — the respin (prototype-2026w27)
   * whole-tx form the {@code transactions} field carries. The parts are spliced in <b>verbatim</b>
   * (never re-serialized), so a mempool tx's body/witness/aux bytes are preserved exactly; only the
   * framing changes: the Conway 4-element {@code [body, wits, is_valid, aux]} drops its {@code
   * is_valid} element (Dijkstra txs cannot carry {@code is_valid=false} on the wire — invalid txs
   * are indexed by the body's {@code invalid_transactions} field instead). {@code auxiliaryData}
   * may be {@code null} (⇒ the {@code / nil} arm), matching {@code RawTx.auxiliaryData()}.
   */
  public static byte[] transaction(byte[] body, byte[] witnessSet, byte[] auxiliaryData) {
    CborWriter w =
        new CborWriter(
                1
                    + body.length
                    + witnessSet.length
                    + (auxiliaryData == null ? 1 : auxiliaryData.length))
            .writeArrayHeader(3)
            .writeEncoded(body)
            .writeEncoded(witnessSet);
    if (auxiliaryData == null) {
      w.writeNull();
    } else {
      w.writeEncoded(auxiliaryData);
    }
    return w.toByteArray();
  }

  /**
   * Assemble a {@code prototype-2026w36} {@code block_body} — {@code [[* block_transaction],
   * leios_certificate/nil, peras_certificate/nil]} — through the SAME canonical serializer the
   * block-fetch verify path uses ({@link DijkstraNonSegregatedBody#serializeW36}), so the forge's
   * committed {@code block_body_hash} and a verifier's recomputed hash can never diverge. There is
   * no {@code invalid_transactions} argument because there is no such field: each {@link
   * #blockTransaction} carries its own validity.
   */
  public static byte[] assembleW36(
      List<byte[]> transactions,
      Optional<byte[]> leiosCertificate,
      Optional<byte[]> perasCertificate) {
    return DijkstraNonSegregatedBody.serializeW36(transactions, leiosCertificate, perasCertificate);
  }

  /**
   * Encode one {@code prototype-2026w36} {@code block_transaction = [transaction_body,
   * transaction_witness_set, auxiliary_data/nil, bool]} from its Conway-shaped raw parts. Identical
   * to {@link #transaction} except for the trailing {@code is_valid}, which the block PRODUCER sets
   * (cardano-ledger {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0}, {@code
   * eras/dijkstra/impl/cddl/data/dijkstra.cddl:5-9}) — under w35 the same information travelled in
   * the body's {@code invalid_transactions} index set. The parts are spliced in <b>verbatim</b>, so
   * a mempool tx's bytes are preserved exactly; {@code auxiliaryData} may be {@code null} (⇒ the
   * {@code / nil} arm).
   */
  public static byte[] blockTransaction(
      byte[] body, byte[] witnessSet, byte[] auxiliaryData, boolean isValid) {
    CborWriter w =
        new CborWriter(
                2
                    + body.length
                    + witnessSet.length
                    + (auxiliaryData == null ? 1 : auxiliaryData.length))
            .writeArrayHeader(4)
            .writeEncoded(body)
            .writeEncoded(witnessSet);
    if (auxiliaryData == null) {
      w.writeNull();
    } else {
      w.writeEncoded(auxiliaryData);
    }
    return w.writeBool(isValid).toByteArray();
  }

  /**
   * Encode the {@code invalid_transactions} field for the given phase-2-invalid transaction
   * indices: empty ⇒ {@link Optional#empty()} (the {@code / nil} arm — the normal all-valid forge),
   * else the CDDL {@code nonempty_set<transaction_index>} in its preferred tagged form {@code
   * #6.258([+ uint .size 2])} (the cardano-ledger set encoding). Indices must be ascending {@code
   * word16}s (the caller supplies them in block order). The array is definite up to 23 indices and
   * indefinite above: the w35 body wrote a {@code NonEmptySet Int} with {@code encodeSet}
   * (cardano-ledger {@code d97c6dcaf0^} {@code Dijkstra/BlockBody/Internal.hs:191-199}) (HC84).
   */
  public static Optional<byte[]> invalidTransactionsSet(List<Integer> invalidIndices) {
    if (invalidIndices.isEmpty()) {
      return Optional.empty();
    }
    boolean indefinite = invalidIndices.size() > 23;
    CborWriter w = new CborWriter().writeTag(258);
    if (indefinite) {
      w.beginIndefiniteArray();
    } else {
      w.writeArrayHeader(invalidIndices.size());
    }
    for (int index : invalidIndices) {
      if (index < 0 || index > 0xFFFF) {
        throw new IllegalArgumentException("transaction_index must be a word16: " + index);
      }
      w.writeUInt(index);
    }
    if (indefinite) {
      w.writeBreak();
    }
    return Optional.of(w.toByteArray());
  }

  /**
   * Re-frame an indefinite-length outer {@code block_body} (the {@code 0x9F ... 0xFF} form) as a
   * definite-length array of the same items, so the arity-branched decoder below reads it exactly
   * as it reads the definite form. Requires 3 (w36) or 4 (w35) items and a closing break — any
   * other count, a missing break, or a fifth item is refused, never silently truncated.
   */
  private static byte[] definiteOuter(CborReader r) {
    List<byte[]> items = new ArrayList<>(BODY_FIELDS);
    while (!r.tryReadBreak()) {
      if (items.size() >= BODY_FIELDS) {
        throw new IllegalArgumentException(
            "Dijkstra block_body indefinite-length array carries more than "
                + BODY_FIELDS
                + " elements");
      }
      items.add(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    }
    if (items.size() != BODY_FIELDS && items.size() != W36_BODY_FIELDS) {
      throw new IllegalArgumentException(
          "Dijkstra block_body indefinite-length array must carry "
              + W36_BODY_FIELDS
              + "-element (prototype-2026w36) or "
              + BODY_FIELDS
              + "-element (prototype-2026w35) elements, got "
              + items.size());
    }
    CborWriter w = new CborWriter().writeArrayHeader(items.size());
    for (byte[] item : items) {
      w.writeEncoded(item);
    }
    return w.toByteArray();
  }

  /**
   * Read a {@code StrictMaybe}: CBOR {@code null} (0xF6) → {@link Optional#empty()}; any other item
   * → its raw CBOR bytes. Reading the whole raw item (rather than peeking a fixed byte) handles
   * multi-byte present values correctly.
   */
  private static Optional<byte[]> readStrictMaybe(CborReader r) {
    MemorySegment item = r.readRawItem();
    if (item.byteSize() == 1 && (item.get(ValueLayout.JAVA_BYTE, 0) & 0xFF) == 0xF6) {
      return Optional.empty();
    }
    return Optional.of(item.toArray(ValueLayout.JAVA_BYTE));
  }

  /**
   * The {@code peras_certificate} slot of a non-segregated {@code block_body} without decoding the
   * whole body: the same framing {@link #decode} accepts (a definite 3- or 4-field array, or the
   * indefinite form reframed by {@code definiteOuter}), walking past the transactions and the Leios
   * certificate with {@code skipValue} instead of materialising every transaction, so judging the
   * slot costs no per-transaction allocation. Refusals are {@link IllegalArgumentException},
   * exactly as {@link #decode}'s are, so callers handle both the same way.
   */
  public static Optional<byte[]> perasCertificate(byte[] blockBody) {
    Objects.requireNonNull(blockBody, "blockBody");
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(blockBody));
      long fields = r.readArrayHeader();
      if (fields < 0) {
        r = new CborReader(MemorySegment.ofArray(definiteOuter(r)));
        fields = r.readArrayHeader();
      }
      if (fields != BODY_FIELDS && fields != W36_BODY_FIELDS) {
        throw new IllegalArgumentException(
            "Dijkstra block_body must be a "
                + W36_BODY_FIELDS
                + "-element (prototype-2026w36) or "
                + BODY_FIELDS
                + "-element (prototype-2026w35) array, got "
                + (fields < 0 ? "an indefinite-length array" : fields + " elements"));
      }
      if (fields == BODY_FIELDS) {
        r.skipValue(); // invalid_transactions (prototype-2026w35 only)
      }
      if (r.peekMajorType() != MAJOR_ARRAY) {
        throw new IllegalArgumentException(
            "Dijkstra block_body transactions field must be an array");
      }
      r.skipValue(); // transactions: skipped whole, never materialised
      r.skipValue(); // leios_certificate
      return readStrictMaybe(r);
    } catch (IllegalArgumentException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("malformed Dijkstra block_body", e);
    }
  }

  /**
   * Read the {@code leios_certificate} field from a raw non-segregated {@code block_body} without
   * allocating the {@code transactions} list. Validates the outer arity, the transactions array,
   * and both trailing {@code strict_maybe} certificate slots identically to {@link #decode}.
   */
  public static Optional<byte[]> leiosCertificate(byte[] blockBody) {
    Objects.requireNonNull(blockBody, "blockBody");
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(blockBody));
      long fields = r.readArrayHeader();
      if (fields < 0) {
        r = new CborReader(MemorySegment.ofArray(definiteOuter(r)));
        fields = r.readArrayHeader();
      }
      if (fields != BODY_FIELDS && fields != W36_BODY_FIELDS) {
        throw new IllegalArgumentException(
            "Dijkstra block_body must be a "
                + W36_BODY_FIELDS
                + "-element (prototype-2026w36) or "
                + BODY_FIELDS
                + "-element (prototype-2026w35) array, got "
                + (fields < 0 ? "an indefinite-length array" : fields + " elements"));
      }
      if (fields == BODY_FIELDS) {
        readStrictMaybe(r); // invalid_transactions (prototype-2026w35 only)
      }
      if (r.peekMajorType() != MAJOR_ARRAY) {
        throw new IllegalArgumentException(
            "Dijkstra block_body transactions field must be an array");
      }
      r.skipValue(); // transactions
      Optional<byte[]> leiosCert = readStrictMaybe(r);
      readStrictMaybe(r); // peras_certificate
      return leiosCert;
    } catch (IllegalArgumentException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("malformed Dijkstra block_body", e);
    }
  }

  /**
   * Whether a raw non-segregated {@code block_body} carries at least one transaction, without
   * allocating the {@code transactions} list. Validates the outer arity, the transactions array,
   * and both trailing {@code strict_maybe} certificate slots identically to {@link #decode}.
   */
  public static boolean hasTransactions(byte[] blockBody) {
    Objects.requireNonNull(blockBody, "blockBody");
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(blockBody));
      long fields = r.readArrayHeader();
      if (fields < 0) {
        r = new CborReader(MemorySegment.ofArray(definiteOuter(r)));
        fields = r.readArrayHeader();
      }
      if (fields != BODY_FIELDS && fields != W36_BODY_FIELDS) {
        throw new IllegalArgumentException(
            "Dijkstra block_body must be a "
                + W36_BODY_FIELDS
                + "-element (prototype-2026w36) or "
                + BODY_FIELDS
                + "-element (prototype-2026w35) array, got "
                + (fields < 0 ? "an indefinite-length array" : fields + " elements"));
      }
      if (fields == BODY_FIELDS) {
        readStrictMaybe(r); // invalid_transactions (prototype-2026w35 only)
      }
      if (r.peekMajorType() != MAJOR_ARRAY) {
        throw new IllegalArgumentException(
            "Dijkstra block_body transactions field must be an array");
      }
      long txCount = r.readArrayHeader();
      boolean hasTx = false;
      if (txCount < 0) {
        while (!r.tryReadBreak()) {
          r.skipValue();
          hasTx = true;
        }
      } else {
        hasTx = txCount > 0;
        for (long i = 0; i < txCount; i++) {
          r.skipValue();
        }
      }
      readStrictMaybe(r); // leios_certificate
      readStrictMaybe(r); // peras_certificate
      return hasTx;
    } catch (IllegalArgumentException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("malformed Dijkstra block_body", e);
    }
  }
}
