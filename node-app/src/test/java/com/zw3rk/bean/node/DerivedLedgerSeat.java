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

package com.zw3rk.bean.node;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.util.HashMap;
import java.util.Map;

/**
 * Test fixture for a multi-peer branch gate that judges a forward extension of a chain whose own
 * blocks are placeholders. Since Audit Wave B3 (S6-3) an ENFORCE gate judges a forward chunk only
 * when a derived ledger is wired and has applied exactly the chunk's parent ({@link
 * AnchoredBranchLedger#liveStateAt}); without one the chunk is held as unjudgeable. The fixtures
 * that characterise the judgement itself (the rules a branch breaks, not where the derived ledger
 * stands) wire one with this class: a UTxO sink that has applied a single empty block at the
 * parent's point. The judged UTxO still comes from the validator's own live view.
 */
final class DerivedLedgerSeat {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);

  private DerivedLedgerSeat() {}

  /** An {@link AnchoredBranchLedger} whose UTxO sink has applied exactly {@code parent}. */
  static AnchoredBranchLedger appliedAt(BlockValidator validator, LedgerPoint parent) {
    MultiForkUtxoSink sink =
        new MultiForkUtxoSink(
            new MultiForkUtxo(new EmptySettled(), "main"), "main", null, null, 8, 8);
    sink.applyBlock(parent, emptyConwayBlock(parent.slot()));
    return new AnchoredBranchLedger(sink, validator, null, null);
  }

  /** A Conway block with a valid header and no transactions. */
  private static byte[] emptyConwayBlock(long slot) {
    byte[] header = SyntheticConwayChain.header(0L, slot, new byte[0], 1, ISSUER, 0);
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(header)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0) // invalid_transactions
        .toByteArray();
  }

  /** A settled store that holds nothing: the sink is only asked where it has applied. */
  private static final class EmptySettled implements SettledStore {
    private final Map<UtxoKey, UtxoLookup> values = new HashMap<>();
    private long slot = Long.MIN_VALUE;

    @Override
    public UtxoLookup lookup(byte[] txId, long ix) {
      return values.getOrDefault(new UtxoKey(txId, ix), UtxoLookup.ABSENT);
    }

    @Override
    public void put(byte[] txId, long ix, byte[] value, long slot) {
      values.put(new UtxoKey(txId, ix), new UtxoLookup.Present(value));
    }

    @Override
    public void delete(byte[] txId, long ix, long slot) {
      values.put(new UtxoKey(txId, ix), UtxoLookup.TOMBSTONE);
    }

    @Override
    public UtxoRun flush(long slot) {
      this.slot = slot;
      return null;
    }

    @Override
    public long highestFlushedSlot() {
      return slot;
    }
  }
}
