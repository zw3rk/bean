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
import java.util.Arrays;
import java.util.Objects;

/**
 * The one reader (and writer) of the <b>standalone transaction envelope</b> {@code [body,
 * witness_set, ?is_valid, auxiliary_data / null]} — the form a transaction takes on N2C, on N2N
 * TxSubmission2, in the mempool and in a Leios Endorser-Block closure.
 *
 * <p>Every bean reader of that envelope goes through {@link #read}: {@code ConwayTx}, {@code
 * DijkstraTx}, {@code StandaloneTxEnvelope}, {@code TxSubmission2Server} and {@code
 * StrictTxArityCheck}. They live in modules whose only common dependency is this one, which is why
 * a Cardano grammar sits next to the generic CBOR reader. Two readers of the same bytes must never
 * disagree: a reader that accepts what another refuses splits the Leios EB folds (V12) or makes a
 * bean peer raise a protocol violation against the bean node that relayed a transaction (V7) —
 * reports/ENV-SECURITY.md, WS71.
 *
 * <h2>The grammar (cardano-ledger {@code a8202cd7f3})</h2>
 *
 * <p>Conway/Alonzo decode a top-level transaction with {@code decodeRecordNamed "AlonzoTx" fst}
 * ({@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:537-553}); Dijkstra uses the same shape
 * ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:144-161}, unchanged at the Leios pin
 * {@code d93c6546}, {@code :146-163}):
 *
 * <ol>
 *   <li>read the list header: a definite length or indefinite ({@code decodeListLenOrIndef}, {@code
 *       libs/cardano-ledger-binary/.../Decoding/Decoder.hs:690-691});
 *   <li>read the body and the witness set, each to where the node's decoder at the era's version
 *       ends it ({@link TxPartGrammar}: before version 12 a {@code RecD} record may be framed
 *       header-first, {@code 9f ff f1 … fk});
 *   <li>the {@code is_valid} flag is present iff the next token is a bool ({@code peekTokenType >>=
 *       \case TypeBool}) — by token, never by the declared count;
 *   <li>the auxiliary slot is {@code decodeNullStrictMaybe}: {@code null}, or auxiliary data
 *       exactly as upstream's aux-data decoder accepts it at the era's decoder version — a metadata
 *       map, a {@code [metadata, scripts]} record or a tag-259 map ({@code
 *       Alonzo/TxAuxData.hs:210-313}; {@link TxAuxDataGrammar}). Anything else is refused here;
 *   <li>the record size is 4 with the flag and 3 without; a definite header must equal it ({@code
 *       matchSize}, {@code Decoder.hs:655-657}, {@code :1358-1365});
 *   <li>an indefinite record must end on the break ({@code "Excess terms in array"}, {@code
 *       Decoder.hs:694-697});
 *   <li>no bytes may follow ({@code decodeFull}).
 * </ol>
 *
 * <p>Era rules on the flag value are the caller's: Conway keeps {@code is_valid = false}, Dijkstra
 * refuses it ({@code Dijkstra/Tx.hs:154}). The part framing and the aux grammar depend on the
 * decoder version (WS73, ENV-SECURITY V11; WS75): no single version reads every era's transactions,
 * so each caller passes the version of the era the transaction belongs to.
 *
 * <h2>The encoding</h2>
 *
 * <p>Upstream never relays the submitted envelope: {@code toCBOR = toEraCBOR} and {@code encCBOR =
 * toCBORForMempoolSubmission} ({@code Alonzo/Tx.hs:489-524}; {@code Dijkstra/Tx.hs:133-137}, {@code
 * :391-398}) re-encode a definite {@code Rec} ({@code Encoding/Coders.hs:199}) over the memoized
 * parts ({@code libs/cardano-ledger-core/src/Cardano/Ledger/MemoBytes/Internal.hs:167-168}). Conway
 * writes all four fields; Dijkstra marks the flag {@code OmitC}, so it writes three. {@link
 * #conway} and {@link #dijkstra} build exactly those bytes from the verbatim parts, so the txid
 * (Blake2b-256 of the body), every witness (which signs the body) and the aux hash never change.
 */
