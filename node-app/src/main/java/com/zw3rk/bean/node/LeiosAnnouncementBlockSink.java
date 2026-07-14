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
import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Musashi respin — the <b>EB-announcement observation</b> seam: decorates the follow's {@link
 * BlockSink} so that every ADOPTED Dijkstra ranking block whose 12-field header carries a {@code
 * leios_announcement} registers its announcing-RB voting context with the {@link
 * LeiosProducerService} ({@code onRbAnnouncement(rbHash, rbSlot, announcedEbHash)}). Announcements
 * ride ChainSync headers on the respun net (there is no wire announcement message any more), so the
 * adoption path is where bean learns "RB X announced EB Y" — the binding a respin vote signs.
 *
 * <p>Purely an observer: every {@link BlockSink} operation passes straight through to the delegate
 * (the observation happens before the apply, and an observation failure is swallowed — a malformed
 * header must never wedge the follow). The producer service is resolved lazily via a supplier
 * (it is built after the sink composition in {@link FullNodeMain}); a {@code null} resolution is a
 * no-op, so the decorator is inert on a non-producing follower.
 */
public final class LeiosAnnouncementBlockSink implements BlockSink {

  private final BlockSink delegate;
  private final Supplier<LeiosProducerService> leios;

  public LeiosAnnouncementBlockSink(BlockSink delegate, Supplier<LeiosProducerService> leios) {
    this.delegate = delegate;
    this.leios = leios;
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    observeAnnouncement(point, rawBlock);
    delegate.applyBlock(point, rawBlock);
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
    observeAnnouncement(point, rawBlock);
    delegate.applyBlock(point, rawBlock, endorserBlockTxBodies);
  }

  @Override
  public void rollbackTo(LedgerPoint point) {
    delegate.rollbackTo(point);
  }

  @Override
  public Optional<LedgerPoint> appliedPoint() {
    return delegate.appliedPoint();
  }

  @Override
  public boolean realignTo(LedgerPoint resumePoint) {
    return delegate.realignTo(resumePoint);
  }

  /**
   * Decode the adopted block's header and, when it is a Dijkstra header carrying a {@code
   * leios_announcement}, register {@code (rbHash = point.hash(), rbSlot = point.slot(),
   * announcedEb)} with the producer service. Best-effort: any decode failure is swallowed (the
   * adopted block was already validated upstream; this observer must never disturb the fold).
   */
  private void observeAnnouncement(LedgerPoint point, byte[] rawBlock) {
    LeiosProducerService svc = leios.get();
    if (svc == null) {
      return; // not producing Leios — inert
    }
    try {
      BlockView view = BlockView.decode(rawBlock);
      if (!view.isDijkstra()) {
        return; // only Dijkstra headers can carry an announcement
      }
      PraosHeader header = PraosHeader.decode(view.headerCbor());
      Optional<byte[]> announcement = header.leiosAnnouncement();
      if (announcement.isEmpty()) {
        return; // a plain (non-announcing) RB
      }
      // leios_announcement = [announced_eb(hash32), announced_eb_size(uint32)].
      CborReader ann = new CborReader(MemorySegment.ofArray(announcement.get()));
      ann.readArrayHeader();
      byte[] announcedEb = ann.readByteString().toArray(ValueLayout.JAVA_BYTE);
      svc.onRbAnnouncement(point.hash(), point.slot(), announcedEb);
    } catch (RuntimeException ignored) {
      // best-effort observation — never wedge the follow on a header we could not parse
    }
  }
}
