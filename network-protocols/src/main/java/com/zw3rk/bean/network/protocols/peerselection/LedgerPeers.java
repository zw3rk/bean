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
package com.zw3rk.bean.network.protocols.peerselection;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.random.RandomGenerator;

/**
 * Stake-weighted ledger-peer sampling — the P2P eclipse-resistance source. Mirrors {@code
 * PeerSelection/LedgerPeers.hs} + {@code LedgerPeers/Utils.hs} (ouroboros-network@1671947b). The
 * on-chain stake-pool registrations reduce to {@code (relativeStake, relays)} per pool; a draw
 * selects a <em>pool</em> with probability proportional to its (adjusted) stake, then a
 * <em>relay</em> uniformly within that pool. Sampling peers stake-weighted across the whole network
 * makes an outbound peer set hard to eclipse.
 *
 * <p>Two distributions:
 *
 * <ul>
 *   <li><b>All-ledger</b> ({@link LedgerPeersKind#ALL}): every pool, with each stake passed through
 *       {@code sqrt} (flattening — small pools are sampled more than pure linear weighting).
 *   <li><b>Big-ledger</b> ({@link LedgerPeersKind#BIG}): only the largest pools that together hold
 *       {@link #BIG_LEDGER_PEER_QUOTA} (90%) of stake, linearly weighted. Used during
 *       sync/bootstrap.
 * </ul>
 *
 * <p>This is the pure sampling core. The live source of {@code (stake, relays)} (the ledger's
 * CertState) and DNS resolution of {@link RelayAccessPoint.Domain}/{@code SrvDomain} relays are
 * deferred seams (see {@code peer-selection-governor.md}).
 */
public final class LedgerPeers {

  private LedgerPeers() {}

  /** Big ledger peers are the largest pools holding, in aggregate, 90% of the staked stake. */
  public static final Rational BIG_LEDGER_PEER_QUOTA = Rational.of(9, 10);

  private static final BigInteger TWO_POW_64 = BigInteger.ONE.shiftLeft(64);

  /**
   * Cap on the relays one pool contributes to the candidate set (PS-6). A real pool registers a
   * handful of relays (1–3, occasionally more for redundancy); this bounds an adversarial or
   * bloated registration without affecting legitimate pools. Truncating affects only sampling
   * fidelity (a discovery heuristic), not consensus.
   */
  public static final int MAX_RELAYS_PER_POOL = 32;

  /** Which stake distribution to sample from. */
  public enum LedgerPeersKind {
    ALL,
    BIG
  }

  /** One pool's relative stake and its (non-empty) declared relays. */
  public record PoolRelays(Rational stake, List<RelayAccessPoint> relays) {
    public PoolRelays {
      // PS-6: bound the per-pool relays before copying; a bloated/adversarial registration cannot
      // flood the candidate set. Truncate rather than reject (a discovery heuristic, not
      // consensus).
      relays =
          relays.size() > MAX_RELAYS_PER_POOL
              ? List.copyOf(relays.subList(0, MAX_RELAYS_PER_POOL))
              : List.copyOf(relays);
    }
  }

  /**
   * Renormalise the pools' relative stakes to sum to 1, dropping relay-less pools. For {@link
   * LedgerPeersKind#ALL} each stake is first passed through {@code sqrt} (the only floating-point
   * step, as upstream); for {@link LedgerPeersKind#BIG} the stake is used linearly.
   */
  public static List<PoolRelays> recomputeRelativeStake(
      LedgerPeersKind kind, List<PoolRelays> pools) {
    List<PoolRelays> withRelays = pools.stream().filter(p -> !p.relays().isEmpty()).toList();
    List<Rational> adjusted =
        withRelays.stream()
            .map(
                p ->
                    kind == LedgerPeersKind.ALL
                        ? Rational.fromDouble(Math.sqrt(p.stake().doubleValue()))
                        : p.stake())
            .toList();
    Rational total = adjusted.stream().reduce(Rational.ZERO, Rational::add);
    if (total.compareTo(Rational.ZERO) == 0) {
      return List.of();
    }
    List<PoolRelays> out = new ArrayList<>(withRelays.size());
    for (int i = 0; i < withRelays.size(); i++) {
      out.add(new PoolRelays(adjusted.get(i).divide(total), withRelays.get(i).relays()));
    }
    return out;
  }