public final class TxEnvelope {

  private TxEnvelope() {}

  /** Why {@link #read} refused an envelope, so each era reader can keep its own error contract. */
  public enum Defect {
    /** A definite header that is not the record size (3 without the flag, 4 with it). */
    SIZE_MISMATCH,
    /** The break where the auxiliary slot should be. */
    ENDED_BEFORE_AUX,
    /** An auxiliary slot that is neither {@code null} nor auxiliary data upstream decodes. */
    AUX_NOT_DATA,
    /** An indefinite record that does not end on the break after the auxiliary slot. */
    EXCESS_TERMS,
    /** Bytes after the envelope. */
    TRAILING_BYTES
  }

  /** An envelope that breaks the grammar of {@link #read}. */
  public static final class Malformed extends CborException {
    private static final long serialVersionUID = 1L;

    private final Defect defect;
    private final long declared;

    Malformed(Defect defect, long declared, String message) {
      super(message);
      this.defect = defect;
      this.declared = declared;
    }

    /** The rule the envelope breaks. */
    public Defect defect() {
      return defect;
    }

    /** The declared definite length, or {@code -1} for an indefinite header. */
    public long declared() {
      return declared;
    }
  }

  /**
   * An envelope split into its verbatim parts. {@code auxiliaryData} is {@code null} when the slot
   * is {@code null}. {@code valid} is the flag's value, and {@code true} when the flag is absent.
   * {@code declared} is the definite header length, or {@code -1} for an indefinite header.
   */
  public record Parts(
      byte[] body,
      byte[] witnessSet,
      byte[] auxiliaryData,
      boolean flagPresent,
      boolean valid,
      long declared) {}

  /**
   * The decoder version cardano-ledger uses for a Conway-era transaction: {@code eraDecoder =
   * toPlainDecoder Nothing (eraProtVerLow @era)} ({@code Core/Era.hs:259-260}), which is 9 for
   * Conway whatever the chain's current minor or major within the era.
   */
  public static final int CONWAY_DECODER_VERSION = 9;

  /** The decoder version for a Dijkstra-era transaction ({@code eraProtVerLow} = 12). */
  public static final int DIJKSTRA_DECODER_VERSION = 12;

  /**
   * The decoder version of the era a protocol major belongs to ({@code eraProtVerLow}, {@code
   * Core/Era.hs:259-260}): 2 for Shelley, 3 for Allegra, 4 for Mary, 5 for Alonzo (5..6), 7 for
   * Babbage (7..8), {@link #CONWAY_DECODER_VERSION} (9) for Conway (9..11) and for {@code <= 0}
   * sentinels, {@link #DIJKSTRA_DECODER_VERSION} (12) for Dijkstra ({@code >= 12}).
   */
  public static int decoderVersionFor(int protocolMajor) {
    return switch (protocolMajor) {
      case 2 -> 2; // Shelley
      case 3 -> 3; // Allegra
      case 4 -> 4; // Mary
      case 5, 6 -> 5; // Alonzo
      case 7, 8 -> 7; // Babbage
      case 9, 10, 11 -> CONWAY_DECODER_VERSION; // Conway
      default ->
          protocolMajor >= DIJKSTRA_DECODER_VERSION
              ? DIJKSTRA_DECODER_VERSION
              : CONWAY_DECODER_VERSION;
    };
  }

  /**
   * Read a standalone transaction envelope with the upstream grammar (see the class doc) at decoder
   * version 12 — a Dijkstra transaction, as in a Leios EB closure. A Conway transaction is read
   * with {@link #read(byte[], int)} at {@link #CONWAY_DECODER_VERSION}: the two versions frame the
   * {@code RecD} records differently, so neither accepts everything the other does (WS75). Throws
   * {@link Malformed} for a grammar violation, {@link TxPartGrammar.Refused} for a record framing
   * the node at that version refuses, and {@link CborException} (or {@link CborUnderflowException})
   * for bytes that are not CBOR, not an array, or end early, and also, below version 12, for an
   * indefinite-length byte or text string at a typed position (well-formed CBOR that decoder
   * refuses; not a {@link TxPartGrammar.Refused}).
   */
  public static Parts read(byte[] tx) {
    return read(tx, DIJKSTRA_DECODER_VERSION);
  }

