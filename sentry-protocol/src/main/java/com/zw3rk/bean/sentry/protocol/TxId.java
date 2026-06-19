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
package com.zw3rk.bean.sentry.protocol;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * The optional edge transaction-id computation (design §2, §9): the Cardano txid is {@code
 * Blake2b-256} of the transaction <em>body</em> — element 0 of the tx array {@code [body,
 * witness_set, is_valid, aux_data]}, hashed over its original bytes. This is the 5-line,
 * dependency-free helper the design promised: {@link CborReader#readRawItem} (cbor) + {@link
 * Blake2b#hash256} (crypto), both already edge dependencies, byte-identical to ledger's {@code
 * ConwayTx.txId}.
 *
 * <p>It is <b>not</b> validation — it computes identity, never accepts/rejects. It is decode-
 * tolerant: an undecodable (malformed/adversarial) tx yields an empty id, never an exception, so
 * the body is still captured and the central side can recompute the id from the spooled raw bytes.
 */
public final class TxId {

  private static final byte[] EMPTY = new byte[0];

  private TxId() {}

  /** The Cardano txid of {@code txCbor}, or an empty array if it cannot be parsed. */
  public static byte[] cardanoTxIdOrEmpty(byte[] txCbor) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(txCbor));
      r.readArrayHeader(); // [body, witnessSet, isValid, auxData]
      byte[] body = r.readRawItem().toArray(ValueLayout.JAVA_BYTE); // element 0, verbatim bytes
      return Blake2b.hash256(body);
    } catch (RuntimeException undecodable) {
      return EMPTY;
    }
  }
}
