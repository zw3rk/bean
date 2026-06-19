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
package com.zw3rk.bean.sentry.protocol;

/**
 * The tx-body fetch policy (design §4.1) — it decides, per announced txid, whether to pull the full
 * body. The {@code tx_id_seen} observation is always emitted regardless; this only governs body
 * bandwidth.
 *
 * @param mode the policy mode
 * @param sampleRate for {@link Mode#BODIES_SAMPLED}, the fraction of txids to fetch (0.0–1.0)
 */
public record CapturePolicy(Mode mode, double sampleRate) {

  public enum Mode {
    /** Never fetch bodies — cheapest, ids only. */
    IDS_ONLY,
    /** Fetch a body the first time this sensor sees its txid (the default). */
    BODIES_NEW_LOCAL,
    /** Fetch a deterministic sample of new bodies. */
    BODIES_SAMPLED,
    /** Fetch every announced body from every peer (timing-grade, high bandwidth). */
    BODIES_AGGRESSIVE
  }

  public static CapturePolicy idsOnly() {
    return new CapturePolicy(Mode.IDS_ONLY, 0.0);
  }

  public static CapturePolicy bodiesNewLocal() {
    return new CapturePolicy(Mode.BODIES_NEW_LOCAL, 0.0);
  }

  public static CapturePolicy bodiesSampled(double rate) {
    return new CapturePolicy(Mode.BODIES_SAMPLED, rate);
  }

  public static CapturePolicy bodiesAggressive() {
    return new CapturePolicy(Mode.BODIES_AGGRESSIVE, 1.0);
  }

  /**
   * Whether to request the body for {@code txId}. May record {@code txId} in {@code seen} as a
   * side-effect (the dedup the {@code new-local}/{@code sampled} modes rely on).
   */
  public boolean fetchBody(byte[] txId, SeenCache seen) {
    return switch (mode) {
      case IDS_ONLY -> false;
      case BODIES_NEW_LOCAL -> seen.markIfNew(txId);
      case BODIES_SAMPLED -> inSample(txId) && seen.markIfNew(txId);
      case BODIES_AGGRESSIVE -> true;
    };
  }

  private boolean inSample(byte[] txId) {
    int first = txId.length > 0 ? (txId[0] & 0xFF) : 0;
    return (first / 256.0) < sampleRate;
  }
}
