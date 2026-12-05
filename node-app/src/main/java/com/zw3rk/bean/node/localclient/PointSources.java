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

import com.zw3rk.bean.consensus.utxo.SnapshotUtxoView;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.ChainReader;
import java.util.function.Supplier;

/**
 * HC21: what a {@link NodeQueryState} reads instead of the live state to answer at an acquired
 * past point ({@link NodeQueryState#atPoint}). Every source is pinned at that point and stays exact
 * while the node folds on, rolls back, or settles: the chain reader serves the point as the tip, the
 * protocol parameters are those in force at the point, the UTxO is a pin, the ledger gate reads a
 * ledger pin, and the governance values were captured at the point.
 *
 * @param reader the live chain reader with {@code tip()} answering the acquired point
 * @param protocolParameters the served protocol parameters at the point (CBOR)
 * @param utxo the UTxO pinned at the point
 * @param ledgerGate reads the ledger state at the point (under the ledger's writer monitor)
 * @param voteDelegation the vote delegations at the point
 * @param govState the proposals, votes and DRep activity at the point
 */
public record PointSources(
    ChainReader reader,
    byte[] protocolParameters,
    SnapshotUtxoView utxo,
    LedgerReadGate ledgerGate,
    Supplier<VoteDelegationState> voteDelegation,
    Supplier<GovState> govState) {}
