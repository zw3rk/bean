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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The TxSubmission2 provider (initiator) source backed by the node's {@link Mempool}: announces and
 * serves our mempool's transactions to a peer in arrival order, so a transaction submitted to this
 * node (over N2C or N2N) diffuses to peers once admission is backed by full UTxO + pparams
 * validation. The mirror of {@link MempoolTxConsumer}; together they make the mempool the single hub
 * for both directions of N2N tx-submission.
 *
 * <p><b>Announce by txid, not by position.</b> The mempool snapshot RE-INDEXES whenever a tx drains
 * (lands in a block), so a positional cursor would skip a tx submitted <em>after</em> a drain: e.g.
 * announce txA (cursor→1), txA lands and the snapshot empties, then txB is submitted at index 0 —
 * but {@code entriesFrom(1,…)} on a 1-element snapshot returns nothing, so txB is never announced.
 * That is fatal for a tx that <b>originates here</b> (an N2C submission): it is never re-learned
 * from a block because it is never diffused in the first place — the exact bug that silently
 * dropped the 2nd of a run of pool-registration txs on the magic-164 testnet. So this provider
 * tracks the set of txids it has already announced and serves any snapshot entry not yet announced,
 * regardless of position. Instance state is per connection (a fresh provider per peer), so a
 * reconnect re-announces the whole mempool.
 */
public final class MempoolTxProvider implements TxProvider {

  private static final HexFormat HEX = HexFormat.of();

  private final Mempool mempool;
  private final boolean requireFullValidation;
  // Txids already announced to this peer (by this provider instance) — never re-announced, and
  // immune to snapshot re-indexing when the mempool drains. Iteration order = announce order.
  private final Set<String> announced = new LinkedHashSet<>();

  public MempoolTxProvider(Mempool mempool) {
    this(mempool, true);
  }

  /** Test/dev-only opt-in for relaxed mempools; production diffusion must use the default. */
  public static MempoolTxProvider unsafeAllowRelaxed(Mempool mempool) {
    return new MempoolTxProvider(mempool, false);
  }

  MempoolTxProvider(Mempool mempool, boolean requireFullValidation) {
    this.mempool = mempool;
    this.requireFullValidation = requireFullValidation;
  }

  @Override
  public List<Entry> entriesFrom(int fromIndex, int max) {
    if (requireFullValidation && !mempool.isFullValidationEnabled()) {
      return List.of();
    }
    // fromIndex (the consumer's positional cursor) is intentionally ignored — see the class doc: we
    // de-duplicate by txid so a drain cannot make us skip a freshly-submitted tx.
    List<Mempool.Tx> snapshot = mempool.snapshot();
    List<Entry> out = new ArrayList<>();
    for (Mempool.Tx tx : snapshot) {
      if (out.size() >= max) {
        break;
      }
      byte[] txId = tx.transaction().txId();
      String key = HEX.formatHex(txId);
      if (announced.contains(key)) {
        continue;
      }
      var cbor = tx.standaloneCbor();
      if (cbor.isPresent()) {
        announced.add(key);
        // Advertise the size the tx occupies ON THE WIRE, not the bare inner CBOR length: it is
        // served under the tag-24 CBOR-in-CBOR wrapper `#6.24(bstr .cbor tx)` in ReplyTxs, so a
        // peer
        // re-derives the same `txWireSize` (inner length + 2 + {1|2|3|5} wrapper bytes) from the tx
        // it decodes and compares it against this announced size. Announcing `cbor.length` under-
        // counts by 3–7 bytes (#127) — within the peer's 32-byte tolerance, but still wrong.
        out.add(new Entry(txId, TxSubmission2.txWireSize(cbor.get().length), cbor.get()));
      }
    }
    return out;
  }

  @Override
  public long changeVersion() {
    return mempool.changeVersion();
  }

  @Override
  public void awaitChange(long lastSeenVersion, java.time.Duration timeout) {
    mempool.awaitChange(lastSeenVersion, timeout);
  }
}
