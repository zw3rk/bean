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
package com.zw3rk.bean.network.protocols.txsubmission2;

import java.util.List;

/**
 * TxSubmission2 (Node-to-Node mini-protocol 4) messages. The protocol is <em>pull-based</em>: the
 * <em>consumer</em> (mux responder) requests transaction ids and transactions; the
 * <em>provider</em> (mux initiator) sends {@link Init} first, then only ever replies. Tags and
 * shapes follow {@code lode/research/ouroboros-network/tx-submission2.md} (blueprint CDDL +
 * ouroboros-network codec).
 *
 * <p>Values here are era-unwrapped: a {@code txId} is the bare 32-byte Blake2b-256 of the
 * transaction body (our {@code Transaction.id()}), and a {@code tx} is the inner standalone Conway
 * transaction CBOR ({@code [body, witness_set, bool, auxiliary_data/null]}). The codec applies and
 * strips the Cardano HardFork envelope — {@code [6, …]} for Conway, with the tx additionally
 * tag-24-wrapped.
 */
public sealed interface TxSubmission2Message
    permits TxSubmission2Message.Init,
        TxSubmission2Message.RequestTxIds,
        TxSubmission2Message.ReplyTxIds,
        TxSubmission2Message.RequestTxs,
        TxSubmission2Message.ReplyTxs,
        TxSubmission2Message.Done {

  /**
   * {@code [6]} — the provider sends this first (StInit → StIdle), handing agency to the consumer.
   */
  record Init() implements TxSubmission2Message {}

  /**
   * {@code [0, blocking, ackNo, reqNo]} — the consumer acknowledges the {@code ackNo} oldest
   * outstanding txids and requests up to {@code reqNo} new ones. {@code blocking} must be true iff
   * no outstanding txids remain (the reply then blocks until ≥1 is available and is non-empty).
   */
  record RequestTxIds(boolean blocking, int ackNo, int reqNo) implements TxSubmission2Message {}

  /**
   * {@code [1, *[txid, size]]} — the provider announces txids in mempool order (so dependent
   * transactions stay ordered), each with its wire size in bytes. Indefinite-length list.
   */
  record ReplyTxIds(List<TxIdAndSize> txIds) implements TxSubmission2Message {}

  /**
   * {@code [2, *txid]} — the consumer requests the full txs for these outstanding txids (indefinite
   * list). {@code eras} holds the HardFork era arm of each requested txid when present; when empty
   * (or shorter than {@code txIds}), the encoder supplies its era argument.
   */
  record RequestTxs(List<byte[]> txIds, List<Integer> eras) implements TxSubmission2Message {

    public RequestTxs(List<byte[]> txIds) {
      this(txIds, List.of());
    }

    public int eraOf(int index) {
      return index < eras.size() ? eras.get(index) : -1;
    }
  }

  /**
   * {@code [3, *tx]} — the provider supplies the requested transactions (indefinite list). {@code
   * eras} holds the HardFork era arm each transaction arrived in, index for index, when the message
   * was decoded off the wire (the node decodes each transaction with that era's decoder, WS75); it
   * is empty for a message bean builds to send.
   */
  record ReplyTxs(List<byte[]> txs, List<Integer> eras) implements TxSubmission2Message {

    /** A reply to send: the era arm is applied by the encoder. */
    public ReplyTxs(List<byte[]> txs) {
      this(txs, List.of());
    }

    /** The era arm of transaction {@code index}, or {@code -1} when it is not known. */
    public int eraOf(int index) {
      return index < eras.size() ? eras.get(index) : -1;
    }
  }

  /**
   * {@code [4]} — the provider terminates from the blocking-txids state (StTxIdsBlocking → StDone).
   */
  record Done() implements TxSubmission2Message {}

  /**
   * A 32-byte txid (Blake2b-256 of the tx body) paired with the transaction's wire size and, when
   * decoded off the wire, the HardFork era arm it was announced under ({@code -1} when unspecified,
   * in which case the encoder supplies its era argument).
   */
  record TxIdAndSize(byte[] txId, long size, int era) {

    public TxIdAndSize(byte[] txId, long size) {
      this(txId, size, -1);
    }
  }
}
