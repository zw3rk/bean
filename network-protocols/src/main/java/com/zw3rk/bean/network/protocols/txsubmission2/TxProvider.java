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
 * The source a TxSubmission2 <em>provider</em> (initiator/outbound) announces and serves to a peer:
 * our mempool, viewed in arrival order through a monotone index (so "give me the next entries after
 * N" yields fresh transactions in order — dependent txs stay ordered). Implemented in node-app over
 * the ledger {@code Mempool} (keeps the ledger dependency out of network-protocols, like {@link
 * com.zw3rk.bean.network.protocols.ChainReader} for ChainSync).
 */
public interface TxProvider {

  /**
   * A mempool entry to announce: the txid (32-byte Blake2b-256 of the tx body), the transaction's
   * wire size in bytes, the inner standalone tx CBOR (for {@code MsgReplyTxs}), and the HardFork
   * era arm the transaction arrived under (a {@code GenTxWire} arm code — e.g. {@code
   * TxSubmission2.DIJKSTRA_ERA} for a Dijkstra tx a relay forwards — or {@code -1} when unknown,
   * in which case it is announced and served under the session's era). The arm matters: the bytes
   * are that era's transaction and a peer decodes them with that era's decoder, so a forward
   * buffer that re-tags a Dijkstra tx with the Conway arm gets it refused (2026-12-18, tx
   * 4c9349b8 — the inbound half is {@code InboundN2nListener.TransactionDelivery.deliver(rawCbor,
   * arm)}).
   */
  record Entry(byte[] txId, long size, byte[] tx, int arm) {
    /**
     * Defensively copies the tx-id and tx bytes; accessors return the internal (read-only) arrays.
     */
    public Entry {
      txId = txId.clone();
      tx = tx.clone();
    }

    /** An entry whose era arm is unknown ({@code -1}): announced/served under the session era. */
    public Entry(byte[] txId, long size, byte[] tx) {
      this(txId, size, tx, -1);
    }
  }

  /**
   * Up to {@code max} entries at mempool positions {@code [fromIndex, …)}, in arrival order (fewer,
   * or empty, when the mempool has no more). The provider advances {@code fromIndex} as it
   * announces; a static mempool simply runs dry.
   */
  List<Entry> entriesFrom(int fromIndex, int max);

  /**
   * I1: note that {@code txId}'s BODY has actually been handed to a peer, so the source may treat
   * it as diffused. Called by the provider loop on each served transaction, once the network has
   * taken it — announcing an id is not diffusion, delivering the body is.
   *
   * <p>The shed policy uses this to prefer evicting a local transaction the network already has
   * over one it has never seen: dropping the former costs a re-request, dropping the latter can
   * lose the transaction. Default no-op, so a static/test provider needs no diffusion ledger, and
   * an implementation MUST NOT block — this runs on the serve path.
   */
  default void markServed(byte[] txId) {}

  /**
   * NET29-1: withdraw a previous announcement the provider could not serve in its reply (the {@code
   * MsgReplyTxs} byte cap truncated it). The consumer treats requested-but-omitted ids as dropped
   * and acknowledges the whole batch, so without this the transaction would never be re-announced
   * to that peer. The provider must make the id announceable again on a later round. Default no-op,
   * so a static/test provider is unaffected; an implementation MUST NOT block — this runs on the
   * serve path.
   */
  default void unannounce(byte[] txId) {}

  /**
   * A monotone version bumped whenever the underlying mempool gains a transaction. Capture it
   * before an {@link #entriesFrom} check, then pass it to {@link #awaitChange}. The default (for a
   * static/test provider with no change signal) is a constant, so {@link #awaitChange} simply waits
   * out the timeout; the mempool-backed provider overrides both to be event-driven. Keeping a
   * default here also preserves {@code TxProvider}'s single-abstract-method (lambda) form.
   */
  default long changeVersion() {
    return 0L;
  }

  /**
   * Block until {@link #changeVersion()} differs from {@code lastSeenVersion} (a transaction
   * arrived) or {@code timeout} elapses — the event-driven wait that replaces polling {@link
   * #entriesFrom} while a blocking request is held open (no poll latency before diffusion). The
   * default sleeps the timeout (a periodic re-check for providers without a change signal); the
   * mempool-backed provider overrides it to wake the instant a tx is accepted.
   */
  default void awaitChange(long lastSeenVersion, java.time.Duration timeout) {
    try {
      Thread.sleep(Math.max(0L, timeout.toMillis()));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