  /**
   * AD168: an underflow inside the auxiliary slot of a DEFINITE header whose element count cannot
   * match the is_valid flag is deterministically malformed (no suffix can satisfy {@code n !=
   * expected}), not "wait for more bytes". Anything else stays the incomplete-prefix underflow.
   */
  private static CborException refineUnderflow(
      CborUnderflowException underflow, long n, boolean flagPresent) {
    int expected = flagPresent ? 4 : 3;
    if (n >= 0 && n != expected) {
      return new Malformed(
          Defect.SIZE_MISMATCH,
          n,
          "standalone tx envelope has "
              + n
              + " elements; expected "
              + expected
              + (flagPresent ? " (is_valid present)" : " (is_valid absent)"));
    }
    return underflow;
  }

  /**
   * The body of a standalone transaction envelope, validated exactly as {@link #read(byte[])}
   * validates it — same array-header, witness-set, flag, auxiliary-data, size, and trailing-byte
   * checks — but without copying the witness set or the auxiliary data. For callers that only need
   * {@code body} (hashing, forwarding), this skips two of the three part copies.
   */
  public static byte[] readBody(byte[] tx) {
    return readBody(tx, DIJKSTRA_DECODER_VERSION);
  }

  /**
   * As {@link #readBody(byte[])}, with the parts framed exactly as upstream's decoder at {@code
   * decoderVersion} does it.
   */
  public static byte[] readBody(byte[] tx, int decoderVersion) {
    CborReader r = new CborReader(MemorySegment.ofArray(tx));
    long n = r.readArrayHeader();
    if (n >= 0 && n != 3 && n != 4) {
      throw new Malformed(
          Defect.SIZE_MISMATCH,
          n,
          "standalone tx envelope has " + n + " elements; expected 3 or 4");
    }
    byte[] body = TxPartGrammar.readPart(r, TxPartGrammar.Part.BODY, decoderVersion);
    TxPartGrammar.read(r, TxPartGrammar.Part.WITNESS_SET, decoderVersion);
    boolean flagPresent = r.atBool();
    if (flagPresent) {
      r.readBool();
    }
    if (r.atBreak()) {
      throw new Malformed(
          Defect.ENDED_BEFORE_AUX, n, "standalone tx envelope ended before auxiliary_data");
    }
    if (r.hasRemaining() && r.peekMajorType() == 7) {
      if ((tx[(int) r.position()] & 0xFF) != 0xF6) {
        throw new Malformed(
            Defect.AUX_NOT_DATA,
            n,
            "standalone tx envelope auxiliary_data is neither null nor auxiliary data");
      }
      r.readNull();
    } else {
      try {
        TxAuxDataGrammar.read(r, tx, decoderVersion);
      } catch (CborUnderflowException underflow) {
        throw refineUnderflow(underflow, n, flagPresent);
      } catch (CborException notAuxData) {
        throw new Malformed(
            Defect.AUX_NOT_DATA,
            n,
            "standalone tx envelope auxiliary_data: " + notAuxData.getMessage());
      }
    }
    int expected = flagPresent ? 4 : 3;
    if (n >= 0) {
      if (n != expected) {
        throw new Malformed(
            Defect.SIZE_MISMATCH,
            n,
            "standalone tx envelope has "
                + n
                + " elements; expected "
                + expected
                + (flagPresent ? " (is_valid present)" : " (is_valid absent)"));
      }
    } else if (!r.tryReadBreak()) {
      throw new Malformed(
          Defect.EXCESS_TERMS, n, "excess terms in an indefinite transaction envelope");
    }
    if (r.hasRemaining()) {
      throw new Malformed(Defect.TRAILING_BYTES, n, "trailing bytes after transaction envelope");
    }
    return body;
  }

