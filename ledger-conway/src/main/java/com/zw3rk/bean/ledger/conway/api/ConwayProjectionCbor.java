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
package com.zw3rk.bean.ledger.conway.api;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import java.lang.foreign.MemorySegment;

/**
 * Shared compatibility-sensitive transaction-body framing for the Conway owner-neutral projections.
 *
 * <p>Both the governance and the state-event projections accept exactly one complete transaction
 * body with no trailing bytes, decoded under the same framing contract.
 */
final class ConwayProjectionCbor {

  private ConwayProjectionCbor() {}

  /**
   * Reject {@code bytes} unless they hold exactly one complete transaction body with no trailing
   * bytes.
   *
   * <p>LED13-1: the body is framed as the node's Conway decoder (version 9) does, so a pre-PV12
   * header-first RecD record (9f ff f1 … fk) is accepted exactly as {@code
   * LedgerTransactionProjection} accepts it. A structural {@code readRawItem} ends such a record at
   * the break and misreads its fields as trailing bytes. When the grammar refuses a historical
   * shape (e.g. a Shelley empty update), fall back to the structural framing so the body reaches
   * the format's own decoder and fails there with its own verdict, as before.
   */
  static void requireSingleCborItem(byte[] bytes, String label) {
    requireSingleCborItem(bytes, label, ConwayBlockBody.CONWAY_DECODER_VERSION);
  }

  /**
   * As {@link #requireSingleCborItem(byte[], String)}, the body framed at {@code decoderVersion}
   * ({@link com.zw3rk.bean.cbor.TxEnvelope#decoderVersionFor(int)} of the block's protocol major),
   * so a Dijkstra body is framed as the node's decoder at 12 framed it. The structural fallback
   * below is unchanged at every version.
   */
  static void requireSingleCborItem(byte[] bytes, String label, int decoderVersion) {
    CborReader reader = new CborReader(MemorySegment.ofArray(bytes));
    try {
      TxPartGrammar.read(reader, TxPartGrammar.Part.BODY, decoderVersion);
    } catch (CborException ignored) {
      CborReader structural = new CborReader(MemorySegment.ofArray(bytes));
      structural.readRawItem();
      if (structural.hasRemaining()) {
        throw new IllegalArgumentException(label + " has trailing bytes");
      }
      return;
    }
    if (reader.hasRemaining()) {
      throw new IllegalArgumentException(label + " has trailing bytes");
    }
  }
}
