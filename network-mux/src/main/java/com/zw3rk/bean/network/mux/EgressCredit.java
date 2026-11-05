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
package com.zw3rk.bean.network.mux;

import java.net.InetAddress;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Credit buckets for the scheduled tiers below the local roots: ouroboros-network's {@code
 * PoolAllowances} ({@code ouroboros-network/lib/Ouroboros/Network/Diffusion/PoolAllowances.hs} at
 * {@code 2f1c154f}).
 *
 * <p>A bucket is refilled by the fresh bytes the chain announces ({@link EgressFresh}) and charged
 * by what a peer is served. It gates class, not rate: while its credit is positive the peer is
 * served at its tier; at zero it falls to the next class it qualifies for, rest at the last, and
 * nothing is charged there. A partner spends its own bucket at the partner tier; a big-ledger
 * pool's relays share the pool's bucket; a stranger spends its own at the stranger tier. A
 * stranger's own bucket is locked for {@link #DEFAULT_STRANGER_LOCK_NANOS} (887 s) of the
 * connection's life, then opens empty and fills at the fresh rate; a reconnection starts over.
 *
 * <p>The arithmetic is the pure core below, exact over a monotone fresh reading: κ = 3/2, capacity
 * {@code 2·κ·freshMax}. The mutable state (charged totals) is touched only under this object's
 * monitor; {@link EgressBudget} calls the rules under its own lock, so the monitor is uncontended.
 */
public final class EgressCredit {

  /** {@code esStrangerLock = 887} s (Configuration.hs:138). */
  public static final long DEFAULT_STRANGER_LOCK_NANOS = TimeUnit.SECONDS.toNanos(887);

  // ---------------------------------------------------------------------------------------------
  // Pure core (PoolAllowances.hs:61-101)
  // ---------------------------------------------------------------------------------------------

  /** κ · fresh with κ = 3/2, rounded down. */
  public static long kappa(long fresh) {
    return Math.floorDiv(3 * fresh, 2);
  }

  /** What a bucket holds at most: two fresh objects' worth of refill. */
  public static long capacity(long freshMax) {
    return 2 * kappa(freshMax);
  }

  /** The credit: κ·fresh less what was charged, within {@code [0, capacity]}. */
  public static long credit(long freshMax, long fresh, long charged) {
    return Math.max(0, Math.min(capacity(freshMax), kappa(fresh) - charged));
  }

  /**
   * Charge {@code n} while the credit is positive; the charged total is first lifted to at least
   * {@code κ·fresh − C}, which is what "the bucket holds at most C" means here. At zero credit
   * nothing is charged, so a peer at rest runs up no debt.
   */
  public static long charge(long freshMax, long fresh, long n, long charged) {
    if (credit(freshMax, fresh, charged) > 0) {
      return Math.max(charged, kappa(fresh) - capacity(freshMax)) + n;
    }
    return charged;
  }

  /** A full bucket at this reading. */
  public static long resetCharged(long freshMax, long fresh) {
    return kappa(fresh) - capacity(freshMax);
  }

  /** An empty bucket opening {@code lock} fresh bytes after this reading. */
  public static long lockedCharged(long fresh, long lock) {
    return kappa(fresh + lock);
  }

  // ---------------------------------------------------------------------------------------------
  // Buckets by pool
  // ---------------------------------------------------------------------------------------------

  /** The pools' buckets and the address index of one generation; replaced as a whole. */
  private record Pools(
      int generation, int indexGeneration, long[] charged, Map<InetAddress, int[]> index) {}

  private final LongSupplier fresh;
  private final LongSupplier freshMax;
  private final long strangerLockNanos;
  private volatile Pools pools = new Pools(0, 0, new long[0], Map.of());

  /**
   * @param fresh the monotone count of freshly announced bytes
   * @param freshMax the most fresh bytes one announcement can carry (block body + EB + closure)
   * @param strangerLockNanos how long a connection's own bucket stays locked
   */
  public EgressCredit(LongSupplier fresh, LongSupplier freshMax, long strangerLockNanos) {
    this.fresh = fresh;
    this.freshMax = freshMax;
    this.strangerLockNanos = strangerLockNanos;
  }

  /**
   * Install a new pool list: {@code n} pools, every bucket empty now, and the addresses mapping to
   * each position. Empty, so a change of the pool count hands out no credit (PoolAllowances.hs
   * {@code rebuild}).
   */
  public synchronized void rebuild(int n, Map<InetAddress, int[]> index) {
    long f = fresh.getAsLong();
    long[] charged = new long[n];
    java.util.Arrays.fill(charged, lockedCharged(f, 0));
    Pools p = pools;
    pools = new Pools(p.generation() + 1, p.indexGeneration() + 1, charged, Map.copyOf(index));
  }

  /** Swap the address index alone: the same pools, relays resolved anew; buckets untouched. */
  public synchronized void reindex(Map<InetAddress, int[]> index) {
    Pools p = pools;
    pools = new Pools(p.generation(), p.indexGeneration() + 1, p.charged(), Map.copyOf(index));
  }

  /** How many pools have buckets now. */
  public int poolCount() {
    return pools.charged().length;
  }

  /** Whether {@code addr} is a big-ledger pool's resolved relay now. */
  public boolean isPoolRelay(InetAddress addr) {
    return addr != null && pools.index().containsKey(addr);
  }

  /** A pool bucket's credit now (tests and diagnostics). */
  public synchronized long poolCredit(int pool) {
    long[] c = pools.charged();
    return pool < c.length ? credit(freshMax.getAsLong(), fresh.getAsLong(), c[pool]) : 0;
  }