  /**
   * The all-ledger cumulative-stake map: {@code recomputeRelativeStake(ALL)} folded into a sorted
   * map keyed by cumulative stake (each key is a pool's upper boundary in {@code [0,1]}).
   */
  public static NavigableMap<Rational, PoolRelays> accumulatedAll(List<PoolRelays> pools) {
    return accumulate(recomputeRelativeStake(LedgerPeersKind.ALL, pools));
  }

  /**
   * The big-ledger cumulative-stake map: {@code recomputeRelativeStake(BIG)}, sorted by stake
   * descending, accumulated, keeping pools up to and including the one that crosses {@link
   * #BIG_LEDGER_PEER_QUOTA} (the top ~90% of stake).
   */
  public static NavigableMap<Rational, PoolRelays> accumulatedBig(List<PoolRelays> pools) {
    List<PoolRelays> normalized = recomputeRelativeStake(LedgerPeersKind.BIG, pools);
    List<PoolRelays> sortedDesc =
        normalized.stream()
            .sorted(Comparator.comparing(PoolRelays::stake, Comparator.reverseOrder()))
            .toList();
    NavigableMap<Rational, PoolRelays> map = new TreeMap<>();
    Rational prevCum = Rational.ZERO;
    for (PoolRelays pool : sortedDesc) {
      // takeWhilePrev: keep a pool only while the cumulative stake of all *preceding* pools ≤ 0.9.
      if (prevCum.compareTo(BIG_LEDGER_PEER_QUOTA) > 0) {
        break;
      }
      Rational cum = prevCum.add(pool.stake());
      map.put(cum, pool);
      prevCum = cum;
    }
    return map;
  }

  private static NavigableMap<Rational, PoolRelays> accumulate(List<PoolRelays> pools) {
    NavigableMap<Rational, PoolRelays> map = new TreeMap<>();
    Rational cum = Rational.ZERO;
    for (PoolRelays pool : pools) {
      cum = cum.add(pool.stake());
      map.put(cum, pool);
    }
    return map;
  }

  /** Sample {@code count} ledger peers from the all-ledger (sqrt-weighted) distribution. */
  public static List<RelayAccessPoint> selectAll(
      RandomGenerator rng, List<PoolRelays> pools, int count) {
    return pickPeers(rng, accumulatedAll(pools), count, LedgerPeersKind.ALL);
  }

  /** Sample {@code count} big-ledger peers from the top-90%-stake (linear) distribution. */
  public static List<RelayAccessPoint> selectBig(
      RandomGenerator rng, List<PoolRelays> pools, int count) {
    return pickPeers(rng, accumulatedBig(pools), count, LedgerPeersKind.BIG);
  }

  /**
   * Draw {@code count} relays from a cumulative-stake map: for each pick, draw {@code x = r/2^64}
   * (for BIG, scaled by the 0.9 quota so it lands inside the truncated distribution), select the
   * pool via {@code ceilingEntry(x)} (probability ∝ stake), then a uniform relay within it. Picks
   * may repeat (the caller dedups); a miss (no ceiling — possible only at the very top edge) skips
   * that pick, as upstream does.
   */
  public static List<RelayAccessPoint> pickPeers(
      RandomGenerator rng,
      NavigableMap<Rational, PoolRelays> map,
      int count,
      LedgerPeersKind kind) {
    List<RelayAccessPoint> picked = new ArrayList<>(Math.max(0, count));
    if (map.isEmpty()) {
      return picked;
    }
    for (int i = 0; i < count; i++) {
      BigInteger r = new BigInteger(Long.toUnsignedString(rng.nextLong()));
      Rational x = new Rational(r, TWO_POW_64);
      if (kind == LedgerPeersKind.BIG) {
        x = x.multiply(BIG_LEDGER_PEER_QUOTA);
      }
      var entry = map.ceilingEntry(x);
      if (entry == null) {
        continue; // top-edge miss — skip this draw (matches the reference)
      }
      List<RelayAccessPoint> relays = entry.getValue().relays();
      picked.add(relays.get(rng.nextInt(relays.size())));
    }
    return picked;
  }
}
