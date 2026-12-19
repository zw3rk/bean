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

import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.crypto.BlsVote;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Signs this bean's own Leios votes for an announcing RB BEFORE its vote window opens, and wakes
 * the caster at the window's first instant.
 *
 * <p><b>Why.</b> Measured on magic-164 (2026-12-09, darwin-2, one representative EB, slot start
 * 04:00:15.000): announcement noticed +15 ms, closure (1047 txs) held and verified +476 ms, and
 * then nothing until the vote pulse woke 5 ms past the window boundary and signed the 20 seats one
 * after another under the committee read lock — casts at +3005 … +3036 ms, and the batch left
 * only after the last signature. Over 160 EBs the first cast was at +3010 ms p50 (+3046 p90).
 * Other pools' votes reach darwin-2 from +3002 ms, and upstream (ouroboros-consensus a65b396b)
 * builds each certificate once, from votes in arrival order, so those milliseconds decide whether
 * our votes count. A vote's BLS signature covers the announcing RB hash only ({@link
 * LeiosVoteTally#signableMessage}): it does not depend on the seat index or on the instant of
 * casting, so it can be computed the moment the closure is held, ~2.5 s before it may be sent.
 *
 * <p><b>What it does not do.</b> It never decides whether a vote is cast, and it never publishes
 * anything. The caster re-runs every eligibility check at the window and only then uses these
 * signatures in place of signing inline; BLS signing is deterministic, so a pre-signed vote is
 * byte-identical to the one the inline path would have produced.
 *
 * <p>Threads: signing fans out over a small daemon pool (CPU-bound, at most {@link
 * #MAX_SIGN_THREADS} and never more than the available cores, so the producer host's other JVMs
 * keep their cores); the wake runs on one daemon platform thread, so the timer does not queue
 * behind virtual-thread scheduling. Idle threads exit; {@link #close} stops both for good.
 */
final class LeiosVotePresigner implements AutoCloseable {

  /** {@code -Dbean.leios.vote.presign=false} restores sign-at-the-window exactly. */
  static final String PROPERTY = "bean.leios.vote.presign";

  /** Read once by each producer service at construction. */
  static boolean enabledByProperty() {
    return Boolean.parseBoolean(System.getProperty(PROPERTY, "true"));
  }

  /** At most this many signing threads, so one producer never takes every core of the host. */
  static final int MAX_SIGN_THREADS = 4;

  /** One own seat to sign for: the pool (hex) and the voting secret the committee gives it. */
  record Seat(String poolHex, BigInteger secret) {}

  /**
   * Every own seat's signature for one announcing RB, made under committee {@code generation}
   * over {@code message}. {@code signMillis} is the wall time from the first to the last signature.
   */
  record Signed(
      byte[] rbHash,
      long generation,
      byte[] message,
      Map<String, Map.Entry<BigInteger, byte[]>> byPool,
      long signMillis) {

    /**
     * The pre-computed signature for {@code poolHex}, or {@code null} when that pool was not
     * pre-signed or its secret is no longer {@code secret} (a rotated key signs inline).
     */
    byte[] signatureFor(String poolHex, BigInteger secret) {
      Map.Entry<BigInteger, byte[]> e = byPool.get(poolHex);
      return e == null || !e.getKey().equals(secret) ? null : e.getValue();
    }

    /**
     * Whether these signatures may stand in for inline ones now: the committee generation is the
     * one in force, and the message the inline path would sign is the one signed here.
     */
    boolean usableFor(long currentGeneration, byte[] currentMessage) {
      return generation == currentGeneration && Arrays.equals(message, currentMessage);
    }
  }

  private final Executor signer;
  private final ScheduledExecutorService waker;
  private volatile boolean closed;

  /** Production: a bounded daemon signing pool and one daemon wake thread. */
  LeiosVotePresigner() {
    this(defaultSigner(), defaultWaker());
  }

  /** Test seam: {@code signer} may be {@code Runnable::run}; {@code waker} may record schedules. */
  LeiosVotePresigner(Executor signer, ScheduledExecutorService waker) {
    this.signer = java.util.Objects.requireNonNull(signer, "signer");
    this.waker = java.util.Objects.requireNonNull(waker, "waker");
  }

  private static Executor defaultSigner() {
    int cores = Runtime.getRuntime().availableProcessors();
    int threads = Math.max(1, Math.min(MAX_SIGN_THREADS, cores));
    ThreadPoolExecutor pool =
        new ThreadPoolExecutor(
            threads,
            threads,
            30,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(),
            Thread.ofPlatform().daemon().name("leios-vote-presign-", 0).factory());
    pool.allowCoreThreadTimeOut(true);
    return pool;
  }

  private static ScheduledExecutorService defaultWaker() {
    ScheduledThreadPoolExecutor wake =
        new ScheduledThreadPoolExecutor(
            1,
            Thread.ofPlatform()
                .daemon()
                .name("leios-vote-wake")
                .uncaughtExceptionHandler(com.zw3rk.bean.network.mux.NodeFatal.HANDLER)
                .factory());
    wake.setRemoveOnCancelPolicy(true);
    wake.setKeepAliveTime(30, TimeUnit.SECONDS);
    wake.allowCoreThreadTimeOut(true);
    return wake;
  }

  /**
   * Sign {@code rbHash} for every seat, each seat a task on the signing pool, and complete with
   * all of them. Completes exceptionally if any signature fails (then nothing is pre-signed and
   * the window signs inline, as without pre-signing); {@code null} after {@link #close}.
   */
  CompletableFuture<Signed> sign(byte[] rbHash, long generation, List<Seat> seats) {
    if (closed) {
      return null;
    }
    byte[] message = LeiosVoteTally.signableMessage(rbHash);
    long start = System.currentTimeMillis();
    try {
      @SuppressWarnings("unchecked")
      CompletableFuture<byte[]>[] parts = new CompletableFuture[seats.size()];
      for (int i = 0; i < parts.length; i++) {
        BigInteger secret = seats.get(i).secret();
        parts[i] =
            CompletableFuture.supplyAsync(() -> BlsVote.signDemoVote(secret, message), signer);
      }
      return CompletableFuture.allOf(parts)
          .thenApply(
              done -> {
                Map<String, Map.Entry<BigInteger, byte[]>> byPool = new HashMap<>();
                for (int i = 0; i < parts.length; i++) {
                  Seat seat = seats.get(i);
                  byPool.put(seat.poolHex(), Map.entry(seat.secret(), parts[i].join()));
                }
                return new Signed(
                    rbHash.clone(),
                    generation,
                    message,
                    Map.copyOf(byPool),
                    System.currentTimeMillis() - start);
              });
    } catch (RejectedExecutionException shutDown) {
      return null; // closed under us: the window signs inline
    }
  }

  /**
   * Run {@code task} once, {@code delayMillis} from now, on the wake thread. Returns whether it was
   * scheduled; never after {@link #close}.
   */
  boolean wakeIn(long delayMillis, Runnable task) {
    if (closed) {
      return false;
    }
    try {
      waker.schedule(task, Math.max(0L, delayMillis), TimeUnit.MILLISECONDS);
      return true;
    } catch (RejectedExecutionException shutDown) {
      return false;
    }
  }

  /** Stop both pools; pending wakes are dropped (the producer is stopping: no vote follows). */
  @Override
  public void close() {
    closed = true;
    waker.shutdownNow();
    if (signer instanceof java.util.concurrent.ExecutorService pool) {
      pool.shutdownNow();
    }
  }
}
