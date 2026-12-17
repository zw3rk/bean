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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.PqHeaderCodec;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import com.zw3rk.bean.node.forge.PendingParent;
import com.zw3rk.bean.node.forge.PendingParentFeed;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The follow paths' side of the pending-parent seam (plan item 3): a fetched block whose body was
 * hash-verified and which extends our tip is offered to {@link PendingParentFeed} BEFORE the ledger
 * and {@code addBlock} see it. Fire-and-forget: nothing here throws into the follow path, decodes a
 * transaction, or waits; adoption is untouched.
 */
final class PendingParentOffers {

  private PendingParentOffers() {}

  /**
   * Offer {@code header}'s verified block when it is exactly one above {@code chainDb}'s tip. Free
   * when nobody subscribed (shadow off).
   */
  static void offerFetched(ChainDb chainDb, BlockHeader header, BlockView view) {
    PendingParentFeed feed = PendingParentFeed.shared();
    if (!feed.attached()) {
      return; // shadow off: no work, no counters
    }
    SpeculativeShadow.Stats stats = ProducerWiring.SPECULATIVE_STATS;
    stats.inc("follow:fetched");
    if (!feed.hasSubscribers()) {
      stats.inc("follow:no-subscriber");
      return;
    }
    try {
      Optional<StoredBlock> tip = chainDb.tip();
      if (tip.isEmpty() || !Arrays.equals(tip.get().hash(), header.prevHash())) {
        stats.inc("follow:not-above-tip"); // a fork or a deeper run: not the pending block
        return;
      }
      stats.inc("follow:offered");
      feed.offer(
          new PendingParent(
              header.headerHash(),
              header.prevHash(),
              header.slot(),
              header.blockNo(),
              feed.epochOf(header.slot()),
              leiosCertified(header),
              feed.isOwnIssuer(header.issuerVkeyHash()),
              lazyTxs(view, decodeMajor(header))));
    } catch (RuntimeException e) {
      stats.inc("follow:error");
      // the seam must never disturb the follow path
    }
  }

  /** The header's leios_certified flag; unknown reads as certified (never speculate on it). */
  private static boolean leiosCertified(BlockHeader header) {
    if (!header.hasLeiosHeaderExtension()) {
      return false;
    }
    try {
      if (PqHeaderCodec.pqHeaders()) {
        return PqHeaderCodec.read(new CborReader(MemorySegment.ofArray(header.rawHeader())))
            .leiosCertified();
      }
      return PraosHeaderCodec.readForSummary(
              new CborReader(MemorySegment.ofArray(header.rawHeader())), header.eraIndex())
          .leiosCertified();
    } catch (RuntimeException e) {
      return true;
    }
  }

  /**
   * The protocol major to decode a block's transactions at: the header's ERA lowest major (ZD64).
   * Upstream decodes by the HFC telescope index, never by a header version field; for a Dijkstra
   * header the field is {@code BlockHeaderVersionInfo} ("any Word32"), so {@code
   * Math.toIntExact(header.protocolMajor())} can throw or name a major no rule set exists for. The
   * field is only the fallback for a header whose era the registry does not know, clamped to the
   * int range. Package-private for the regression.
   */
  static long decodeMajor(BlockHeader header) {
    return header
        .era()
        .map(e -> (long) e.protocolMajorLow())
        .orElseGet(() -> Math.max(0L, Math.min(header.protocolMajor(), Integer.MAX_VALUE)));
  }

  /** Decoded on the shadow worker, never on the follow thread. */
  private static Supplier<List<Mempool.Tx>> lazyTxs(BlockView view, long protocolMajor) {
    return () -> txsOf(ConwayShapedBody.of(view), protocolMajor);
  }

  /**
   * The block's transactions as mempool entries, decoded at the block's own protocol major (ZD64),
   * so a Dijkstra block's transactions get the Dijkstra decoder and its admission seam rather than
   * the Conway-era (major 9) rules. Package-private for the regression.
   */
  static List<Mempool.Tx> txsOf(ConwayBlockBody body, long protocolMajor) {
    int major = Math.toIntExact(protocolMajor);
    List<Mempool.Tx> out = new ArrayList<>(body.transactions().size());
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      if (bt.decodeFailure() != null) {
        throw bt.decodeFailure();
      }
      CborWriter w =
          new CborWriter()
              .writeArrayHeader(4)
              .writeEncoded(bt.bodyBytes())
              .writeEncoded(bt.witnessBytes())
              .writeBool(bt.valid());
      if (bt.auxBytes() == null) {
        w.writeNull();
      } else {
        w.writeEncoded(bt.auxBytes());
      }
      out.add(Mempool.Tx.decode(w.toByteArray(), major));
    }
    return out;
  }
}
