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

import com.zw3rk.bean.network.protocols.localchainsync.CertRbInline;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.EbTxStore;
import java.util.List;
import java.util.Optional;

/**
 * The certified-EB source of the N2C LocalChainSync server (rc-2026w44 CertRB inlining): the
 * announcement from the CertRB's parent header in the {@link ChainDb}, the transactions from the
 * durable {@code eb-txs} store ({@link EbTxStore}), keyed by (announce slot, EB hash) as every
 * closure lookup is.
 *
 * <p>Upstream reads the LeiosDB ({@code resolveLeiosClosure}); bean's equivalent is the sidecar,
 * which every fetched, repaired and self-forged closure is persisted to at its populate point. A
 * read-only lookup: unlike the fold's resolver it marks nothing certified and writes nothing.
 * {@link EbTxStore#get} runs on the store's own threads and the caller waits uninterruptibly; a
 * storage failure propagates (node-wide, WS81).
 */
final class N2cCertRbClosures {

  private N2cCertRbClosures() {}

  /** {@link CertRbInline.ClosureSource#NONE} when there is no chain store or no EB store. */
  static CertRbInline.ClosureSource of(ChainDb chainDb, EbTxStore ebTxStore) {
    if (chainDb == null || ebTxStore == null) {
      return CertRbInline.ClosureSource.NONE;
    }
    java.util.function.Function<byte[], Optional<EbFoldingBlockSink.Announced>> announcement =
        FoldSinkStage.parentAnnouncement(chainDb);
    return new CertRbInline.ClosureSource() {
      @Override
      public Optional<CertRbInline.Announcement> announcementOf(byte[] blockHash) {
        return announcement
            .apply(blockHash)
            .map(a -> new CertRbInline.Announcement(a.announceSlot(), a.ebHash()));
      }

      @Override
      public Optional<List<byte[]>> closure(long slot, byte[] ebHash) {
        return ebTxStore.get(slot, ebHash);
      }
    };
  }
}
