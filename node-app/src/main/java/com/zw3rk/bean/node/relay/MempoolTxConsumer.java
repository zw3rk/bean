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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;

/**
 * The TxSubmission2 consumer (responder) sink backed by the node's {@link Mempool}: peers' pulled
 * transactions are admitted to the same mempool that N2C submissions feed and the forge draws from,
 * so a transaction reaching the node by any route is validated once and then forged/diffused.
 * {@link #hasTx} lets the consumer skip requesting transactions already held (the protocol's
 * dedup).
 *
 * <p><b>#23 ingest cap (a max the ingest path enforces).</b> A relayed-tx flood is the load that
 * starves consensus (a ~50 tx/s flood wedged a live producer), so this INBOUND ingest path enforces
 * a conservative cap on the mempool's <em>tx count</em>: once the mempool already holds {@link
 * #cap} transactions, a further peer-relayed tx is dropped <em>before</em> any decode/validate work
 * — a full mempool can never generate unbounded diffusion (announce) load. The mempool's own byte
 * budget still bounds total bytes; this count cap complements it against a flood of tiny txs. The
 * cap is read via the mempool's existing {@link Mempool#size()} getter (no mempool internals are
 * touched) and applies ONLY to N2N-relayed ingest here — the operator's own N2C local submissions
 * (pool regs etc.) go through a separate path and are never dropped by it. Default {@link
 * #DEFAULT_INGEST_CAP} (generous — normal operation never hits it), overridable with {@code
 * -Dcardano.bean.mempool.ingest.cap}; {@code 0} or negative disables the cap (byte-budget only).
 */
public final class MempoolTxConsumer implements TxConsumer {

  /**
   * Conservative default tx-count cap for N2N-relayed ingest. Far above a healthy mempool's depth
   * (a couple of blocks' worth of txs), so it never throttles honest operation, yet it bounds the
   * announce/serve load a tiny-tx flood can pin. Overridable with {@code
   * -Dcardano.bean.mempool.ingest.cap}.
   */
  public static final int DEFAULT_INGEST_CAP = 4_096;

  private static int defaultCap() {
    return Integer.getInteger("cardano.bean.mempool.ingest.cap", DEFAULT_INGEST_CAP);
  }

  /**
   * The ingest cap this process will apply, for callers that need to reason about it alongside the
   * mempool's own tx-count cap — see the startup coherence check in {@code FullNodeMain}. Reads the
   * same property and default {@link #defaultCap()} uses.
   */
  public static int configuredCap() {
    return defaultCap();
  }

  private static final System.Logger LOG = System.getLogger(MempoolTxConsumer.class.getName());

  private final Mempool mempool;

  /** Max mempool tx count above which inbound relayed txs are dropped; {@code ≤ 0} disables it. */
  private final int cap;

  /** D2: relayed transactions shed at {@link #cap}, so the gate is never silent. */
  private final java.util.concurrent.atomic.AtomicLong droppedAtCap =
      new java.util.concurrent.atomic.AtomicLong();

  public MempoolTxConsumer(Mempool mempool) {
    this(mempool, defaultCap());
  }

  /**
   * @param cap the mempool tx-count ceiling for inbound relayed ingest; {@code ≤ 0} disables the
   *     cap (the mempool's byte budget still applies).
   */
  public MempoolTxConsumer(Mempool mempool, int cap) {
    this.mempool = mempool;
    this.cap = cap;
  }

  @Override
  public boolean hasTx(byte[] txId) {
    return mempool.hasTx(txId);
  }

  @Override
  public void receive(byte[] tx) {
    // #23 ingest cap: shed a relayed tx before any decode/validate work once the mempool is already
    // at the cap, so a flood cannot grow the mempool (and thus the diffusion load) without bound.
    // A dropped forward is at worst a re-submit (bean is not the authority for a relayed tx).
    // size() == cap already means "full", so drop at >= cap.
    //
    // D2 (2026-08-29): the depth is read LOCK-FREE. size() is synchronized on the mempool monitor,
    // which under load is held for seconds at a time by the O(mempool) revalidate — so the gate
    // that is meant to be the cheap pre-decode check queued behind exactly the work it exists to
    // avoid. sizeLockFree() reads the published snapshot instead; it can be one committed mutation
    // stale, which for a shed threshold is immaterial.
    if (cap > 0 && mempool.sizeLockFree() >= cap) {
      // D2: and the drop is COUNTED and reported. It used to be a bare `return` — no log, no
      // counter — so a node dropping every inbound tx looked exactly like a node whose peers had
      // gone quiet. During the 2026-08-29 flood that ambiguity cost real diagnosis time: the log
      // showed no relayed inserts and nothing said why. Logged on the first drop and then once per
      // power of two, so a sustained shed is visible without becoming the flood itself.
      long n = droppedAtCap.incrementAndGet();
      if ((n & (n - 1)) == 0) {
        LOG.log(
            System.Logger.Level.WARNING,
            "🚱 [tx-ingest] mempool at the ingest cap ("
                + cap
                + "): dropped "
                + n
                + " relayed tx(s) before decode. Inbound diffusion is throttled while this holds;"
                + " raise -Dcardano.bean.mempool.ingest.cap (or 0 to disable) if this is not"
                + " intended.");
      }
      return;
    }
    mempool.admit(tx); // validated + de-duplicated by the mempool; a rejected tx is simply dropped
  }

  /**
   * How many peer-relayed transactions this consumer has shed at the ingest cap. Exposed so the
   * gate is observable rather than silent — see {@link #receive}.
   */
  public long droppedAtCap() {
    return droppedAtCap.get();
  }
}
