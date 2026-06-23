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
 * network's true deposits / min-pool-cost / fees), {@code query tip} the real {@link
 * ChainReader#tip() chain tip}, and {@code query utxo} the snapshot's UTxO (via {@link
 * SnapshotUtxo}, scanning the {@code tables} file and re-encoding matches to Conway CBOR).
 *
 * <p>The UTxO is the snapshot's — at the snapshot's slot. Outputs created after the snapshot (a
 * faucet payment) appear only once the snapshot's UTxO is kept current by applying the blocks bean
 * follows (a validating LedgerDb) — the next increment. So {@code transaction build} works against
 * funds present at the snapshot; for newer funds, re-snapshot after funding or use {@code
 * build-raw}.
 */
public final class SnapshotNodeQueryState implements NodeQueryState {

  // The served protocol parameters. Volatile because the follow thread enacts updates (a protocol
  // version bump observed in a header, or a ratified ParameterChange) while N2C query threads read
  // them — the reference is replaced atomically, so a reader sees a complete old-or-new blob.
  private volatile byte[] rawPParams;
  private final ChainReader reader;
  private final SnapshotUtxoView utxo; // null when no UTxO table was supplied

  /** Without a UTxO — pparams + tip only (e.g. when only the {@code state} file is given). */
  public SnapshotNodeQueryState(byte[] snapshotState, ChainReader reader) {
    this(snapshotState, null, reader);
  }

  /**
   * @param snapshotState the snapshot {@code state} bytes (for protocol parameters)
   * @param utxo the node's live UTxO (snapshot + applied blocks) — either {@link SnapshotUtxo} or
   *     {@link SnapshotUtxoLsm}, the <em>same</em> instance the follow loop applies blocks into, so
   *     {@code query utxo} stays current; or {@code null} to serve none
   * @param reader the followed chain (for the tip)
   */
  public SnapshotNodeQueryState(byte[] snapshotState, SnapshotUtxoView utxo, ChainReader reader) {
    this.rawPParams = SnapshotLoader.rawProtocolParams(snapshotState);
    this.reader = reader;
    this.utxo = utxo;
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

  /**
   * Replace the served protocol parameters with the result of an enactment (e.g. {@link
   * com.zw3rk.bean.ledger.conway.Enact#applyHardFork} for an observed protocol-version bump,
   * or {@code applyParameterChange} for a ratified change). The new bytes must be the full Conway
   * {@code PParams} positional-array CBOR, as served. Called from the follow thread; the volatile
   * field makes it visible to query threads.
   */
  public void enact(byte[] newProtocolParams) {
    this.rawPParams = newProtocolParams.clone();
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
