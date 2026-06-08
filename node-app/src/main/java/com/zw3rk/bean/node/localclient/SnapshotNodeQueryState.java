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

import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Tip;
import java.util.Optional;

/**
 * A {@link NodeQueryState} backed by a loaded Conway snapshot (and the followed chain): {@code
 * query protocol-parameters} returns the snapshot's <b>real</b> protocol parameters (re-served
 * verbatim from {@link SnapshotLoader#rawProtocolParams}, so a {@code cardano-cli} reads the
 * network's true deposits / min-pool-cost / fees), and {@code query tip} the real {@link
 * ChainReader#tip() chain tip}.
 *
 * <p>The UTxO is still empty: a live {@code query utxo} (for {@code transaction build}) needs the
 * snapshot's UTxO <em>kept current</em> by applying validated blocks (a {@code LedgerDb}) and the
 * full TxOut bytes preserved — the next increment. So this makes deposits/fees query-able against
 * bean while the funded-UTxO path is built.
 */
public final class SnapshotNodeQueryState implements NodeQueryState {

  private final byte[] rawPParams;
  private final ChainReader reader;

  public SnapshotNodeQueryState(byte[] snapshotState, ChainReader reader) {
    this.rawPParams = SnapshotLoader.rawProtocolParams(snapshotState);
    this.reader = reader;
  }

  @Override
  public Optional<Tip> tip() {
    Tip tip = reader.tip();
    return tip.point().isOrigin() ? Optional.empty() : Optional.of(tip);
  }

  @Override
  public byte[] protocolParametersCbor() {
    return rawPParams;
  }
}