  /** What the governor says about a peer, read as its connection queues. */
  public enum Standing {
    LOCAL_ROOT,
    PARTNER,
    OTHER
  }

  /** The standing of a connection at an instant. */
  @FunctionalInterface
  public interface StandingSource {
    Standing at(long nowNanos);
  }

  /**
   * PoolAllowances.hs {@code rankFor}: local roots first; a partner with credit in its own bucket
   * next, one without is the peer it would otherwise be; then a pool relay with credit in its
   * pool's buckets, a stranger with credit in its own, and at zero credit the rest. {@code pools}
   * is null for a peer of no pool.
   */
  public static EgressTier rankFor(Standing s, boolean own, Boolean pools) {
    if (s == Standing.LOCAL_ROOT) {
      return EgressTier.LOCAL_ROOT;
    }
    if (s == Standing.PARTNER && own) {
      return EgressTier.PARTNER;
    }
    if (pools != null) {
      return pools ? EgressTier.POOL : EgressTier.REST;
    }
    return own ? EgressTier.STRANGER : EgressTier.REST;
  }

  /**
   * A connection's rank rule and charge sink (PoolAllowances.hs {@code mkEgressRule}): its pools'
   * buckets, looked up again whenever the list or the index changed, and its own bucket, which
   * opens empty once the connection has outlived the stranger lock. The sink charges the bucket
   * that gave the tier the rule last answered: the own bucket at partner, the pools' at pool, the
   * own at stranger; at rest nothing. Bytes of {@code uncharged} protocols are never charged.
   *
   * @param key the peer's address as the index keys it (the IP; the port is ignored)
   * @param t0Nanos the connection's start
   */
  public EgressRule rule(
      InetAddress key, StandingSource standing, long t0Nanos, Set<Integer> uncharged) {
    return new Rule(key, standing, t0Nanos + strangerLockNanos, uncharged);
  }

  private final class Rule implements EgressRule {
    private final InetAddress key;
    private final StandingSource standing;
    private final long unlockAt;
    private final Set<Integer> uncharged;
    private boolean ownOpened;
    private long own;
    private boolean asPartner;
    private int cachedGeneration = -1;
    private int cachedIndexGeneration = -1;
    private int[] cachedPools = new int[0];
    private long[] cachedCharged = new long[0];

    Rule(InetAddress key, StandingSource standing, long unlockAt, Set<Integer> uncharged) {
      this.key = key;
      this.standing = standing;
      this.unlockAt = unlockAt;
      this.uncharged = uncharged;
    }

    /** The own bucket at {@code now}: closed until the lock has passed, then opened empty. */
    private boolean ownAt(long now, long f) {
      if (!ownOpened && now - unlockAt >= 0) {
        own = lockedCharged(f, 0);
        ownOpened = true;
      }
      return ownOpened;
    }

    /** This connection's pools' positions in the current generation. */
    private int[] pools() {
      Pools p = pools;
      if (p.generation() != cachedGeneration || p.indexGeneration() != cachedIndexGeneration) {
        int[] idx = key == null ? null : p.index().get(key);
        cachedPools = idx == null ? new int[0] : idx;
        cachedCharged = p.charged();
        cachedGeneration = p.generation();
        cachedIndexGeneration = p.indexGeneration();
      }
      return cachedPools;
    }

    @Override
    public EgressTier tierAt(long now) {
      Standing s = standing.at(now);
      EgressTier tier;
      synchronized (EgressCredit.this) {
        if (s == Standing.LOCAL_ROOT) {
          tier = EgressTier.LOCAL_ROOT;
        } else {
          long f = fresh.getAsLong();
          long max = freshMax.getAsLong();
          boolean ownCredit = ownAt(now, f) && credit(max, f, own) > 0;
          int[] ps = pools();
          Boolean poolCredit = null;
          if (ps.length > 0) {
            boolean any = false;
            for (int i : ps) {
              if (i < cachedCharged.length && credit(max, f, cachedCharged[i]) > 0) {
                any = true;
                break;
              }
            }
            poolCredit = any;
          }
          tier = rankFor(s, ownCredit, poolCredit);
        }
        asPartner = tier == EgressTier.PARTNER;
      }
      return tier;
    }

    @Override
    public void charge(long now, int protocolId, int bytes) {
      if (uncharged.contains(protocolId)) {
        return;
      }
      synchronized (EgressCredit.this) {
        long f = fresh.getAsLong();
        long max = freshMax.getAsLong();
        int[] ps = pools();
        if (asPartner || ps.length == 0) {
          if (ownAt(now, f)) {
            own = EgressCredit.charge(max, f, bytes, own);
          }
        } else {
          for (int i : ps) {
            if (i < cachedCharged.length) {
              cachedCharged[i] = EgressCredit.charge(max, f, bytes, cachedCharged[i]);
            }
          }
        }
      }
    }
  }

  /** Index helper: every address of each pool position, as {@link #rebuild} takes it. */
  public static Map<InetAddress, int[]> indexOf(List<List<InetAddress>> relaysByPool) {
    Map<InetAddress, List<Integer>> m = new java.util.HashMap<>();
    for (int i = 0; i < relaysByPool.size(); i++) {
      for (InetAddress a : relaysByPool.get(i)) {
        m.computeIfAbsent(a, k -> new java.util.ArrayList<>()).add(i);
      }
    }
    Map<InetAddress, int[]> out = new java.util.HashMap<>();
    m.forEach((a, l) -> out.put(a, l.stream().mapToInt(Integer::intValue).distinct().toArray()));
    return out;
  }
}
