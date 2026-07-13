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
package com.zw3rk.bean.network.protocols.leios;

import java.util.List;

/**
 * A hook invoked the moment an Endorser Block's transaction bodies are <b>observed</b> (fetched or
 * forged) and cached in memory, keyed by the EB's announce slot. It lets a downstream owner persist
 * them durably at the source (#193 / RCA #189) — <em>independently</em> of whether/when the RB that
 * anchors the EB is later adopted and folded.
 *
 * <p><b>Why at observe-time, not fold-time.</b> On the demo (magic-164) wire the EB layer is
 * fetched on a <em>dedicated</em> connection ({@code LeiosEbFollower}), asynchronously from the
 * ledger follow that adopts ranking blocks. An EB can therefore land in memory <em>after</em> its
 * RB was already adopted (RB-only), so a persist that only fires when the fold <em>resolves</em> an
 * EB by slot silently misses every such EB — the exact gap that left {@code eb-txs.dat} empty after
 * a genesis→tip refold despite thousands of live folds. Persisting here, at the population point,
 * captures every observed EB regardless of fold timing.
 *
 * <p>Implementations must be cheap and non-throwing on the hot path (a fetch loop); {@code
 * txBodies} is in EB reference order and must not be retained/mutated by the callee beyond copying.
 */
@FunctionalInterface
public interface EbTxSlotObserver {

  /** No-op observer (the default when no durable sink is wired). */
  EbTxSlotObserver NONE = (slot, txBodies) -> {};

  /**
   * Called with the announce {@code slot} of an EB whose transaction bodies were just cached. May
   * be called more than once for a slot (re-fetch, equivocation); a durable sink should be
   * first-writer-wins per slot.
   */
  void onEbTxs(long slot, List<byte[]> txBodies);
}
