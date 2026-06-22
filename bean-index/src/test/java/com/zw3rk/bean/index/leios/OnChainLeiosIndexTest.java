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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.leios.OnChainLeiosIndex.CertifyingRb;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The on-chain Leios cert index (bean-index Leios plan, Phase&nbsp;C): per Dijkstra ranking block,
 * record the {@code leios_cert}/{@code peras_cert} presence + the raw {@code leios_cert} bytes, and
 * be <b>RB-rollback coupled</b> (k-bounded undo, mirroring {@code LedgerProjection}) — the on-chain
 * cert index rolls back with the chain, unlike the off-chain {@link LeiosEbIndex}.
 *
 * <p>Positive: a present {@code leios_cert} is recorded as a certifying RB with its raw bytes; a
 * null cert / a Conway block advance the tip but record nothing; the {@code certifyingRbs} range
 * query + {@code leiosCertAt} return the right slots/bytes; a rollback reverses the recording.
 * Negative: a non-monotonic apply throws; a rollback past the bound is refused.
 */
final class OnChainLeiosIndexTest {

  private static byte[] hash32(int fill) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) fill);
    return a;
  }

  private static IndexPoint point(long slot, int hashFill) {
    return new IndexPoint(slot, hash32(hashFill));
  }

  /** A Dijkstra RB whose leios_cert / peras_cert presence is set by the given raw segment bytes. */
  private static IngestBlock dijkstra(
      long slot, long blockNo, int hashFill, byte[] leiosCert, byte[] perasCert) {
    IngestBlock.RbLeios rb =
        new IngestBlock.RbLeios(Optional.ofNullable(leiosCert), Optional.ofNullable(perasCert));
    return new IngestBlock(point(slot, hashFill), blockNo, List.of(), Optional.of(rb));
  }

  /** A Conway block (no Leios carrier). */
  private static IngestBlock conway(long slot, long blockNo, int hashFill) {
    return new IngestBlock(point(slot, hashFill), blockNo, List.of());
  }

  // ---- positive: a present leios_cert is recorded as a certifying RB ----------------------------

  @Test
  void presentLeiosCertIsRecordedWithRawBytes() {
    OnChainLeiosIndex idx = new OnChainLeiosIndex();
    byte[] certBytes = {(byte) 0x82, 0x01, 0x02}; // some non-null cert payload (opaque)
    idx.apply(dijkstra(100, 1, 0xA1, certBytes, new byte[] {(byte) 0x80}));

    assertEquals(point(100, 0xA1), idx.tip().orElseThrow(), "tip advances to the RB");
    assertEquals(1, idx.certifyingRbCount(), "the RB carrying a leios_cert is certifying");

    CertifyingRb rb = idx.certifyingRbAt(100).orElseThrow();
    assertEquals(100, rb.slot());
    assertEquals(1, rb.blockNo());
    assertTrue(rb.leiosCertPresent(), "leios_cert present");
    assertTrue(rb.perasCertPresent(), "peras_cert present (a non-null 0x80 array)");
    assertArrayEquals(certBytes, rb.leiosCert().orElseThrow(), "raw leios_cert bytes carried");
    assertArrayEquals(
        certBytes, idx.leiosCertAt(100).orElseThrow(), "leiosCertAt returns the bytes");
  }

  @Test
  void perasOnlyPresenceIsRecorded() {
    OnChainLeiosIndex idx = new OnChainLeiosIndex();
    byte[] certBytes = {(byte) 0xA0}; // an empty CBOR map, opaque cert payload
    idx.apply(dijkstra(100, 1, 0xA1, certBytes, null)); // leios present, peras null
    CertifyingRb rb = idx.certifyingRbAt(100).orElseThrow();
    assertTrue(rb.leiosCertPresent());
    assertFalse(rb.perasCertPresent(), "peras_cert was CBOR null");
  }

  // ---- positive: a null cert / a Conway block advance the tip but record nothing ----------------

  @Test
  void nullLeiosCertAdvancesTipButRecordsNothing() {
    OnChainLeiosIndex idx = new OnChainLeiosIndex();
    idx.apply(dijkstra(100, 1, 0xA1, null, null)); // a Dijkstra RB with no leios_cert
    assertEquals(point(100, 0xA1), idx.tip().orElseThrow(), "tip still advances");
    assertEquals(0, idx.certifyingRbCount(), "a null leios_cert is not a certifying RB");
    assertTrue(idx.certifyingRbAt(100).isEmpty());
    assertTrue(idx.leiosCertAt(100).isEmpty());
  }

  @Test
  void conwayBlockAdvancesTipButRecordsNothing() {
    OnChainLeiosIndex idx = new OnChainLeiosIndex();
    idx.apply(conway(100, 1, 0xA1)); // pre-fork Conway block: no Leios carrier
    assertEquals(point(100, 0xA1), idx.tip().orElseThrow(), "Conway advances the tip");
    assertEquals(0, idx.certifyingRbCount(), "a Conway block is never certifying");
  }

  @Test
  void conwayThenDijkstraBoundaryIsContinuous() {
    OnChainLeiosIndex idx = new OnChainLeiosIndex();
    idx.apply(conway(100, 1, 0xA1)); // before the fork
    idx.apply(dijkstra(200, 2, 0xB2, new byte[] {0x01}, null)); // after the fork, with a cert
    assertEquals(point(200, 0xB2), idx.tip().orElseThrow(), "tip at HF+1");
    assertEquals(
        1, idx.certifyingRbCount(), "only the post-fork RB with a leios_cert is certifying");
    assertEquals(List.of(200L), idx.certifyingRbs(0, 1000), "the post-fork certifying slot");
  }

  // ---- positive: the range query ---------------------------------------------------------------

  @Test
  void certifyingRbsReturnsInRangeSlotsAscending() {
    OnChainLeiosIndex idx = new OnChainLeiosIndex();
    idx.apply(dijkstra(100, 1, 0xA1, new byte[] {0x01}, null)); // certifying
    idx.apply(dijkstra(150, 2, 0xB2, null, null)); // no cert — not certifying
    idx.apply(dijkstra(200, 3, 0xC3, new byte[] {0x02}, null)); // certifying
    idx.apply(dijkstra(300, 4, 0xD4, new byte[] {0x03}, null)); // certifying

    assertEquals(List.of(100L, 200L, 300L), idx.certifyingRbs(0, 1000), "all certifying slots");
    assertEquals(List.of(200L), idx.certifyingRbs(160, 250), "only the in-range certifying slot");
    assertEquals(List.of(100L, 200L), idx.certifyingRbs(100, 200), "inclusive bounds");
    assertEquals(List.of(), idx.certifyingRbs(151, 199), "empty window between certs");
    assertEquals(List.of(), idx.certifyingRbs(500, 100), "from > to ⇒ empty");
  }

  // ---- positive: rollback reverses the recording -----------------------------------------------

  @Test
  void rollbackReversesACertifyingRb() {
    OnChainLeiosIndex idx = new OnChainLeiosIndex();
    idx.apply(dijkstra(100, 1, 0xA1, new byte[] {0x01}, null));
    idx.apply(dijkstra(200, 2, 0xB2, new byte[] {0x02}, null));
    assertEquals(2, idx.certifyingRbCount());

    idx.rollbackTo(point(100, 0xA1));
    assertEquals(point(100, 0xA1), idx.tip().orElseThrow(), "rolled back to the first RB");
    assertEquals(1, idx.certifyingRbCount(), "the second RB's cert is gone");
    assertTrue(idx.certifyingRbAt(200).isEmpty(), "slot 200 reversed");
    assertTrue(idx.certifyingRbAt(100).isPresent(), "slot 100 retained");
  }

  @Test
  void rollbackToOriginClearsEverything() {
    OnChainLeiosIndex idx = new OnChainLeiosIndex();
    idx.apply(dijkstra(100, 1, 0xA1, new byte[] {0x01}, null));
    idx.apply(dijkstra(200, 2, 0xB2, new byte[] {0x02}, null));
    idx.rollbackToOrigin();
    assertTrue(idx.tip().isEmpty(), "tip back to origin");
    assertEquals(0, idx.certifyingRbCount(), "nothing retained after rollbackToOrigin");
  }

  @Test
  void reapplyAfterRollbackReRecords() {
    OnChainLeiosIndex idx = new OnChainLeiosIndex();
    idx.apply(dijkstra(100, 1, 0xA1, new byte[] {0x01}, null));
    idx.apply(dijkstra(200, 2, 0xB2, new byte[] {0x02}, null));
    idx.rollbackTo(point(100, 0xA1));
    // A reorg replaces slot 200 with a different block carrying a different cert.
    idx.apply(dijkstra(200, 2, 0xBB, new byte[] {0x09}, null));
    assertEquals(2, idx.certifyingRbCount());
    assertArrayEquals(new byte[] {0x09}, idx.leiosCertAt(200).orElseThrow(), "the new cert bytes");
  }

  // ---- negative: non-monotonic apply + rollback past the bound ---------------------------------

  @Test
  void nonMonotonicApplyThrows() {
    OnChainLeiosIndex idx = new OnChainLeiosIndex();
    idx.apply(dijkstra(200, 2, 0xB2, new byte[] {0x01}, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> idx.apply(dijkstra(100, 1, 0xA1, new byte[] {0x02}, null)),
        "applying an earlier point than the tip must throw");
  }

  @Test
  void rollbackPastTheBoundIsRefused() {
    // Bound 2 keeps only the last two blocks' undo. After four applies the undo log holds blocks
    // 300+400; rolling back to slot 100 (whose undo, and slot 200's, were evicted) cannot be
    // reconstructed — the log drains to slot 200 and refuses (mirrors LedgerProjection's contract).
    OnChainLeiosIndex idx = new OnChainLeiosIndex(2);
    idx.apply(dijkstra(100, 1, 0xA1, new byte[] {0x01}, null));
    idx.apply(dijkstra(200, 2, 0xB2, new byte[] {0x02}, null));
    idx.apply(dijkstra(300, 3, 0xC3, new byte[] {0x03}, null)); // evicts slot-100's undo
    idx.apply(dijkstra(400, 4, 0xD4, new byte[] {0x04}, null)); // evicts slot-200's undo
    assertThrows(
        IllegalArgumentException.class,
        () -> idx.rollbackTo(point(100, 0xA1)),
        "a rollback older than the k-bound cannot be honoured");
  }

  @Test
  void defensiveCopyOnRecordBytes() {
    byte[] mutable = {0x01, 0x02};
    CertifyingRb rb = new CertifyingRb(100, 1, true, Optional.of(mutable), false);
    mutable[0] = (byte) 0xFF; // mutate the caller's array after construction
    assertArrayEquals(new byte[] {0x01, 0x02}, rb.leiosCert().orElseThrow(), "copied in");
    byte[] out = rb.leiosCert().orElseThrow();
    out[0] = (byte) 0xEE; // mutate the returned array
    assertArrayEquals(
        new byte[] {0x01, 0x02}, rb.leiosCert().orElseThrow(), "a fresh copy each accessor call");
  }
}
