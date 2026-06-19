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

/**
 * The decoded identity of one captured transaction: its real Cardano txid (Blake2b-256 of the tx
 * body), computed centrally from the raw bytes the edge spooled (§2/§9). {@code decoded=false}
 * marks a captured-but-undecodable (malformed/adversarial) tx — kept as a signal, never dropped.
 *
 * @param txCborSha256 content hash of the raw tx (the object-store key)
 * @param txId the Cardano transaction id (empty when undecodable)
 * @param decoded whether the tx parsed and an id was computed
 */
public record TxIdentity(String txCborSha256, String txId, boolean decoded) {

  /** One JSON object on a line for {@code tx_identity.jsonl}. */
  public String toJson() {
    return "{\"tx_cbor_sha256\":\""
        + txCborSha256
        + "\",\"tx_id\":\""
        + txId
        + "\",\"decoded\":"
        + decoded
        + "}";
  }
}
