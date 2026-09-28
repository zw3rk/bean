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
package com.zw3rk.bean.consensus.runtime;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Open an Endorser-Block-carried payload <b>structurally</b>, without decoding the transaction body
 * — the one seam every EB fold uses to recover {@code (body bytes, is_valid)} from the two wire
 * shapes an EB entry arrives in.
 *
 * <p><b>#173.</b> An RB transaction (and bean's own EB forge / the #167 vectors) hands a bare
 * {@code transaction_body} <b>map</b>; the Leios EB layer instead diffuses <b>standalone Conway
 * transactions</b> ({@code serialize' tx = [body, witness_set, valid, auxiliary_data]}, a CBOR
 * <b>array</b>). A fold that assumed the map form threw {@code "expected major type 5 but found
 * major type 4"} on every EB entry, and a best-effort catch then silently dropped it.
 *
 * <p>Structural, not typed, on purpose: a Dijkstra {@code sub_transactions} hierarchy is a body the
 * Conway decoder refuses (key 23), and it must still be recognised so the fold can take its
 * level-aware path rather than counting a drop. Mirrors {@code UtxoBlockDiff.openEnvelope} / {@code
 * UtxoBlockDiff.isCborArray}.
 *
 * <p>Extracted from {@code LedgerStateTracker}, which held the only copy while the sibling
 * governance fold had none — so a certified EB's proposals and votes were invisible to governance
 * even once its closure was delivered. One seam, one answer, both folds.
 */
public final class StandaloneTxEnvelope {

  private StandaloneTxEnvelope() {}

  /**
   * A standalone transaction opened far enough to name its body and its {@code is_valid}, without
   * decoding the body. {@code valid} is {@code true} when the flag is absent.
   */
  public record Opened(byte[] rawBody, boolean valid) {}

  /**
   * True iff {@code cbor} begins with a CBOR array header (major type 4) — the standalone-tx wire
   * form. A bare {@code transaction_body} is a map (major type 5).
   */
  static boolean isCborArray(byte[] cbor) {
    return cbor.length > 0 && new CborReader(MemorySegment.ofArray(cbor)).peekMajorType() == 4;
  }

  /**
   * The transaction body bytes of {@code payload}, read <b>without decoding the body</b>: the whole
   * payload when it is a bare body map, element 0 when it is a standalone {@code [body,
   * witness_set, (is_valid,) aux]} array, and {@code null} when it is neither (or is malformed —
   * the refusal belongs to the decode the caller runs next, which reports it with its own message).
   */
  static byte[] body(byte[] payload) {
    if (!isCborArray(payload)) {
      return payload.length > 0 ? payload : null;
    }
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(payload));
      r.readArrayHeader();
      return r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    } catch (RuntimeException notAWellFormedEnvelope) {
      return null;
    }
  }

  /**
   * The {@code is_valid} of a standalone transaction. A bare body map is always valid. A malformed
   * record (the wrong definite length, or an indefinite encoding that does not end on the break)
   * throws, as {@link #open} does.
   */
  static boolean isValid(byte[] payload) {
    return open(payload).valid();
  }

  /**
   * Open a standalone transaction the way cardano-ledger's {@code decodeRecordNamed} does
   * (cardano-ledger {@code a8202cd7f3}, {@code Alonzo/Tx.hs} and {@code Dijkstra/Tx.hs}).
   *
   * <p>A bare body map is always valid. An array is {@code [body, witness_set, auxiliary_data]} or
   * {@code [body, witness_set, is_valid, auxiliary_data]}. The flag is present only when the token
   * after the witness set is a bool ({@code peekTokenType >>= \case TypeBool}). The expected length
   * is then 4, otherwise 3, and a definite header must equal that length ({@code matchSize}). An
   * indefinite encoding must end with the break after the auxiliary item ("Excess terms in
   * array"). A 4-element array whose third item is not a bool is length 4 against an expected 3 and
   * is rejected — {@code n < 4 || readBool()} and {@code !atBool() || readBool()} both got this
   * wrong, the second by treating the missing flag as "valid".
   */
  public static Opened open(byte[] payload) {
    if (payload == null || payload.length == 0 || !isCborArray(payload)) {
      return new Opened(payload, true);
    }
    CborReader r = new CborReader(MemorySegment.ofArray(payload));
    long n = r.readArrayHeader();
    if (n >= 0 && n != 3 && n != 4) {
      throw new CborException(
          "standalone tx envelope has " + n + " elements; expected 3 or 4");
    }
    byte[] rawBody = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    r.readRawItem(); // witness_set
    boolean flag = r.atBool();
    boolean valid = true;
    if (flag) {
      valid = r.readBool();
    } else if (n < 0 && r.atBreak()) {
      throw new CborException("standalone tx envelope ended before auxiliary_data");
    }
    r.readRawItem(); // auxiliary_data / null
    int expected = flag ? 4 : 3;
    if (n >= 0) {
      if (n != expected) {
        throw new CborException(
            "standalone tx envelope has "
                + n
                + " elements; expected "
                + expected
                + (flag ? " (is_valid present)" : " (is_valid absent)"));
      }
    } else if (!r.tryReadBreak()) {
      throw new CborException("excess terms in an indefinite transaction envelope");
    }
    if (r.hasRemaining()) {
      throw new CborException("trailing bytes after transaction envelope");
    }
    return new Opened(rawBody, valid);
  }
}
