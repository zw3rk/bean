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
package com.zw3rk.bean.network.protocols.chainsync.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression: a from-genesis sync crashed at the Byron→Shelley boundary with {@code
 * "fromSegwitHeader does not handle Byron arm 1 (different header/hash)"} after 26 min / 7.6 GB —
 * the first time a run crossed out of Byron (earlier runs, capped well inside Byron, never reached
 * it).
 *
 * <p><b>Root cause.</b> Two numbering schemes for the same {@code eraArm} parameter. The
 * cardanoBlock union arm (what {@link EraHeaderPoint#fromSegwitHeader} and {@code ChainStore} use)
 * splits Byron into two arms — EBB=0, main=1 — so segwit eras run 2…7 (Alonzo=5, Conway=7), and the
 * guard {@code eraArm < 2} correctly rejects Byron. But the ChainSync <b>ns8 header</b> telescope
 * keeps Byron as a single arm 0 (with an inner EBB/main tag), so its segwit eras run 1…6
 * (Shelley=1, Conway=6). {@link EraHeaderPoint#fromNs8Header} passed that header-era straight to
 * {@code fromSegwitHeader}, so Shelley (era 1) tripped the {@code < 2} guard meant for Byron. The
 * fix maps the ns8 header era to the block arm ({@code +1}) — which also corrects a latent
 * off-by-one: the header path previously stamped {@code eraArm} one low (Conway 6 instead of 7),
 * disagreeing with the block path.
 */
final class Regression_ns8_segwit_header_arm_offset {

  /** A bare segwit header {@code [[blockNo, slot, prevHash], body_signature]}. */
  private static byte[] segwitHeader(long blockNo, long slot, byte[] prevHash) {
    byte[] headerBody =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(blockNo)
            .writeUInt(slot)
            .writeBytes(prevHash)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeEncoded(headerBody)
        .writeBytes(new byte[0]) // body_signature (unread by the point decoder)
        .toByteArray();
  }

  /** Wrap a bare segwit header as the ns8 ChainSync item {@code [era, #6.24(header)]}. */
  private static byte[] ns8(int era, byte[] header) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(era)
        .writeCborInCbor(header)
        .toByteArray();
  }

  @Test
  void shelleyNs8HeaderIsNotRejectedAsByron() {
    byte[] prev = new byte[32];
    Arrays.fill(prev, (byte) 0x11);
    byte[] header = segwitHeader(99L, 4_500_000L, prev);
    byte[] ns8 = ns8(1, header); // ns8 era 1 == Shelley, the first post-Byron era

    EraHeaderPoint p =
        assertDoesNotThrow(
            () -> EraHeaderPoint.fromNs8Header(ns8, 21_600L),
            "a Shelley (ns8 era 1) header must not be rejected as a Byron arm");
    assertEquals(2, p.eraArm(), "Shelley maps to cardanoBlock arm 2");
    assertEquals(99L, p.blockNo());
    assertEquals(4_500_000L, p.slot());
    assertArrayEquals(prev, p.prevHash());
  }

  @Test
  void ns8HeaderEraMapsToTheBlockArm() {
    // The eraArm stamped from the ns8 header path must equal the cardanoBlock arm the block path
    // uses, across the segwit eras — Alonzo(ns8 4)→5, Conway(ns8 6)→7.
    byte[] prev = new byte[32];
    assertEquals(
        5, EraHeaderPoint.fromNs8Header(ns8(4, segwitHeader(1, 1, prev)), 21_600L).eraArm());
    assertEquals(
        7, EraHeaderPoint.fromNs8Header(ns8(6, segwitHeader(1, 1, prev)), 21_600L).eraArm());
  }
}
