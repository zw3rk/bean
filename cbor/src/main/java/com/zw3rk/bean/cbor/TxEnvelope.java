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
 *   <li>read the body and the witness set;
 *   <li>the {@code is_valid} flag is present iff the next token is a bool ({@code peekTokenType >>=
 *       \case TypeBool}) — by token, never by the declared count;
 *   <li>the auxiliary slot is {@code decodeNullStrictMaybe}: {@code null}, or aux data, which is a
 *       map, a list or a tag ({@code Alonzo/TxAuxData.hs:302-313}). A bool, another simple value or
 *       a break is refused here;
 *   <li>the record size is 4 with the flag and 3 without; a definite header must equal it ({@code
 *       matchSize}, {@code Decoder.hs:655-657}, {@code :1358-1365});
 *   <li>an indefinite record must end on the break ({@code "Excess terms in array"}, {@code
 *       Decoder.hs:694-697});
 *   <li>no bytes may follow ({@code decodeFull}).
 * </ol>
 *
 * <p>This reader types the aux slot only as far as step 4 needs to place the record boundary: it
 * refuses the simple values and the break. Upstream also refuses a uint or a string there; bean
 * does not type that yet, on any path (a separate, pre-existing gap, ENV-SECURITY V11). Era rules
 * on the flag value are the caller's: Conway keeps {@code is_valid = false}, Dijkstra refuses it
 * ({@code Dijkstra/Tx.hs:154}).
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
    /** A bool or another simple value in the auxiliary slot. */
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
   * Read a standalone transaction envelope with the upstream grammar (see the class doc). Throws
   * {@link Malformed} for a grammar violation and {@link CborException} (or {@link
   * CborUnderflowException}) for bytes that are not CBOR, not an array, or end early.
   */
  public static Parts read(byte[] tx) {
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
    byte[] body = CborSegments.bytes(r.readRawItem());
    byte[] witnessSet = CborSegments.bytes(r.readRawItem());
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
      auxiliaryData = CborSegments.bytes(r.readRawItem());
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
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(body)
            .writeEncoded(witnessSet)
            .writeBool(valid);
    return withAux(w, auxiliaryData);
  }

  /**
   * The Dijkstra envelope upstream relays: {@code [body, witness_set, auxiliary_data / null]}, a
   * definite array of three over the verbatim parts; the flag is {@code OmitC} ({@code
   * Dijkstra/Tx.hs:391-398} at {@code a8202cd7f3}, {@code :459-466} at {@code d93c6546}).
   */
  public static byte[] dijkstra(byte[] body, byte[] witnessSet, byte[] auxiliaryData) {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeEncoded(body).writeEncoded(witnessSet);
    return withAux(w, auxiliaryData);
  }

  private static byte[] withAux(CborWriter w, byte[] auxiliaryData) {
    if (auxiliaryData == null) {
      w.writeNull();
    } else {
      w.writeEncoded(auxiliaryData);
    }
    return w.toByteArray();
  }
}
