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
package com.zw3rk.bean.sentry.enricher;

import com.zw3rk.bean.ledger.conway.ConwayTx;
import java.util.HexFormat;
import java.util.List;

/**
 * Computes a captured transaction's real Cardano txid centrally — the verification the edge defers
 * (§2/§9): the txid is {@code Blake2b-256} of the tx <em>body</em> (element 0 of the {@code [body,
 * witness_set, is_valid, aux]} array). A central recompute from the spooled raw bytes lets
 * analytics correlate the content-addressed object with its on-chain identity and flag any peer
 * that announced a mismatching id.
 *
 * <p>Decode-tolerant: an undecodable tx is recorded with {@code decoded=false}, never dropped.
 */
public final class TxEnricher {

  private TxEnricher() {}

  /** Compute the {@link TxIdentity} of {@code rawTx} (a standalone Conway tx CBOR). */
  public static TxIdentity enrich(String txCborSha256, byte[] rawTx) {
    try {
      List<byte[]> parts = ConwayTx.rawItems(rawTx); // [body, witnessSet, isValid, auxData]
      byte[] txId = ConwayTx.txId(parts.get(0));
      return new TxIdentity(txCborSha256, HexFormat.of().formatHex(txId), true);
    } catch (RuntimeException undecodable) {
      return new TxIdentity(txCborSha256, "", false);
    }
  }
}
