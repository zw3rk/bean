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
package com.zw3rk.bean.index.leios;

import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import java.util.List;
import java.util.Objects;

/**
 * Adapter from the live Leios <b>demo wire</b> ({@link DemoLeiosNotify} / {@link DemoLeiosFetch},
 * mux 18/19 of ch1bo's testnet prototype) into bean-index's normalized {@link LeiosIndex} storage
 * records (forward-graft #164). This is the demo-wire sibling of {@link LeiosWireAdapter}: the CIP
 * adapter maps the standardized {@code network-protocols} Leios types, this one maps the demo types
 * a {@link com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore} accumulates while
 * following the testnet.
 *
 * <p>Pure static mappers — no I/O, no mutable state. The runtime that drains a relay store into an
 * index lives in {@link DemoLeiosIndexFollower}.
 */
public final class DemoLeiosIndexBridge {

  private DemoLeiosIndexBridge() {}

  /**
   * Map a demo EB body plus the {@link DemoPoint} the relay addressed it by into the normalized
   * {@link LeiosEb} record. The demo point supplies both the observed slot and the EB hash (the
   * testnet's {@code Blake2b256(eb-map bytes)}); the EB body supplies the reference count, total
   * referenced tx bytes, and the verbatim {@code ebBytes} kept as {@code rawBytes} for
   * traceability.
   */
  public static LeiosEb toEb(DemoPoint point, DemoLeiosFetch.Block eb) {
    Objects.requireNonNull(point, "point");
    Objects.requireNonNull(eb, "eb");
    return new LeiosEb(
        point.ebHash(),
        point.slot(),
        point.slot(),
        eb.references().size(),
        eb.totalTxBytes(),
        eb.ebBytes());
  }

  /**
   * The EB's referenced transaction hashes in reference order, keyed by the demo point's EB hash.
   */
  public static LeiosEbTxRefs toTxRefs(DemoPoint point, DemoLeiosFetch.Block eb) {
    Objects.requireNonNull(point, "point");
    Objects.requireNonNull(eb, "eb");
    List<byte[]> txHashes = eb.references().stream().map(DemoLeiosFetch.TxRef::txHash).toList();
    return new LeiosEbTxRefs(point.ebHash(), txHashes);
  }

  /**
   * Map a demo committee vote into the normalized {@link LeiosVote}. The demo wire's {@code word16}
   * voter id is expanded to the index's opaque voter key via {@link LeiosWireAdapter#voterKey}; the
   * verbatim single-vote CBOR ({@link DemoLeiosNotify.Vote#encode()}) is kept as {@code rawBytes}.
   *
   * <p>Musashi respin: the wire vote binds the <b>announcing RB header hash</b> and carries no
   * slot/EB hash — the RB hash fills the index's hash column and the slot column is {@code 0}
   * (unknown at observation; the announcing RB's slot is resolvable by joining on the RB index).
   */
  public static LeiosVote toVote(DemoLeiosNotify.Vote v) {
    Objects.requireNonNull(v, "vote");
    return new LeiosVote(
        v.rbHash(), LeiosWireAdapter.voterKey(v.voterId()), 0L, v.signature(), v.encode());
  }

  /** Index a demo EB body: its normalized record plus its ordered tx-hash references. */
  public static void index(LeiosIndex idx, DemoPoint p, DemoLeiosFetch.Block eb) {
    Objects.requireNonNull(idx, "idx");
    idx.putEb(toEb(p, eb));
    idx.putEbTxs(toTxRefs(p, eb));
  }

  /** Index a batch of demo committee votes (deduped by {@code (ebHash, voter)} in the backend). */
  public static void indexVotes(LeiosIndex idx, List<DemoLeiosNotify.Vote> votes) {
    Objects.requireNonNull(idx, "idx");
    Objects.requireNonNull(votes, "votes");
    idx.putVotes(votes.stream().map(DemoLeiosIndexBridge::toVote).toList());
  }
}
