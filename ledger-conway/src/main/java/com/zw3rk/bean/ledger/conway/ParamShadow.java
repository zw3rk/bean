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

import java.util.Map;

/**
 * B4 (count only): a read-only observer of the mempool's first-time admission verdicts.
 *
 * <p>The mempool offers one {@link Sample} per verdict it reaches for a NEW transaction under full
 * validation. The observer judges it elsewhere (another thread) against parameters the mempool does
 * not use, and counts. It cannot change the verdict: the mempool has already computed it, passes
 * the sample by value, ignores the return, and swallows any {@link RuntimeException} from {@link
 * #offer}. The seam is {@code null} by default.
 *
 * <p>Implementations MUST be non-blocking: {@link #offer} runs under the mempool monitor.
 */
public interface ParamShadow {

  /**
   * Offer one verdict. Cheap, non-blocking, must not throw (a throw is swallowed and the sample is
   * lost). Called with the mempool monitor held.
   */
  void offer(Sample sample);

  /**
   * What the mempool decided and the minimum needed to judge it again elsewhere. Every component is
   * immutable: {@link Mempool.Tx}, {@link ProtocolParams}, {@link Transaction}, {@link WitnessSet}
   * and {@link UtxoEntry} are records of defensive copies with no lazily decoded or mutable state,
   * so a second thread may read them.
   *
   * @param tx the transaction as the mempool judged it
   * @param real the parameters the mempool judged it under (the object it used, not a copy)
   * @param slot the slot the mempool judged at ({@code effectiveSlot})
   * @param major the protocol major the mempool judged under
   * @param networkId the network id the mempool validates against
   * @param admitted true when the verdict was "admissible"
   * @param rejectReason the mempool's reason when rejected, else {@code null}
   * @param localOrigin true for an N2C submission, false for a relayed one
   * @param refScriptsBytes the reference-script total {@code validate} measured, or -1 when it did
   *     not measure one (a transaction the Dijkstra seam judges)
   * @param resolved the UTxO entries of the spend, reference and collateral inputs, captured BEFORE
   *     the verdict, only for a transaction that carries redeemers, certificates or governance
   *     proposals; empty otherwise
   * @param captureNanos nanoseconds the mempool spent capturing this sample
   */
  record Sample(
      Mempool.Tx tx,
      ProtocolParams real,
      long slot,
      int major,
      int networkId,
      boolean admitted,
      String rejectReason,
      boolean localOrigin,
      long refScriptsBytes,
      Map<Transaction.Input, UtxoEntry> resolved,
      long captureNanos) {}
}
