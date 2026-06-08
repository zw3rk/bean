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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;

/**
 * Answers LocalStateQuery queries for the N2C node. Decodes the top-level {@code Query} envelope
 * (ouroboros-consensus {@code Ledger/Query.hs}): {@code [0, blockQuery]} BlockQuery, {@code [1]}
 * GetSystemStart, {@code [2]} GetChainBlockNo, {@code [3]} GetChainPoint — then produces the result.
 *
 * <p>Staged (M4.3): the node-level queries a fresh node serves from genesis + chain tip first
 * ({@code cardano-cli query tip}), then the HardFork/Conway block queries (era, pparams, UTxO) for
 * {@code query protocol-parameters}/{@code utxo}. Until a branch is implemented it logs the query
 * bytes and throws, which the server turns into a clean per-connection error.
 */
public final class LocalStateQueryDispatcher implements LocalStateQueryHandler {

  private final long networkMagic;

  public LocalStateQueryDispatcher(long networkMagic) {
    this.networkMagic = networkMagic;
  }

  @Override
  public byte[] answer(byte[] queryCbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(queryCbor));
    r.readArrayHeader();
    long tag = r.readUInt();
    String which =
        switch ((int) tag) {
          case 0 -> "BlockQuery";
          case 1 -> "GetSystemStart";
          case 2 -> "GetChainBlockNo";
          case 3 -> "GetChainPoint";
          default -> "tag " + tag;
        };
    System.err.printf("  ? LSQ %s = %s%n", which, HexFormat.of().formatHex(queryCbor));
    throw new UnsupportedOperationException(
        "LocalStateQuery " + which + " not yet implemented (magic " + networkMagic + ")");
  }
}
