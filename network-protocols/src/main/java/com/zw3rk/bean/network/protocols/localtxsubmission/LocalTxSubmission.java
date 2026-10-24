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
package com.zw3rk.bean.network.protocols.localtxsubmission;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.ValueLayout;

/** Wire codec for {@link LocalTxSubmissionMessage} (local-tx-submission.cddl). */
public final class LocalTxSubmission {

  private LocalTxSubmission() {}

  /** {@code [0, tx]} — submit the era-wrapped GenTx (appended verbatim as one CBOR item). */
  public static byte[] submitTx(byte[] txCbor) {
    return new CborWriter(txCbor.length + 2)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeEncoded(txCbor)
        .toByteArray();
  }

  /** {@code [1]} — accept. */
  public static byte[] acceptTx() {
    return new CborWriter().writeArrayHeader(1).writeUInt(1).toByteArray();
  }

  /** {@code [2, rejectReason]} — reject, with the era error appended verbatim as one CBOR item. */
  public static byte[] rejectTx(byte[] reasonCbor) {
    return new CborWriter(reasonCbor.length + 2)
        .writeArrayHeader(2)
        .writeUInt(2)
        .writeEncoded(reasonCbor)
        .toByteArray();
  }

  /** {@code [3]} — done. */
  public static byte[] done() {
    return new CborWriter().writeArrayHeader(1).writeUInt(3).toByteArray();
  }

  /** Decode one message. */
  public static LocalTxSubmissionMessage decode(CborReader r) {
    long arity = r.readArrayHeader();
    long tag = r.readUInt();
    // NET5-1: validate the 64-bit tag before narrowing: a tag >= 2^32 whose low 32 bits alias a
    // valid message must not truncate into dispatch.
    if (tag < 0 || tag > Integer.MAX_VALUE) {
      throw new ProtocolException(
          "unknown LocalTxSubmission message tag " + Long.toUnsignedString(tag));
    }
    return switch ((int) tag) {
      case 0 -> {
        if (arity != 2) throw new ProtocolException("SubmitTx expected arity 2, got " + arity);
        yield new LocalTxSubmissionMessage.SubmitTx(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
      }
      case 1 -> {
        if (arity != 1) throw new ProtocolException("AcceptTx expected arity 1, got " + arity);
        yield new LocalTxSubmissionMessage.AcceptTx();
      }
      case 2 -> {
        if (arity != 2) throw new ProtocolException("RejectTx expected arity 2, got " + arity);
        yield new LocalTxSubmissionMessage.RejectTx(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
      }
      case 3 -> {
        if (arity != 1) throw new ProtocolException("Done expected arity 1, got " + arity);
        yield new LocalTxSubmissionMessage.Done();
      }
      default -> throw new ProtocolException("unknown LocalTxSubmission message tag " + tag);
    };
  }
}
