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
package com.zw3rk.bean.consensus.utxo;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * HC21: a {@link UtxoPin} over a {@link SnapshotUtxoLsm} — the pin's immutable {@link
 * LedgerHandle} plus its undo log ({@link UtxoPinRegistry} keeps both current).
 *
 * <p><b>Reads without a lock.</b> The fold thread puts a key's log entry before it writes the key
 * (both inside the fold, the entry under the registry lock, the write after it). The log is a
 * {@link ConcurrentHashMap}; the settled store's memtable is a {@code ConcurrentSkipListMap} and its
 * runs are published through an {@code AtomicReference}. So a reader that observed a fold's write to
 * a key also observes that key's log entry when it looks after the read. Hence:
 *
 * <ul>
 *   <li>a key ({@link #exact}): log, else handle (layers, then settled), then the log once more;
 *       if the second look finds an entry it wins. Each key's answer is the pin's, so a multi-key
 *       answer cannot tear: every key answers the same, fixed point;
 *   <li>a scan ({@link #scanNet}): the log version is read before the net is built and after the
 *       scan; if it moved, a fold logged new keys while the scan ran and the scan may have seen
 *       their writes, so the scan is re-run (see {@code SnapshotUtxoLsm#byAddressAt}).
 * </ul>
 *
 * <p>Invalidation ({@link #invalidate}) is set before the store is replaced, so a read that saw the
 * replaced store sees the flag in its {@link #checkUsable} after the read and throws.
 */
final class SettledUtxoPin implements UtxoPin {

  /** The log value of a key that is not live at the pin's point (absent or spent there). */
  static final byte[] NOT_LIVE = new byte[0];

  /**
   * Estimated heap of one log entry besides its value bytes: the {@link UtxoKey} (24 B) and its
   * 32-byte id array (48 B), the map node (32 B) and its table slot (8 B), the value array header
   * (16 B). A not-live entry shares {@link #NOT_LIVE}, so its value adds nothing.
   */
  static final long ENTRY_BYTES = 128;

  private enum State {
    OPEN,
    CLOSED,
    INVALIDATED
  }

  private final SnapshotUtxoLsm owner;
  private final UtxoPinRegistry registry;
  private final LedgerPoint point;

  /** The pin's handle; re-anchored by the registry after a fold, always an exact view with the log. */
  private volatile LedgerHandle handle;

  /** T: the slot above which settled writes are not the pin's. Written under the registry lock. */
  private volatile long threshold;

  /** First-touch priors: key → the live output bytes at the point, or {@link #NOT_LIVE}. */
  private final ConcurrentHashMap<UtxoKey, byte[]> log = new ConcurrentHashMap<>();

  /** Bumped (under the registry lock) after a fold's entries went in, before its writes. */
  private volatile long logVersion;

  private volatile long logBytes;
  private volatile State state = State.OPEN;
  private volatile String invalidatedBy;

  /**
   * Test seam: runs in {@link #exact} after the first log look missed and before the handle read —
   * the window a racing fold lands in. Null in production.
   */
  volatile Runnable afterLogMissHookForTest;

  SettledUtxoPin(
      SnapshotUtxoLsm owner, UtxoPinRegistry registry, LedgerPoint point, LedgerHandle handle) {
    this.owner = owner;
    this.registry = registry;
    this.point = point;
    this.handle = handle;
    this.threshold = point.slot();
  }

  // ------------------------------------------------------------------ UtxoPin

  @Override
  public LedgerPoint point() {
    return point;
  }

  @Override
  public byte[] byTxIn(byte[] txInSetCbor) {
    return owner.byTxInAt(this, txInSetCbor);
  }

  @Override
  public byte[] byAddress(byte[] addressSetCbor) {
    return byAddress(addressSetCbor, null);
  }

  @Override
  public byte[] byAddress(byte[] addressSetCbor, java.util.function.BooleanSupplier clientOpen) {
    return owner.byAddressAt(
        this, addressSetCbor, SnapshotUtxoLsm.defaultMaxUtxoQueryBytes(), clientOpen);
  }

  @Override
  public byte[] wholeCbor() {
    return owner.wholeCborAt(this, SnapshotUtxoLsm.defaultMaxUtxoQueryBytes());
  }

  @Override
  public long logEntries() {
    return log.size();
  }

  @Override
  public long logBytes() {
    return logBytes;
  }

  @Override
  public void close() {
    if (state == State.CLOSED) {
      return;
    }
    registry.close(this);
    state = State.CLOSED;
    release();
  }

  // ------------------------------------------------------------------ reads

  /** The pin's answer for {@code key}: {@link UtxoLookup.Present} or a tombstone (not live). */
  UtxoLookup exact(UtxoKey key) {
    byte[] logged = log.get(key);
    if (logged != null) {
      return asLookup(logged);
    }
    Runnable hook = afterLogMissHookForTest;
    if (hook != null) {
      hook.run();
    }
    UtxoLookup read = handle.lookup(key);
    logged = log.get(key); // a fold that wrote this key logged it first: re-check after the read
    return logged != null ? asLookup(logged) : read;
  }

  /**
   * The net effect over the settled store for a scan: the log, overlaid by the handle's layers (the
   * two agree on every key both hold — each is the pin's answer). HC21 F8.3: a view over the live
   * log, not a copy of it (a pin held for long logs every key the settles since overwrote); a key
   * the log gains while the scan runs is the pin's answer too, and the log version the scan checks
   * afterwards says whether one did.
   */
  Map<UtxoKey, UtxoLookup> scanNet() {
    return new ScanNet(log, handle.volatileNet());
  }

  /** {@link #scanNet}: the layers' net first, then the log's keys the layers do not hold. */
  private static final class ScanNet extends java.util.AbstractMap<UtxoKey, UtxoLookup> {
    private final ConcurrentHashMap<UtxoKey, byte[]> log;
    private final Map<UtxoKey, UtxoLookup> layers;

    ScanNet(ConcurrentHashMap<UtxoKey, byte[]> log, Map<UtxoKey, UtxoLookup> layers) {
      this.log = log;
      this.layers = layers;
    }

    @Override
    public UtxoLookup get(Object key) {
      UtxoLookup l = layers.get(key);
      if (l != null) {
        return l;
      }
      byte[] logged = log.get(key);
      return logged == null ? null : asLookup(logged);
    }

    @Override
    public boolean containsKey(Object key) {
      return layers.containsKey(key) || log.containsKey(key);
    }

    @Override
    public void forEach(java.util.function.BiConsumer<? super UtxoKey, ? super UtxoLookup> action) {
      layers.forEach(action);
      log.forEach(
          (k, v) -> {
            if (!layers.containsKey(k)) {
              action.accept(k, asLookup(v));
            }
          });
    }

    @Override
    public java.util.Set<Map.Entry<UtxoKey, UtxoLookup>> entrySet() {
      return new java.util.AbstractSet<>() {
        @Override
        public java.util.Iterator<Map.Entry<UtxoKey, UtxoLookup>> iterator() {
          java.util.Iterator<Map.Entry<UtxoKey, UtxoLookup>> first = layers.entrySet().iterator();
          java.util.Iterator<Map.Entry<UtxoKey, byte[]>> second = log.entrySet().iterator();
          return new java.util.Iterator<>() {
            private Map.Entry<UtxoKey, UtxoLookup> next = advance();

            private Map.Entry<UtxoKey, UtxoLookup> advance() {
              if (first.hasNext()) {
                return first.next();
              }
              while (second.hasNext()) {
                Map.Entry<UtxoKey, byte[]> e = second.next();
                if (!layers.containsKey(e.getKey())) {
                  return Map.entry(e.getKey(), asLookup(e.getValue()));
                }
              }
              return null;
            }

            @Override
            public boolean hasNext() {
              return next != null;
            }

            @Override
            public Map.Entry<UtxoKey, UtxoLookup> next() {
              if (next == null) {
                throw new java.util.NoSuchElementException();
              }
              Map.Entry<UtxoKey, UtxoLookup> e = next;
              next = advance();
              return e;
            }
          };
        }

        @Override
        public int size() {
          int n = layers.size();
          for (UtxoKey k : log.keySet()) {
            if (!layers.containsKey(k)) {
              n++;
            }
          }
          return n;
        }
      };
    }
  }

  /** The log version a scan brackets itself with. */
  long logVersion() {
    return logVersion;
  }

  /** Throws when the pin is closed or invalidated. Call before and after a read. */
  void checkUsable() {
    State s = state;
    if (s == State.INVALIDATED) {
      throw new UtxoPinInvalidatedException(
          "the UTxO pin at " + point + " was invalidated: " + invalidatedBy);
    }
    if (s == State.CLOSED) {
      throw new IllegalStateException("the UTxO pin at " + point + " is closed");
    }
  }

  private static UtxoLookup asLookup(byte[] logged) {
    return logged == NOT_LIVE ? UtxoLookup.TOMBSTONE : new UtxoLookup.Present(logged);
  }

  // ------------------------------------------------------------------ registry side

  /**
   * S3 (fold-l0): the pin's exact handle for {@code LedgerView.utxo()}. The registry re-anchors
   * this after every fold, so a view held across applies keeps answering its own point.
   */
  @Override
  public LedgerHandle handle() {
    checkUsable();
    return handle;
  }

  long threshold() {
    return threshold;
  }

  void lowerThreshold(long slot) {
    threshold = Math.min(threshold, slot);
  }

  boolean logged(UtxoKey key) {
    return log.containsKey(key);
  }

  /** Record {@code key}'s prior: the live output bytes, or {@code null} for not live. */
  void record(UtxoKey key, byte[] liveOutput) {
    byte[] value = liveOutput != null ? liveOutput : NOT_LIVE;
    log.put(key, value);
    logBytes += ENTRY_BYTES + value.length;
  }

  void logGrew() {
    logVersion++;
  }

  /** Drop the handle's layers at or below {@code slot} (they are settled, see the registry). */
  void reanchor(long slot) {
    LedgerHandle h = handle;
    LedgerHandle shed = h.dropSettledPrefix(slot);
    if (shed != h) {
      handle = shed;
    }
  }

  void invalidate(String why) {
    invalidatedBy = why;
    state = State.INVALIDATED; // before the store is replaced: a read that saw it sees this
    release();
  }

  /** The layers the handle still holds — what the pin retains besides its log. */
  int retainedLayers() {
    return handle.depth();
  }

  private void release() {
    log.clear();
    logBytes = 0;
    handle = handle.truncateTo(Long.MIN_VALUE); // the base handle: no layers retained
  }
}
