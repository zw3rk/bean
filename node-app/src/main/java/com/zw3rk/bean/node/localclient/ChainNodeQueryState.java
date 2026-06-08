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
 * and the UTxO still fall back to the defaults until a ledger snapshot is loaded — wiring those
 * (from {@code SnapshotLoader} + a {@code LedgerDb} kept current by validating applied blocks) is
 * the next increment toward {@code cardano-cli transaction build} resolving inputs against us.
 */
public final class ChainNodeQueryState implements NodeQueryState {

  private final ChainReader reader;

  public ChainNodeQueryState(ChainReader reader) {
    this.reader = reader;
  }

  @Override
  public Optional<Tip> tip() {
    Tip tip = reader.tip();
    return tip.point().isOrigin() ? Optional.empty() : Optional.of(tip);
  }
}
