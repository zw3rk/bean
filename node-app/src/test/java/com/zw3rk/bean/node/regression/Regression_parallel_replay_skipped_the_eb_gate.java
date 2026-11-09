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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The parallel boot replay must gate the certified-EB fold exactly as the serial one does.
 *
 * <p>{@code ParallelSettledReplay} feeds every block to {@link BlockSink#applyDecoded},
 * constructing each {@code PreDecodedBlock} with an <b>empty</b> endorser-tx list on the stated
 * assumption that "the disk replay never carries Endorser-Block txs — the boot chain is
 * already-settled ranking blocks". That assumption is false: a CertRB's EB txs are not in the block
 * body at all. They live in the {@code ebTxStore} sidecar keyed by (announce slot, EB hash), which
 * is precisely what {@link EbFoldingBlockSink}'s closure resolver and WP9 fetcher exist to reach.
 *
 * <p>Before the fix, {@code applyDecoded} fell through to {@link BlockSink}'s default, which calls
 * the three-argument {@code applyBlock} — whose contract in {@link EbFoldingBlockSink} is "already
 * resolved, pass straight to the delegate". So on the DEFAULT boot path ({@code
 * -Dcardano.bean.replay.parallel} defaults to true) two things were silently lost:
 *
 * <ul>
 *   <li>a certified EB's closure was never resolved, never seen by Gate B, and never folded — the
 *       CertRB applied body-only, without even the divergence banner the serial path emits;
 *   <li>an announcing RB was never registered in the announcer registry, so a later CertRB could
 *       not resolve its parent either.
 * </ul>
 *
 * <p>The serial {@code SettledSinkReplay} calls the two-argument {@code applyBlock} and therefore
 * does resolve, validate and fold. The two drivers thus disagreed on the resulting UTxO/σ, which
 * contradicts the parity the parallel driver is documented to preserve.
 */
final class Regression_parallel_replay_skipped_the_eb_gate {

  /** Records which {@link BlockSink} overload the decorator invoked, and with what. */
  private static final class Recording implements BlockSink {
    int calls2;
    int calls3;
    int decoded;
    List<byte[]> ebSeen;

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      calls2++;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
      calls3++;
      ebSeen = endorserBlockTxBodies;
    }

    /**
     * Counted on its own, not re-dispatched through {@link BlockSink}'s default to the 3-arg
     * overload: an announcing RB reaches the delegate pre-decoded with an EMPTY endorser list
     * (S7-R5-C1, 38f730205), which is a body-only apply, not a closure-carrying fold. A carrier
     * that does carry a closure still counts as one.
     */
    @Override
    public void applyDecoded(PreDecodedBlock pre) {
      decoded++;
      if (!pre.endorserBlockTxBodies().isEmpty()) {
        calls3++;
        ebSeen = pre.endorserBlockTxBodies();
      }
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.of(new LedgerPoint(42, new byte[32]));
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  /** The disk-replay carrier: pre-decoded, and — as ParallelSettledReplay builds it — EB-less. */
  private static PreDecodedBlock fromDisk(long slot, byte[] hash, byte[] raw) {
    return PreDecodedBlock.reDecode(new LedgerPoint(slot, hash), raw, List.of());
  }

  @Test
  void aCertRbReplayedInParallelStillFoldsItsCertifiedClosure() {
    Recording rec = new Recording();
    List<byte[]> closure = List.of(new byte[] {1, 2}, new byte[] {3});
    byte[] ebHash = filled(32, 0x0E);
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec, (slot, eb) -> slot == 100 ? Optional.of(closure) : Optional.empty());

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(ebHash, 1082),
            false,
            null,
            List.of());
    sink.applyDecoded(fromDisk(100, announcer.headerHash(), announcer.block()));

    SyntheticLeiosBlocks.Built cert =
        SyntheticLeiosBlocks.v2Block(
            2,
            110,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    sink.applyDecoded(fromDisk(110, cert.headerHash(), cert.block()));

    // Pre-fix this was calls3 == 2 with ebSeen == [] on both: the pass-through fired for every
    // block and the closure was never even looked up.
    assertEquals(1, rec.calls3, "the CertRB must fold via the 3-arg (closure-carrying) apply");
    assertNotNull(rec.ebSeen, "the CertRB's fold must carry a closure");
    assertSame(closure, rec.ebSeen, "and it must be THE certified EB's closure, not an empty list");
  }

  @Test
  void anAnnouncingRbReplayedInParallelIsStillRegistered() {
    Recording rec = new Recording();
    List<byte[]> closure = List.of(new byte[] {7});
    byte[] ebHash = filled(32, 0x0E);
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec, (slot, eb) -> slot == 100 ? Optional.of(closure) : Optional.empty());

    // The announcer arrives through the PARALLEL path; the CertRB then arrives through the SERIAL
    // one. The registry is the only thing linking them, so if applyDecoded skipped registration the
    // CertRB below could not resolve its parent and would fall back to a bannered body-only fold.
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(ebHash, 1082),
            false,
            null,
            List.of());
    sink.applyDecoded(fromDisk(100, announcer.headerHash(), announcer.block()));

    SyntheticLeiosBlocks.Built cert =
        SyntheticLeiosBlocks.v2Block(
            2,
            110,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    sink.applyBlock(new LedgerPoint(110, cert.headerHash()), cert.block());

    assertEquals(1, rec.calls3, "the parallel-replayed announcement must still be resolvable");
    assertSame(closure, rec.ebSeen, "so the serial CertRB folds the announced EB's closure");
  }

  @Test
  void aPlainBlockKeepsTheFastPreDecodedPath() {
    Recording rec = new Recording();
    EbFoldingBlockSink sink = new EbFoldingBlockSink(rec, EbFoldingBlockSink.ClosureResolver.NONE);

    SyntheticLeiosBlocks.Built plain =
        SyntheticLeiosBlocks.v2Block(1, 100, filled(32, 1), null, false, null, List.of());
    sink.applyDecoded(fromDisk(100, plain.headerHash(), plain.block()));

    // The gate must not cost the parallel replay its precompute on the overwhelming majority of
    // blocks: a non-Leios block goes straight through as a pre-decoded carrier.
    assertEquals(1, rec.decoded, "a plain block must reach the delegate as a PreDecodedBlock");
    assertEquals(0, rec.calls2, "and must not be re-routed through the gating 2-arg apply");
  }
}
