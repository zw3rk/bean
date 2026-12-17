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
package com.zw3rk.bean.node.pq;

import com.zw3rk.bean.consensus.LeaderElection;
import com.zw3rk.bean.crypto.pq.LavVrf;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The PQ epoch leader schedule: LaV VRF proofs for every slot of an epoch computed in parallel,
 * with the proven leader slots cached in memory.
 *
 * <p>Leadership is the exact Praos rule over the 128-byte LaV output: prove over {@link
 * LeaderElection#vrfInput(long, byte[])}, then {@link LeaderElection#isLeader} on {@link
 * LeaderElection#leaderValue(byte[])} — the same {@code Blake2b-256("L"‖output)} threshold check
 * {@code PqHeaderValidator} applies. Only leader slots keep their proof; every computed slot's
 * verdict is cached under {@code (slot, epochNonce)} so a reload or a rollback within the epoch
 * re-queries the cache instead of re-proving (mirroring dingo {@code ledger/leader}).
 *
 * <p>Parallelism: one virtual thread per slot task on {@link
 * Executors#newVirtualThreadPerTaskExecutor()}, but the expensive LaV prove itself is bounded by
 * a semaphore of {@link #defaultParallelism()} permits (CPU cores), so a huge epoch sweep cannot
 * starve the host's forge/follow threads. The result is identical to the sequential sweep: each
 * slot's verdict depends only on its own proof.
 *
 * <p>Only constructed/used while {@link PqConfig#active(PqConfig)}; a classical network never
 * builds one.
 */
public final class PqLeaderSchedule {

  /** A proven leader slot: the raw LaV output and the proof object the header carries. */
  public record Proven(long slot, byte[] output, byte[] proofObject) {
    public Proven {
      output = output.clone();
      proofObject = proofObject.clone();
    }
  }

  private record SlotKey(String nonceHex, long slot) {}

  private final PqConfig config;
  private final byte[] lavSigningSeed;
  private final byte[] lavVkeyObject;
  private final ConcurrentHashMap<SlotKey, Optional<Proven>> cache = new ConcurrentHashMap<>();
  private final AtomicLong provesAttempted = new AtomicLong();

  public PqLeaderSchedule(PqConfig config, byte[] lavSigningSeed, byte[] lavVkeyObject) {
    if (!PqConfig.active(config)) {
      throw new IllegalArgumentException("a LaV leader schedule needs an enabled PqConfig");
    }
    if (lavSigningSeed.length != LavVrf.SEED_SIZE) {
      throw new IllegalArgumentException(
          "LaV signing seed must be " + LavVrf.SEED_SIZE + " bytes, got " + lavSigningSeed.length);
    }
    this.config = config;
    this.lavSigningSeed = lavSigningSeed.clone();
    this.lavVkeyObject = lavVkeyObject.clone();
  }

  /** The LaV verification key object headers carry. */
  public byte[] lavVkeyObject() {
    return lavVkeyObject.clone();
  }

  /** How many LaV proofs this schedule has actually computed (cache misses). */
  public long provesAttempted() {
    return provesAttempted.get();
  }

  /**
   * Bounded prove concurrency: {@code -Dcardano.bean.pq.scheduleThreads=N} clamped to the core
   * count, else the core count — never more, so the sweep cannot oversubscribe the box.
   */
  static int defaultParallelism() {
    int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
    String override = System.getProperty("cardano.bean.pq.scheduleThreads");
    if (override != null && !override.isBlank()) {
      try {
        return Math.max(1, Math.min(Integer.parseInt(override.trim()), cores));
      } catch (NumberFormatException ignored) {
        // fall through to the computed default
      }
    }
    return cores;
  }

  /**
   * Compute (or recall from cache) the leader verdict for every slot in {@code [fromSlot,
   * toSlot)} under {@code epochNonce}, {@code sigma} and {@code f}. Returns the leader slots'
   * proofs, slot-ascending. Already-computed slots are never re-proved.
   */
  public List<Proven> compute(
      long fromSlot, long toSlot, byte[] epochNonce, Ratio sigma, Ratio f) {
    if (toSlot <= fromSlot) {
      return List.of();
    }
    String nonceHex = HexFormat.of().formatHex(epochNonce);
    List<Long> missing = new ArrayList<>();
    for (long slot = fromSlot; slot < toSlot; slot++) {
      if (!cache.containsKey(new SlotKey(nonceHex, slot))) {
        missing.add(slot);
      }
    }
    if (!missing.isEmpty()) {
      proveMissing(missing, nonceHex, epochNonce, sigma, f);
    }
    List<Proven> leaders = new ArrayList<>();
    for (long slot = fromSlot; slot < toSlot; slot++) {
      cache.get(new SlotKey(nonceHex, slot)).ifPresent(leaders::add);
    }
    return List.copyOf(leaders);
  }

  private void proveMissing(
      List<Long> slots, String nonceHex, byte[] epochNonce, Ratio sigma, Ratio f) {
    Semaphore permits = new Semaphore(defaultParallelism());
    LavVrf.Params params = config.lavParams();
    try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<?>> futures = new ArrayList<>(slots.size());
      for (long slot : slots) {
        futures.add(
            exec.submit(
                () -> {
                  try {
                    permits.acquire();
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("LaV schedule sweep interrupted", e);
                  }
                  try {
                    SlotKey key = new SlotKey(nonceHex, slot);
                    // Another task (or a concurrent compute) may have beaten us to this slot.
                    if (cache.containsKey(key)) {
                      return null;
                    }
                    provesAttempted.incrementAndGet();
                    byte[] input = LeaderElection.vrfInput(slot, epochNonce);
                    LavVrf.ProveResult proved = params.prove(lavSigningSeed, input);
                    boolean leader =
                        LeaderElection.isLeader(
                            LeaderElection.leaderValue(proved.output()), sigma, f);
                    cache.put(
                        key,
                        leader
                            ? Optional.of(new Proven(slot, proved.output(), proved.proofObject()))
                            : Optional.empty());
                    return null;
                  } finally {
                    permits.release();
                  }
                }));
      }
      for (Future<?> fu : futures) {
        fu.get();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("LaV schedule sweep interrupted", e);
    } catch (java.util.concurrent.ExecutionException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException re) {
        throw re;
      }
      throw new IllegalStateException("LaV schedule sweep failed", cause);
    }
  }

  /** The cached proof for {@code slot} under {@code epochNonce}, when this pool leads it. */
  public Optional<Proven> proofFor(long slot, byte[] epochNonce) {
    return cache.getOrDefault(
        new SlotKey(HexFormat.of().formatHex(epochNonce), slot), Optional.empty());
  }

  /** Whether this pool leads {@code slot} per the cached/computed verdict. */
  public boolean leads(long slot, byte[] epochNonce) {
    return proofFor(slot, epochNonce).isPresent();
  }

  /**
   * Rollback within an epoch: proofs are a deterministic function of {@code (slot, epochNonce)},
   * so cached verdicts at or before {@code slot} stay valid and are kept; entries after it are
   * dropped so a divergent re-read recomputes them under the (possibly changed) nonce.
   */
  public void rollbackAfter(long slot) {
    cache.keySet().removeIf(k -> k.slot() > slot);
  }

  /** Drop every cached verdict (epoch rollover / key rotation). */
  public void clear() {
    cache.clear();
  }

  /** Snapshot of the cache size, for ops logging and tests. */
  public int cachedSlots() {
    return cache.size();
  }

  /** The leader proofs currently cached (any epoch nonce), slot-ascending. */
  public Map<Long, Proven> cachedProofs() {
    Map<Long, Proven> out = new java.util.TreeMap<>();
    for (Optional<Proven> v : cache.values()) {
      v.ifPresent(p -> out.put(p.slot(), p));
    }
    return out;
  }

  @Override
  public String toString() {
    return "PqLeaderSchedule[slots=" + cache.size() + ", proves=" + provesAttempted.get() + "]";
  }

}
