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
package com.zw3rk.bean.node.localclient;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Tip;
import java.util.Optional;

/**
 * A {@link NodeQueryState} backed by the node's followed chain: {@code query tip} reports the real
 * {@link ChainReader#tip() ChainDb tip} (slot / hash / blockNo), not genesis. Protocol parameters
 * still fall back to the dispatcher's deployed-Conway default (a snapshot-less node has no ledger
 * state to re-serve real pparams from — build txs with {@code build-raw}).
 *
 * <p>The UTxO, however, <em>is</em> served when an overlay is supplied: the from-genesis follow
 * path keeps a live off-heap {@link SnapshotUtxoView} overlay ({@link SnapshotUtxoLsm}) current as
 * it applies blocks, but the snapshot-loaded {@link SnapshotNodeQueryState} is the only state that
 * was ever wired to read it — so on the snapshot-less (magic-164) path {@code query utxo} returned
 * {@code {}} regardless of overlay correctness. Pass the <em>same</em> live overlay instance the
 * follow loop writes to (no second instance) and {@code query utxo} stays current; pass {@code
 * null} (or use the 1-arg ctor) to serve the empty default, as a fresh unsynced node does.
 */
public final class ChainNodeQueryState implements NodeQueryState {

  private final ChainReader reader;
  private final SnapshotUtxoView utxo; // null when no UTxO overlay was supplied (fresh node)

  /** Tip from the chain, no UTxO overlay — {@code query utxo} serves the empty default. */
  public ChainNodeQueryState(ChainReader reader) {
    this(reader, null);
  }

  /**
   * @param reader the followed chain (for the tip)
   * @param utxo the node's live UTxO overlay (the <em>same</em> instance the follow loop applies
   *     blocks into, so {@code query utxo} stays current), or {@code null} to serve none
   */
  public ChainNodeQueryState(ChainReader reader, SnapshotUtxoView utxo) {
    this.reader = reader;
    this.utxo = utxo;
  }

  @Override
  public Optional<Tip> tip() {
    Tip tip = reader.tip();
    return tip.point().isOrigin() ? Optional.empty() : Optional.of(tip);
  }

  @Override
  public byte[] utxoByTxInCbor(byte[] txInSetCbor) {
    return utxo != null ? utxo.byTxIn(txInSetCbor) : null;
  }

  @Override
  public byte[] utxoByAddressCbor(byte[] addressSetCbor) {
    return utxo != null ? utxo.byAddress(addressSetCbor) : null;
  }
}
