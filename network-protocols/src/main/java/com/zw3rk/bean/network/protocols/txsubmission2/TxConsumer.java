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

/**
 * The sink a TxSubmission2 <em>consumer</em> (responder/inbound) pulls a peer's transactions into:
 * our mempool. {@link #hasTx} lets the consumer skip requesting transactions it already holds (the
 * dedup the protocol expects); {@link #receive} hands over an inner standalone Conway tx CBOR to be
 * decoded and added. Implemented in node-app over the ledger {@code Mempool}.
 */
public interface TxConsumer {

  /**
   * Whether {@code txId} (32-byte tx-body hash) is already in our mempool — if so, don't request
   * it.
   */
  boolean hasTx(byte[] txId);

  /** Accept a received transaction (inner standalone Conway tx CBOR) for mempool admission. */
  void receive(byte[] tx);

  /**
   * issue#1: {@link #receive(byte[])} for a transaction that arrived under the HardFork arm {@code
   * arm} (an arm code of {@code GenTxWire}: the era index, Byron's kind in the high byte, {@code
   * -1} when unknown). A historical arm's payload is that era's transaction (for Byron its {@code
   * MempoolPayload}), which the mempool must <em>match</em> to its tip era before admitting it.
   * Default: {@link #receive(byte[])}, for a consumer that judges no era (a capture records the
   * payload as it came).
   */
  default void receive(byte[] tx, int arm) {
    receive(tx);
  }

  /** The mempool's verdict on one received transaction, for the V2 inbound's bookkeeping. */
  enum Verdict {
    /** Admitted (or already held): the txid is resolved. */
    ACCEPTED,
    /** Refused by validation: a penalty against the peer, and another advertiser may try. */
    REJECTED,
    /** Not judged (a consumer that cannot say, or one that shed the tx unread). */
    UNKNOWN
  }

  /**
   * {@link #receive} with the verdict. The tx-submission V2 inbound uses it to retain an accepted
   * txid, let another advertiser try a rejected one, and score the peer (ouroboros-network {@code
   * 2f1c154f} {@code Inbound/V2.hs:241-279}). Default: {@link #receive}, then {@link
   * Verdict#UNKNOWN}, which V2 treats as resolved without scoring it.
   */
  default Verdict admit(byte[] tx) {
    receive(tx);
    return Verdict.UNKNOWN;
  }

  /**
   * issue#1: {@link #admit(byte[])} for a transaction that arrived under the HardFork arm {@code
   * arm} (see {@link #receive(byte[], int)}). Default: {@link #receive(byte[], int)}, then {@link
   * Verdict#UNKNOWN}.
   */
  default Verdict admit(byte[] tx, int arm) {
    receive(tx, arm);
    return Verdict.UNKNOWN;
  }

  /**
   * Whether the FAD-13/N2N-5 anti-spoof binding on returned bodies (Blake2b256(body) == advertised
   * txid, decodable arity-3/4) is enforced FATALLY for this consumer. The mempool wants it (default
   * {@code true}) — a spoofed or undecodable body must not be admitted. A CAPTURE consumer, whose
   * whole purpose is to record adversarial / malformed / spoofed-txid bodies, opts OUT ({@code
   * false}) so every returned body reaches {@link #receive} (which records it as undecodable)
   * instead of the binding ending the tx-submission responder before it is ever seen.
   */
  default boolean enforceReturnedTxBinding() {
    return true;
  }
}