  /**
   * As {@link #read(byte[])}, with the parts framed and the auxiliary-data slot typed exactly as
   * upstream's decoder at {@code decoderVersion} does it ({@link #CONWAY_DECODER_VERSION} or {@link
   * #DIJKSTRA_DECODER_VERSION}; see {@link #decoderVersionFor}). The envelope record itself does
   * not depend on the version.
   */
  public static Parts read(byte[] tx, int decoderVersion) {
    CborReader r = new CborReader(MemorySegment.ofArray(tx));
    long n = r.readArrayHeader();
    if (n >= 0 && n != 3 && n != 4) {
      // The record size is 3 or 4 by construction, so no definite header outside {3, 4} can pass
      // matchSize. Refusing it before the items is the same verdict, earlier.
      throw new Malformed(
          Defect.SIZE_MISMATCH,
          n,
          "standalone tx envelope has " + n + " elements; expected 3 or 4");
    }
    // WS75 (D-ENV-RECD-QUIRK): the body and the witness set end where the node's decoder at this
    // version ends them. Below 12 a record framed header-first (`9f ff f1 … fk`) is valid and a
    // structural skip misplaces it; from 12 that framing is refused (TxPartGrammar).
    byte[] body = TxPartGrammar.readPart(r, TxPartGrammar.Part.BODY, decoderVersion);
    byte[] witnessSet = TxPartGrammar.readPart(r, TxPartGrammar.Part.WITNESS_SET, decoderVersion);
    boolean flagPresent = r.atBool();
    boolean valid = !flagPresent || r.readBool();
    if (r.atBreak()) {
      throw new Malformed(
          Defect.ENDED_BEFORE_AUX, n, "standalone tx envelope ended before auxiliary_data");
    }
    byte[] auxiliaryData = null;
    if (r.hasRemaining() && r.peekMajorType() == 7) {
      if ((tx[(int) r.position()] & 0xFF) != 0xF6) {
        throw new Malformed(
            Defect.AUX_NOT_DATA,
            n,
            "standalone tx envelope auxiliary_data is neither null nor auxiliary data");
      }
      r.readNull();
    } else {
      // WS73 (ENV-SECURITY V11): the aux slot holds exactly what upstream's aux-data decoder
      // accepts at this decoder version, not merely any non-simple item.
      long start = r.position();
      try {
        TxAuxDataGrammar.read(r, tx, decoderVersion);
      } catch (CborUnderflowException underflow) {
        // CBOR2-1: an incomplete buffer truncated at or inside auxiliary_data is not a
        // grammar violation — it must propagate as CborUnderflowException, exactly as the
        // body and witness-set slots do, preserving CborDecoder's incomplete-prefix contract.
        throw refineUnderflow(underflow, n, flagPresent);
      } catch (CborException notAuxData) {
        throw new Malformed(
            Defect.AUX_NOT_DATA,
            n,
            "standalone tx envelope auxiliary_data: " + notAuxData.getMessage());
      }
      auxiliaryData = Arrays.copyOfRange(tx, (int) start, (int) r.position());
    }
    int expected = flagPresent ? 4 : 3;
    if (n >= 0) {
      if (n != expected) {
        throw new Malformed(
            Defect.SIZE_MISMATCH,
            n,
            "standalone tx envelope has "
                + n
                + " elements; expected "
                + expected
                + (flagPresent ? " (is_valid present)" : " (is_valid absent)"));
      }
    } else if (!r.tryReadBreak()) {
      throw new Malformed(
          Defect.EXCESS_TERMS, n, "excess terms in an indefinite transaction envelope");
    }
    if (r.hasRemaining()) {
      throw new Malformed(Defect.TRAILING_BYTES, n, "trailing bytes after transaction envelope");
    }
    return new Parts(body, witnessSet, auxiliaryData, flagPresent, valid, n);
  }

