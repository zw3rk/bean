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
package com.zw3rk.bean.ledger.dijkstra;

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.List;
import java.util.Optional;

/**
 * A decoded Dijkstra transaction body. The Conway-identical fields (keys 0-22) are carried by the
 * embedded {@link Transaction} — decoded by reusing {@link
 * com.zw3rk.bean.ledger.conway.ConwayTx} — so this record adds only what the Dijkstra delta
 * introduces:
 *
 * <ul>
 *   <li>the transaction id over the <em>original</em> body bytes ({@code txId}) — the embedded
 *       Conway {@link Transaction}'s own id is computed over a Conway-only re-projection of the
 *       body (with the Dijkstra keys stripped) and is therefore <b>not</b> authoritative; always
 *       read {@link #txId()} here;
 *   <li>the four new body keys, preserved as raw CBOR so the validator increment can interpret them
 *       without re-decoding the whole body: {@code guards} (key 14), {@code subTransactions} (key
 *       23), {@code directDeposits} (key 25), {@code accountBalanceIntervals} (key 26). Each is
 *       {@link Optional#empty()} when the body omits that key.
 * </ul>
 *
 * <p>The {@code byte[]} fields are defensively copied in the compact constructor; the generated
 * accessors return the internal arrays, which callers must treat as read-only.
 */
public record DijkstraTransaction(
    byte[] txId,
    Transaction conway,
    Optional<byte[]> guards,
    Optional<byte[]> subTransactions,
    Optional<byte[]> directDeposits,
    Optional<byte[]> accountBalanceIntervals) {

  /** Defensive copy of the txid and the preserved raw-CBOR fields (each Optional may be empty). */
  public DijkstraTransaction {
    txId = txId.clone();
    guards = guards.map(byte[]::clone);
    subTransactions = subTransactions.map(byte[]::clone);
    directDeposits = directDeposits.map(byte[]::clone);
    accountBalanceIntervals = accountBalanceIntervals.map(byte[]::clone);
  }

  // ----- Conway-shared field delegates (so callers need not reach through `conway()`) -----

  /** The spending inputs (body key 0). */
  public List<Transaction.Input> inputs() {
    return conway.inputs();
  }

  /** The outputs (body key 1). */
  public List<Transaction.Output> outputs() {
    return conway.outputs();
  }

  /** The fee in lovelace (body key 2). */
  public long fee() {
    return conway.fee();
  }

  /** The certificate summary (body key 4) — tags 0/1 are rejected at decode (Dijkstra delta). */
  public Certificates certificates() {
    return conway.certificates();
  }

  /** The mint/burn bundle (body key 9). */
  public MultiAsset mint() {
    return conway.mint();
  }

  /** The reference inputs (body key 18) — read, not spent. */
  public List<Transaction.Input> referenceInputs() {
    return conway.referenceInputs();
  }

  /** The total withdrawals coin (body key 5). */
  public long withdrawals() {
    return conway.withdrawals();
  }

  /**
   * The typed {@code guards} (body key 14), decoded from the preserved raw CBOR — {@link
   * Optional#empty()} when the body carries no guards. The raw form ({@link #guards()}) is retained
   * verbatim for re-emission and hashing; this is the structured view the validator consumes to map
   * each guard credential to its witness obligation (key-hash → vkey witness, script-hash →
   * guarding-script need). Decoded on demand (the body's id is over the raw bytes, never this).
   */
  public Optional<DijkstraGuards> guardsDecoded() {
    return guards.map(DijkstraGuards::decode);
  }
}
