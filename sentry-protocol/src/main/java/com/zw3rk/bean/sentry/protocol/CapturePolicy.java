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

  /**
   * ~1 in this many bloom <em>hits</em> still proceed to {@code claim} (SENTRY-2). The bloom is a
   * lossy pre-filter: a false positive would otherwise drop a unique body fleet-wide forever, since
   * the whole fleet shares one per-network bloom generation. Letting a small deterministic fraction
   * of hits claim anyway bounds that loss — the claim RPC is authoritative, so a true positive costs
   * only one extra claim while a false positive is recovered.
   */
  static final int BLOOM_HIT_BYPASS_ONE_IN = 16;

  public enum Mode {
    /** Never fetch bodies — cheapest, ids only. */
    IDS_ONLY,
    /** Fetch a body the first time this sensor sees its txid (the default). */
    BODIES_NEW_LOCAL,
    /** Fetch a deterministic sample of new bodies. */
    BODIES_SAMPLED,
    /** Fetch every announced body from every peer (timing-grade, high bandwidth). */
    BODIES_AGGRESSIVE,
    /**
     * Fetch a body only if it is new to this sensor AND not already in the fleet's known-set (the
     * coordinator's bloom) — so each unique body is fetched once <em>fleet-wide</em>
     * (lode/plan/bean-sentry-coordinator.md). The {@code tx_id_seen} observation is still emitted.
     *
     * <p>The bloom is a lossy pre-filter: a false positive would drop a unique body fleet-wide (the
     * fleet shares one generation). To bound that loss, {@link #BLOOM_HIT_BYPASS_ONE_IN} of hits
     * still proceed to claim (SENTRY-2), and the coordinator must roll generations before the bloom
     * saturates. The residual loss is small and self-healing across generations, not permanent.
     */
    GLOBAL_DEDUP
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

  public static CapturePolicy globalDedup() {
    return new CapturePolicy(Mode.GLOBAL_DEDUP, 0.0);
  }

  /**
   * Whether to request the body for {@code txId} (local-only modes). Equivalent to {@link
   * #fetchBody(String, byte[], SeenCache, KnownSet)} with no known-set, so {@code GLOBAL_DEDUP}
   * degrades to {@code new-local} here.
   */
  public boolean fetchBody(byte[] txId, SeenCache seen) {
    return fetchBody(null, txId, seen, null);
  }

  /**
   * Whether to request the body for {@code id}. May mark {@code id} in {@code seen} as a
   * side-effect. For {@code GLOBAL_DEDUP}, fetch when new to this sensor <em>and</em> either not in
   * the fleet {@code known} bloom (a null known-set means "nothing known yet", so we fetch
   * new-local) <em>or</em> in the small {@link #bloomHitBypass} fraction of hits (SENTRY-2 — bounds
   * the loss a bloom false positive would otherwise cause fleet-wide).
   */
  public boolean fetchBody(String network, byte[] id, SeenCache seen, KnownSet known) {
    return switch (mode) {
      case IDS_ONLY -> false;
      case BODIES_NEW_LOCAL -> seen.markIfNew(id);
      case BODIES_SAMPLED -> inSample(id) && seen.markIfNew(id);
      case BODIES_AGGRESSIVE -> true;
      case GLOBAL_DEDUP ->
          seen.markIfNew(id)
              && (known == null
                  || !known.mightContain(network, id)
                  || bloomHitBypass(network, id, known));
    };
  }

  /**
   * A small, deterministic, generation-rotated fraction of bloom <em>hits</em> that still proceed to
   * claim (SENTRY-2). Keying on the bloom generation rotates the bypass bucket on every refresh, so a
   * stuck false positive gets a fresh chance each generation; keying on the id makes the decision
   * fleet-consistent (all sensors on the same generation agree), so a bypassed body is not fanned out
   * to every sensor at once. See {@link #BLOOM_HIT_BYPASS_ONE_IN}.
   */
  private static boolean bloomHitBypass(String network, byte[] id, KnownSet known) {
    long gen = known.generation(network).orElse(0L);
    long h = 0xcbf29ce484222325L; // FNV-1a 64-bit offset basis (same fold as SeenCache.key)
    for (byte b : id) {
      h ^= (b & 0xFFL);
      h *= 0x100000001b3L; // FNV-1a prime
    }
    h ^= gen;
    h *= 0x100000001b3L; // rotate the bypass bucket per bloom generation
    return Long.remainderUnsigned(h, BLOOM_HIT_BYPASS_ONE_IN) == 0;
  }

  private boolean inSample(byte[] txId) {
    int first = txId.length > 0 ? (txId[0] & 0xFF) : 0;
    return (first / 256.0) < sampleRate;
  }
}
