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

/** A {@link UtxoPin} over a {@link SnapshotUtxoLsm}: the held handle over the settled store. */
final class SettledUtxoPin implements UtxoPin {

  private final SnapshotUtxoLsm owner;
  private final LedgerPoint point;
  private final LedgerHandle handle;
  private volatile boolean closed;

  SettledUtxoPin(SnapshotUtxoLsm owner, LedgerPoint point, LedgerHandle handle) {
    this.owner = owner;
    this.point = point;
    this.handle = handle;
  }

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
    return 0;
  }

  @Override
  public long logBytes() {
    return 0;
  }

  @Override
  public void close() {
    closed = true;
  }

  UtxoLookup exact(UtxoKey key) {
    return handle.lookup(key);
  }

  Map<UtxoKey, UtxoLookup> scanNet() {
    return handle.volatileNet();
  }

  /** The volatile layers the pin's handle still holds (its retained memory, in blocks). */
  int retainedLayers() {
    return handle.depth();
  }

  long logVersion() {
    return 0;
  }

  void checkUsable() {
    if (closed) {
      throw new IllegalStateException("UTxO pin at " + point + " is closed");
    }
  }
}