  /**
   * The Conway envelope upstream relays: {@code [body, witness_set, is_valid, auxiliary_data /
   * null]}, a definite array of four over the verbatim parts ({@code Alonzo/Tx.hs:496-503}).
   */
  public static byte[] conway(byte[] body, byte[] witnessSet, boolean valid, byte[] auxiliaryData) {
    // Single allocation: the 4-tuple framing is 0x84, the verbatim parts, one flag byte, and the
    // auxiliary data (or one 0xf6 byte) — byte-identical to the writer path.
    int auxLen = auxiliaryData == null ? 1 : auxiliaryData.length;
    byte[] out = new byte[1 + body.length + witnessSet.length + 1 + auxLen];
    out[0] = (byte) 0x84;
    int pos = 1;
    System.arraycopy(body, 0, out, pos, body.length);
    pos += body.length;
    System.arraycopy(witnessSet, 0, out, pos, witnessSet.length);
    pos += witnessSet.length;
    out[pos++] = (byte) (valid ? 0xF5 : 0xF4);
    if (auxiliaryData == null) {
      out[pos] = (byte) 0xF6;
    } else {
      System.arraycopy(auxiliaryData, 0, out, pos, auxiliaryData.length);
    }
    return out;
  }

  /**
   * The Dijkstra envelope upstream relays: {@code [body, witness_set, auxiliary_data / null]}, a
   * definite array of three over the verbatim parts; the flag is {@code OmitC} ({@code
   * Dijkstra/Tx.hs:391-398} at {@code a8202cd7f3}, {@code :459-466} at {@code d93c6546}).
   */
  public static byte[] dijkstra(byte[] body, byte[] witnessSet, byte[] auxiliaryData) {
    // Single allocation: the 3-tuple framing is 0x83, the verbatim parts, and the auxiliary data
    // (or one 0xf6 byte) — byte-identical to the writer path.
    int auxLen = auxiliaryData == null ? 1 : auxiliaryData.length;
    byte[] out = new byte[1 + body.length + witnessSet.length + auxLen];
    out[0] = (byte) 0x83;
    int pos = 1;
    System.arraycopy(body, 0, out, pos, body.length);
    pos += body.length;
    System.arraycopy(witnessSet, 0, out, pos, witnessSet.length);
    pos += witnessSet.length;
    if (auxiliaryData == null) {
      out[pos] = (byte) 0xF6;
    } else {
      System.arraycopy(auxiliaryData, 0, out, pos, auxiliaryData.length);
    }
    return out;
  }

  /**
   * The W42 block-inclusion encoding of one transaction: {@code [body, witness_set, auxiliary_data
   * / nil, is_valid]}, a definite 4-element array. The component bytes are spliced verbatim. {@code
   * auxiliaryData == null} is CBOR nil ({@code 0xf6}). The flag is one byte, {@code 0xf5} or {@code
   * 0xf4}.
   *
   * <p>This is {@code toCBORForBlockInclusion} (cardano-ledger {@code 9df9f98c} {@code
   * Dijkstra/Tx.hs}, the block arm {@code [body, wits, aux/nil, bool]}). It is not a re-encode of
   * the body, the witnesses, or the auxiliary data. A mempool envelope is turned into this form by
   * {@link #blockInclusionOf(byte[])}.
   */
  public static byte[] blockInclusion(
      byte[] body, byte[] witnessSet, byte[] auxiliaryData, boolean valid) {
    // Single allocation: 0x84, the verbatim parts, the auxiliary data (or one 0xf6 byte), and one
    // flag byte — byte-identical to the writer path.
    int auxLen = auxiliaryData == null ? 1 : auxiliaryData.length;
    byte[] out = new byte[1 + body.length + witnessSet.length + auxLen + 1];
    out[0] = (byte) 0x84;
    int pos = 1;
    System.arraycopy(body, 0, out, pos, body.length);
    pos += body.length;
    System.arraycopy(witnessSet, 0, out, pos, witnessSet.length);
    pos += witnessSet.length;
    if (auxiliaryData == null) {
      out[pos++] = (byte) 0xF6;
    } else {
      System.arraycopy(auxiliaryData, 0, out, pos, auxiliaryData.length);
      pos += auxiliaryData.length;
    }
    out[pos] = (byte) (valid ? 0xF5 : 0xF4);
    return out;
  }

