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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.consensus.leios.EbForge;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.TransactionRef;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The producer-side Endorser-Block forge driver (CIP-0164 §2–3; ADR-0020, T2.1/T2.3). On each forge
 * tick (a slot the node is forging an RB for) it snapshots the mempool transactions, maps their
 * wire-neutral references into Leios values, packs them into an EB under the {@code S_EB-tx} byte
 * budget ({@link EbForge#forge}), and publishes the resulting EB — together with the referenced
 * transaction bodies — into the shared {@link LeiosProducerStore}, which announces it over
 * LeiosBlockNotify and serves its body + txs over LeiosFetch (T2.3 diffusion). An empty mempool
 * yields no EB.
 *
 * <p>The mempool snapshot keeps references index-aligned with the raw transaction bodies, so the
 * EB's packed prefix ({@link EbForge} preserves mempool order and never reorders) maps directly to
 * the bodies the store serves. The bodies diffuse separately from the EB structure (the EB carries
 * only references), exactly as CIP-0164 prescribes.
 *
 * <p><b>Stateless wiring.</b> Holds only the collaborators; {@link #onForgeTick} reads the current
 * mempool each call, so there is no producer-side mutable state here (the store owns the queues).
 */
public final class LeiosProducerNotifier {

  private final Mempool mempool;
  private final LeiosProducerStore store;
  private final long maxEbTxBytes;
  private final java.util.concurrent.atomic.AtomicBoolean warnedRelaxedMempool =
      new java.util.concurrent.atomic.AtomicBoolean(false);

  /**
   * The maximum tx references per EB — upstream {@code maxTxsPerEb} (the 500 KB {@code
   * maxMsgLeiosBlockBytesSize} EB-structure ceiling over the minimal 36-byte item; ≈13,888).
   */
  static final int MAX_TXS_PER_EB = 13_888;

  public LeiosProducerNotifier(Mempool mempool, LeiosProducerStore store, long maxEbTxBytes) {
    if (maxEbTxBytes < 0) {
      throw new IllegalArgumentException("maxEbTxBytes must be non-negative: " + maxEbTxBytes);
    }
    this.mempool = mempool;
    this.store = store;
    this.maxEbTxBytes = maxEbTxBytes;
  }

  /**
   * Forge and publish the EB for the RB being forged at {@code slot}. Returns the forged EB, or
   * empty when the mempool holds no forgeable transactions (no EB is announced in that case).
   *
   * @param slot the slot of the RB announcing this EB (rides the announcement)
   */
  public Optional<EndorserBlock> onForgeTick(long slot) {
    // Snapshot once so references and raw bodies stay index-aligned (the mempool is concurrent).
    return forgeFrom(slot, mempool.snapshot());
  }

  /**
   * Forge and publish the EB for the RB being forged at {@code slot}, from the given
   * <b>candidate</b> txs — on the respin packing rule the candidates are the mempool OVERFLOW the
   * RB-body packing left behind (disjoint from the body txs, same snapshot, mempool order;
   * NodeKernel.hs:885-931). No candidates ⇒ no EB ⇒ no announcement. Caps the EB at {@link
   * #MAX_TXS_PER_EB} references (the 500 KB EB-structure ceiling) on top of the byte budget.
   */
  public Optional<EndorserBlock> forgeFrom(long slot, List<Mempool.Tx> candidates) {
    if (!mempool.isFullValidationEnabled()) {
      if (warnedRelaxedMempool.compareAndSet(false, true)) {
        System.err.println(
            "🌿 WARNING: Leios EB producer is ignoring a relaxed mempool; EB bodies remain empty"
                + " until live UTxO + pparams validation is armed");
      }
      return Optional.empty();
    }
    List<Mempool.Tx> snapshot =
        candidates.size() > MAX_TXS_PER_EB ? candidates.subList(0, MAX_TXS_PER_EB) : candidates;
    List<EndorserBlock.TxRef> refs = new ArrayList<>(snapshot.size());
    List<byte[]> bodies = new ArrayList<>(snapshot.size());
    List<byte[]> ids =
        new ArrayList<>(snapshot.size()); // aligned with bodies, for the mempool drain
    for (Mempool.Tx tx : snapshot) {
      byte[] rawBody = tx.rawBody(); // null for validation-only txs — skipped (not forgeable)
      if (rawBody == null) {
        continue;
      }
      refs.add(toWireReference(tx.transactionRef().orElseThrow()));
      bodies.add(rawBody);
      ids.add(tx.transaction().txId());
    }
    if (refs.isEmpty()) {
      return Optional.empty(); // empty mempool ⇒ no EB this slot
    }

    EbForge.ForgeResult result = EbForge.forge(refs, maxEbTxBytes, /* certifiesPrevious */ false);
    EndorserBlock eb = result.eb();
    if (eb.referenceCount() == 0) {
      return Optional.empty(); // every candidate exceeded the budget
    }
    // EbForge packs a prefix in mempool order, so the first referenceCount() bodies are the packed
    // ones, index-aligned with eb.references().
    store.publishEb(slot, eb, bodies.subList(0, eb.referenceCount()));
    // Drain the EB-packed txs from the mempool, mirroring the RB forge-remove (ProducerWiring
    // onForged): a tx bean forged into an EB is not re-forged into the next EB or re-diffused by
    // us.
    // remove() is synchronized + idempotent, so racing the follow-path or RB drain is a harmless
    // no-op. (Drops on forge, before EB certification — the same trade-off RB forge makes; peers
    // re-diffuse if a forged EB never certifies.)
    mempool.remove(ids.subList(0, eb.referenceCount()));
    return Optional.of(eb);
  }

  /**
   * Map the ledger-neutral reference to the current Leios wire value without changing semantics.
   */
  static EndorserBlock.TxRef toWireReference(TransactionRef reference) {
    return new EndorserBlock.TxRef(reference.txId(), reference.size());
  }
}
