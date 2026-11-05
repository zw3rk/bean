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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * The pure core of the tx-submission V2 fetch tiers, after ouroboros-network {@code 2f1c154f}
 * {@code TxSubmission/Inbound/V2/Tier.hs}.
 *
 * <p>Local roots are always fast. A peer that is itself a tx source ({@link #isSource}) is fast
 * while it produces. The first {@code txFastPeers} of the other peers in a salted order ({@link
 * #orderFast}) are fast until the next salt. Everyone else waits {@link #slowWaitNanos} between txid
 * requests, blocking ones included. Nothing a peer sends can move another peer down.
 *
 * <p>The generator is SplitMix64 as upstream's ({@code System.Random.SplitMix}). The address hash
 * is FNV-1a over the peer label, not Haskell's {@code Hashable}: the order is uniform either way,
 * which is all the tier needs, but it is not bit-identical with a Haskell node's.
 */
public final class TxInboundV2Tiers {

  /** A peer's tier: polled at once, or spaced by the slow cadence. */
  public enum Tier {
    FAST,
    SLOW
  }

  private static final long GOLDEN_GAMMA = 0x9e3779b97f4a7c15L;

  private TxInboundV2Tiers() {}

  /**
   * How many novel accepted txs inside the window make a source: the rate over the window, rounded
   * up, a product within a billionth of a whole number counting as that number; zero when the rule
   * is off ({@code Tier.hs:66-69}).
   */
  public static int sourceCount(TxInboundV2Policy policy) {
    if (policy.txSourceRate() <= 0) {
      return 0;
    }
    double window = policy.txSourceWindowNanos() / 1e9;
    return (int) Math.ceil(policy.txSourceRate() * window - 1e-9);
  }

  /**
   * A peer is a source while it has delivered {@link #sourceCount} novel accepted txs and the
   * oldest of those is still inside the window ({@code Tier.hs:73-82}). {@code novelAt} holds the
   * newest {@code sourceCount} times, oldest first.
   */
  public static boolean isSource(TxInboundV2Policy policy, long nowNanos, List<Long> novelAt) {
    int n = sourceCount(policy);
    if (n < 1 || novelAt.size() < n) {
      return false;
    }
    long oldest = novelAt.get(novelAt.size() - n);
    return oldest + policy.txSourceWindowNanos() >= nowNanos;
  }

  /**
   * Record {@code count} novel accepted txs at {@code now}, keeping the newest {@link #sourceCount}
   * ({@code Tier.hs:86-93}).
   */
  public static List<Long> recordNovel(
      TxInboundV2Policy policy, long nowNanos, int count, List<Long> novelAt) {
    int n = sourceCount(policy);
    if (n <= 0 || count <= 0) {
      return novelAt;
    }
    List<Long> out = new ArrayList<>(novelAt);
    for (int i = 0; i < Math.min(n, count); i++) {
      out.add(nowNanos);
    }
    return List.copyOf(out.subList(Math.max(0, out.size() - n), out.size()));
  }

  /**
   * The slow tier's wait before its next txid request: the cadence jittered symmetrically by the
   * jitter fraction, {@code cadence · (1 + jitter · (2u − 1))} for a uniform {@code u} in {@code
   * [0, 1)} ({@code Tier.hs:99-103}). Default: 0.4 s to 0.6 s.
   */
  public static long slowWaitNanos(TxInboundV2Policy policy, double u) {
    return (long) (policy.txSlowCadenceNanos() * (1 + policy.txSlowJitter() * (2 * u - 1)));
  }

  /** One SplitMix64 step: a uniform draw in {@code [0, 1)} and the next seed ({@code :109-112}). */
  public static Draw nextJitter(long seed) {
    long gamma = mixGamma(seed + GOLDEN_GAMMA);
    long state = mix64(seed) + gamma;
    double u = (mix64(state) >>> 11) * 0x1.0p-53;
    return new Draw(u, state);
  }

  /** A uniform draw and the generator's next seed. */
  public record Draw(double u, long nextSeed) {}

  /** A peer in the salted order: its label and registration number (for ties). */
  public record Ranked(String label, long registration) {}

  /**
   * A peer's rank: its label hashed with the salt and passed through a SplitMix step, then its
   * registration number for ties ({@code Tier.hs:118-120}).
   */
  static long rank(long salt, String label) {
    return mix64(mix64(salt ^ fnv1a(label)) + GOLDEN_GAMMA);
  }

  /** The fast tier: the first {@code k} peers by {@link #rank}, all when there are no more. */
  public static List<Ranked> orderFast(int k, long salt, List<Ranked> peers) {
    if (k <= 0) {
      return List.of();
    }
    return peers.stream()
        .sorted(
            Comparator.comparingLong((Ranked r) -> rank(salt, r.label()))
                .thenComparingLong(Ranked::registration))
        .limit(k)
        .toList();
  }

  /** A fresh salt from a seed: one SplitMix64 output. */
  static long salt(long seed) {
    return mix64(seed + GOLDEN_GAMMA);
  }

  private static long fnv1a(String s) {
    long h = 0xcbf29ce484222325L;
    for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
      h ^= b & 0xff;
      h *= 0x100000001b3L;
    }
    return h;
  }

  private static long mix64(long z) {
    z = (z ^ (z >>> 33)) * 0xff51afd7ed558ccdL;
    z = (z ^ (z >>> 33)) * 0xc4ceb9fe1a85ec53L;
    return z ^ (z >>> 33);
  }

  /** splitmix's {@code mixGamma}: {@code mix64variant13}, odd, with enough bit transitions. */
  private static long mixGamma(long z) {
    z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
    z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
    z = (z ^ (z >>> 31)) | 1L;
    int n = Long.bitCount(z ^ (z >>> 1));
    return n >= 24 ? z : z ^ 0xaaaaaaaaaaaaaaaaL;
  }
}