  /**
   * {@link #blockInclusion} of a mempool envelope. {@link #read(byte[])} recovers the original
   * component bytes, including from an indefinite outer list and from the legacy 4-element form
   * whose flag sits before the auxiliary data. An absent flag is {@code true}. The returned bytes
   * are the block encoding, so {@code true} and {@code false} do not hash equal.
   */
  public static byte[] blockInclusionOf(byte[] mempoolEnvelope) {
    Objects.requireNonNull(mempoolEnvelope, "mempoolEnvelope");
    // Same validation as read() at the Dijkstra decoder version, but the sections are spliced
    // straight out of the input into the block encoding: no intermediate body/witness/auxiliary
    // copies (read() plus blockInclusion(...) copied each part twice).
    CborReader r = new CborReader(MemorySegment.ofArray(mempoolEnvelope));
    long n = r.readArrayHeader();
    if (n >= 0 && n != 3 && n != 4) {
      throw new Malformed(
          Defect.SIZE_MISMATCH,
          n,
          "standalone tx envelope has " + n + " elements; expected 3 or 4");
    }
    int bodyStart = (int) r.position();
    TxPartGrammar.read(r, TxPartGrammar.Part.BODY, DIJKSTRA_DECODER_VERSION);
    int bodyEnd = (int) r.position();
    int witnessStart = bodyEnd;
    TxPartGrammar.read(r, TxPartGrammar.Part.WITNESS_SET, DIJKSTRA_DECODER_VERSION);
    int witnessEnd = (int) r.position();
    boolean flagPresent = r.atBool();
    boolean valid = !flagPresent || r.readBool();
    if (r.atBreak()) {
      throw new Malformed(
          Defect.ENDED_BEFORE_AUX, n, "standalone tx envelope ended before auxiliary_data");
    }
    boolean auxIsNull = false;
    int auxStart = -1;
    int auxEnd = -1;
    if (r.hasRemaining() && r.peekMajorType() == 7) {
      if ((mempoolEnvelope[(int) r.position()] & 0xFF) != 0xF6) {
        throw new Malformed(
            Defect.AUX_NOT_DATA,
            n,
            "standalone tx envelope auxiliary_data is neither null nor auxiliary data");
      }
      r.readNull();
      auxIsNull = true;
    } else {
      auxStart = (int) r.position();
      try {
        TxAuxDataGrammar.read(r, mempoolEnvelope, DIJKSTRA_DECODER_VERSION);
      } catch (CborUnderflowException underflow) {
        throw refineUnderflow(underflow, n, flagPresent);
      } catch (CborException notAuxData) {
        throw new Malformed(
            Defect.AUX_NOT_DATA,
            n,
            "standalone tx envelope auxiliary_data: " + notAuxData.getMessage());
      }
      auxEnd = (int) r.position();
    }
    int expected = flagPresent ? 4 : 3;
    if (n >= 0) {
      if (n != expected) {
        throw new Malformed(
            Defect.SIZE_MISMATCH,
            n,
            "standalone tx envelope has "
                + n
                + " elements; expected "
                + expected
                + (flagPresent ? " (is_valid present)" : " (is_valid absent)"));
      }
    } else if (!r.tryReadBreak()) {
      throw new Malformed(
          Defect.EXCESS_TERMS, n, "excess terms in an indefinite transaction envelope");
    }
    if (r.hasRemaining()) {
      throw new Malformed(Defect.TRAILING_BYTES, n, "trailing bytes after transaction envelope");
    }
    int bodyLen = bodyEnd - bodyStart;
    int witnessLen = witnessEnd - witnessStart;
    int auxLen = auxIsNull ? 1 : auxEnd - auxStart;
    byte[] out = new byte[1 + bodyLen + witnessLen + auxLen + 1];
    out[0] = (byte) 0x84;
    int pos = 1;
    System.arraycopy(mempoolEnvelope, bodyStart, out, pos, bodyLen);
    pos += bodyLen;
    System.arraycopy(mempoolEnvelope, witnessStart, out, pos, witnessLen);
    pos += witnessLen;
    if (auxIsNull) {
      out[pos++] = (byte) 0xF6;
    } else {
      System.arraycopy(mempoolEnvelope, auxStart, out, pos, auxLen);
      pos += auxLen;
    }
    out[pos] = (byte) (valid ? 0xF5 : 0xF4);
    return out;
  }
}
