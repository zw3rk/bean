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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2WireSizes;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The light relay's inbound-tx conduit (the M58 light-relay tx half): a bounded, <b>non-validating
 * </b>, de-duplicated FIFO that is both the {@link TxConsumer} a public peer submits to (via the
 * relay's TxSubmission2 responder) and the {@link TxProvider} the relay pushes up to its single
 * upstream (bean) over its TxSubmission2 initiator. bean validates and admits — the relay is a pure
 * conduit (design §3.2/§5), adding no trust root.
 *
 * <p>It computes a tx's id with a minimal CBOR walk ({@code Blake2b256(transaction_body)}); a tx
 * whose envelope does not even decode to {@code [body, …]} is dropped rather than forwarded. The
 * buffer is bounded (a DoS guard for an open public listener); when full the oldest unsent tx is
 * evicted (bean is the authority — a dropped forward is at worst a re-submit). The provider's index
 * is into a current snapshot, so a drain can skip an entry — acceptable for diffusion (bean
 * de-duplicates), exactly as {@link MempoolTxProvider} documents.
 *
 * <p><b>Thread-safety:</b> the buffer state is guarded by {@code synchronized}; an add bumps a
 * monotone version and signals a <b>dedicated</b> {@link Condition} so {@link #awaitChange} is
 * event-driven (a submitted tx is offered upstream with no poll latency). #197 (wedge-birth RCA,
 * lode/reports/2026-07-18-197-wedge-birth-rca.md): the change wait deliberately does NOT use the
 * instance monitor's {@code Object.wait} — it is held open by the upstream TxSubmission2
 * initiator's {@code tx-diffuse} <em>virtual</em> thread in a 200 ms re-check loop (the exact shape
 * of the Mempool wedge birth), and a virtual thread's {@code Object.wait} pins its carrier whenever
 * the JEP 491 preempt-freeze fails, with no ForkJoinPool compensation. The wait parks on a {@code
 * ReentrantLock} {@link Condition} (LockSupport — the designed virtual-thread yield point) instead;
 * mirrors {@code Mempool.awaitChange} (commit {@code 6ca149ab4}). Lock order: instance monitor →
 * {@code changeLock} ({@link #bumpChangeVersion}); {@link #awaitChange} takes {@code changeLock}
 * only, so there is no inversion.
 */
public final class RelayTxForwarder implements TxConsumer, TxProvider {

  private static final HexFormat HEX = HexFormat.of();

  /** FAD-14: default heap budget for queued public tx bodies on a 256 MB relay. */
  public static final long DEFAULT_MAX_BUFFERED_BYTES = 8L * 1024L * 1024L;

  private final int maxBuffered;
  private final long maxBufferedBytes;
  private final Deque<Entry> queue = new ArrayDeque<>();
  private final Set<String> ids = new HashSet<>();
  private long bufferedBytes;

  // Volatile so changeVersion() is a lock-free capture read and awaitChange re-checks it off the
  // instance monitor; bumped only via bumpChangeVersion() (under changeLock). `closed` likewise.
  private volatile long version;
  private volatile boolean closed;

  private final ReentrantLock changeLock = new ReentrantLock();
  private final Condition changed = changeLock.newCondition();

  public RelayTxForwarder(int maxBuffered) {
    this(maxBuffered, DEFAULT_MAX_BUFFERED_BYTES);
  }

  public RelayTxForwarder(int maxBuffered, long maxBufferedBytes) {
    if (maxBuffered < 1) {
      throw new IllegalArgumentException("maxBuffered must be >= 1");
    }
    if (maxBufferedBytes < 1) {
      throw new IllegalArgumentException("maxBufferedBytes must be >= 1");
    }
    this.maxBuffered = maxBuffered;
    this.maxBufferedBytes = maxBufferedBytes;
  }

  // ---- TxConsumer (public peers submit into the buffer) ----------------------------------------

  @Override
  public synchronized boolean hasTx(byte[] txId) {
    return ids.contains(HEX.formatHex(txId));
  }

  @Override
  public void receive(byte[] tx) {
    if (tx.length > maxBufferedBytes) {
      return; // a single tx would exceed the relay's heap budget
    }
    byte[] txId;
    try {
      txId = txIdOf(tx);
    } catch (RuntimeException malformed) {
      return; // not even a decodable [body, …] envelope — drop it, don't forward garbage upstream
    }
    String key = HEX.formatHex(txId);
    synchronized (this) {
      if (ids.contains(key)) {
        return; // already buffered (the protocol's dedup, mirrored)
      }
      while (!queue.isEmpty()
          && (queue.size() >= maxBuffered || bufferedBytes + tx.length > maxBufferedBytes)) {
        evictOldest(); // DoS guard: shed oldest unsent txs until both budgets fit
      }
      if (queue.size() >= maxBuffered || bufferedBytes + tx.length > maxBufferedBytes) {
        return;
      }
      queue.addLast(new Entry(txId, TxSubmission2WireSizes.txWireSize(tx.length), tx));
      ids.add(key);
      bufferedBytes += tx.length;
      bumpChangeVersion(); // wake the upstream announce loop parked in awaitChange (#197)
    }
  }

  /**
   * Bump {@link #version} and release every {@link #awaitChange} waiter. Called while the caller
   * holds the instance monitor (lock order: monitor → {@code changeLock}, never reversed).
   */
  private void bumpChangeVersion() {
    changeLock.lock();
    try {
      version++; // volatile write under changeLock: waiters re-check under the same lock
      changed.signalAll();
    } finally {
      changeLock.unlock();
    }
  }

  private void evictOldest() {
    Entry evicted = queue.removeFirst();
    ids.remove(HEX.formatHex(evicted.txId()));
    bufferedBytes -= evicted.tx().length;
  }

  // ---- TxProvider (the relay pushes the buffer up to bean) -------------------------------------

  @Override
  public synchronized List<Entry> entriesFrom(int fromIndex, int max) {
    List<Entry> snapshot = new ArrayList<>(queue);
    List<Entry> out = new ArrayList<>();
    for (int i = fromIndex; i < snapshot.size() && out.size() < max; i++) {
      out.add(snapshot.get(i));
    }
    return out;
  }

  @Override
  public long changeVersion() {
    return version; // lock-free volatile capture read (#197)
  }

  /**
   * Block until {@link #changeVersion()} differs from {@code lastSeenVersion}, the forwarder
   * closes, or {@code timeout} elapses. #197: parks on the dedicated {@link #changed} condition —
   * never the instance monitor — because the caller is the upstream announce loop's virtual thread;
   * on interrupt the flag is restored and the method returns promptly.
   */
  @Override
  public void awaitChange(long lastSeenVersion, Duration timeout) {
    long deadline = System.nanoTime() + timeout.toNanos();
    changeLock.lock();
    try {
      while (version == lastSeenVersion && !closed) {
        long left = deadline - System.nanoTime();
        if (left <= 0) {
          return;
        }
        changed.awaitNanos(left); // spurious wakeups re-checked by the loop
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } finally {
      changeLock.unlock();
    }
  }

  /**
   * Wake a provider parked in {@link #awaitChange} so it doesn't sleep out its timeout on shutdown.
   */
  public void close() {
    changeLock.lock();
    try {
      closed = true; // volatile write under changeLock: waiters re-check under the same lock
      changed.signalAll();
    } finally {
      changeLock.unlock();
    }
  }

  /** The number of transactions currently buffered (for observability/tests). */
  public synchronized int buffered() {
    return queue.size();
  }

  /** The number of raw tx body bytes currently retained in the relay buffer. */
  public synchronized long bufferedBytes() {
    return bufferedBytes;
  }

  /**
   * txid = Blake2b256(transaction_body), the first element of a standalone {@code [body, …]} tx.
   */
  static byte[] txIdOf(byte[] standaloneTx) {
    CborReader reader = new CborReader(MemorySegment.ofArray(standaloneTx));
    reader.readArrayHeader(); // transaction = [body, witness_set, is_valid, auxiliary_data]
    byte[] body = reader.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    return Blake2b.hash256(body);
  }
}
