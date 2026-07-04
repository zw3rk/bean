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
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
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
 * <p><b>Thread-safety:</b> every method is {@code synchronized}; an add bumps a monotone version
 * and {@code notifyAll()} so {@link #awaitChange} is event-driven (a submitted tx is offered
 * upstream with no poll latency).
 */
public final class RelayTxForwarder implements TxConsumer, TxProvider {

  private static final HexFormat HEX = HexFormat.of();

  private final int maxBuffered;
  private final Deque<Entry> queue = new ArrayDeque<>();
  private final Set<String> ids = new HashSet<>();
  private long version;
  private boolean closed;

  public RelayTxForwarder(int maxBuffered) {
    if (maxBuffered < 1) {
      throw new IllegalArgumentException("maxBuffered must be >= 1");
    }
    this.maxBuffered = maxBuffered;
  }

  // ---- TxConsumer (public peers submit into the buffer) ----------------------------------------

  @Override
  public synchronized boolean hasTx(byte[] txId) {
    return ids.contains(HEX.formatHex(txId));
  }

  @Override
  public void receive(byte[] tx) {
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
      if (queue.size() >= maxBuffered) {
        Entry evicted = queue.removeFirst(); // DoS guard: shed the oldest unsent tx
        ids.remove(HEX.formatHex(evicted.txId()));
      }
      queue.addLast(new Entry(txId, TxSubmission2.txWireSize(tx.length), tx));
      ids.add(key);
      version++;
      notifyAll();
    }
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
  public synchronized long changeVersion() {
    return version;
  }

  @Override
  public synchronized void awaitChange(long lastSeenVersion, Duration timeout) {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (version == lastSeenVersion && !closed) {
      long left = deadline - System.nanoTime();
      if (left <= 0) {
        return;
      }
      try {
        wait(Math.max(1, left / 1_000_000L), (int) (left % 1_000_000L));
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  /**
   * Wake a provider parked in {@link #awaitChange} so it doesn't sleep out its timeout on shutdown.
   */
  public synchronized void close() {
    closed = true;
    notifyAll();
  }

  /** The number of transactions currently buffered (for observability/tests). */
  public synchronized int buffered() {
    return queue.size();
  }

  /**
   * txid = Blake2b256(transaction_body), the first element of a standalone {@code [body, …]} tx.
   */
  static byte[] txIdOf(byte[] standaloneTx) {
    CborReader reader = new CborReader(MemorySegment.ofArray(standaloneTx));
    reader.readArrayHeader(); // transaction = [body, witness_set, is_valid, auxiliary_data]
    byte[] body = reader.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    return ConwayTx.txId(body);
  }
}
