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
package com.zw3rk.bean.ledger.conway;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A transaction mempool: the ordered set of transactions that are valid against the current chain
 * tip <em>plus</em> the transactions already in the mempool (so dependent transactions chain
 * correctly). Each candidate is validated with the phase-1 ledger rules ({@link LedgerValidator});
 * since {@code applyTransaction} performs all its checks before mutating its UTxO, a rejected
 * candidate leaves the mempool state untouched.
 *
 * <p>The mempool keeps a working UTxO (the tip's, copied, with the accepted transactions applied)
 * and enforces a byte budget. On a tip change, {@link #revalidate} rebuilds against the new tip,
 * dropping transactions that no longer apply (e.g. their inputs were spent by the adopted block).
 * The block forge and the TxSubmission2 server draw their transactions from {@link #snapshot}.
 *
 * <p>Lives with the Praos/forge pieces in ledger-conway. Not thread-safe; a single owner (the
 * node's mempool thread) drives it. The working-UTxO copy is a first-cut simplification — a layered
 * overlay over the tip avoids copying the whole set and is the intended optimization.
 */
public final class Mempool {

  /** A mempool transaction: the decoded body, its witnesses, and its serialized size. */
  public record Tx(Transaction transaction, WitnessSet witnessSet, int size) {}

  private final ProtocolParams pparams; // null => skip fee/size/min-UTxO checks
  private final int networkId;
  private final long maxBytes;
  private final List<Tx> accepted = new ArrayList<>();
  private Map<Transaction.Input, UtxoEntry> working;
  private LedgerValidator validator;
  private long bytes;

  public Mempool(
      Map<Transaction.Input, UtxoEntry> tipUtxo,
      ProtocolParams pparams,
      int networkId,
      long maxBytes) {
    this.pparams = pparams;
    this.networkId = networkId;
    this.maxBytes = maxBytes;
    setTip(tipUtxo);
  }

  /**
   * Try to add {@code tx}. Returns {@code false} (leaving the mempool unchanged) if it would exceed
   * the byte budget or fails phase-1 validation against the tip-plus-mempool state
   * (missing/already-spent inputs, bad witnesses, value not conserved, …).
   */
  public boolean add(Tx tx) {
    if (bytes + tx.size() > maxBytes) {
      return false;
    }
    try {
      validator.applyTransaction(tx.transaction(), tx.witnessSet());
    } catch (ValidationException rejected) {
      return false;
    }
    accepted.add(tx);
    bytes += tx.size();
    return true;
  }

  /**
   * Rebuild the mempool against a new chain tip, keeping (in order) only the transactions that
   * still apply.
   */
  public void revalidate(Map<Transaction.Input, UtxoEntry> newTipUtxo) {
    List<Tx> previous = List.copyOf(accepted);
    setTip(newTipUtxo);
    for (Tx tx : previous) {
      add(tx);
    }
  }

  /** The accepted transactions, in arrival order (for block inclusion / serving). */
  public List<Tx> snapshot() {
    return List.copyOf(accepted);
  }

  public int size() {
    return accepted.size();
  }

  public long byteSize() {
    return bytes;
  }

  private void setTip(Map<Transaction.Input, UtxoEntry> tipUtxo) {
    this.working = new HashMap<>(tipUtxo); // the validator mutates this; keep the tip's map intact
    this.validator =
        pparams == null
            ? new LedgerValidator(working)
            : new LedgerValidator(working, pparams, networkId);
    this.validator.beginBlock(); // accumulate applied transactions into the working UTxO
    this.accepted.clear();
    this.bytes = 0;
  }
}
