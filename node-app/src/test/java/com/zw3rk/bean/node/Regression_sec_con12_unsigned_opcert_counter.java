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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * CON-12 — the opcert counter is a word64 on the wire: the replay window is {@code {m, m + 1 mod
 * 2^64}}, not the signed range {@code [m, m + 1]}. Signed arithmetic overflows {@code m + 1} at
 * {@code Long.MAX_VALUE} (refusing the pool's legitimate next certificate) and mishandles counters
 * with bit 63 set.
 */
final class Regression_sec_con12_unsigned_opcert_counter {

  private static final byte[] ISSUER_A = filled(28, 0xA1);
  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static BlockHeader header(long slot, long opcert) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        slot,
        slot,
        new byte[0],
        ISSUER_A,
        filled(64, 0x20),
        1L,
        filled(32, 0x44),
        opcert,
        9L,
        0L,
        new byte[] {(byte) slot, (byte) opcert});
  }

  private static PeerHeaderValidator validator(long knownCounter) {
    PeerHeaderValidator.HeaderCrypto accept = (r, n, s, l, k) -> true;
    return new PeerHeaderValidator(
        new PraosNonces(
            new Nonce(filled(32, 0x01)),
            new Nonce(filled(32, 0x02)),
            new Nonce(filled(32, 0x03)),
            new Nonce(filled(32, 0x04)),
            new Nonce(filled(32, 0x05))),
        0L,
        Map.of(HexFormat.of().formatHex(ISSUER_A), knownCounter),
        -1L,
        Map.of(),
        TEN_SLOT_EPOCHS,
        2L,
        accept,
        100);
  }

  @Test
  void counterAtMaxValueAdvances() {
    // The pool's last certificate used counter 2^63 - 1; its next certificate reuses it (m) —
    // signed `m + 1` overflows to Long.MIN_VALUE and the old range check refused everything.
    PeerHeaderValidator v = validator(Long.MAX_VALUE);
    assertTrue(v.verify(header(5, Long.MAX_VALUE)), "counter == Long.MAX_VALUE advances");
  }

  @Test
  void counterWrappingPastMaxValueAdvances() {
    // m + 1 mod 2^64 past the top: the bit pattern 0x8000...0000 (Long.MIN_VALUE) is the
    // legitimate successor of Long.MAX_VALUE.
    PeerHeaderValidator v = validator(Long.MAX_VALUE);
    assertTrue(v.verify(header(5, Long.MIN_VALUE)), "counter == m + 1 mod 2^64 advances");
  }

  @Test
  void aCounterSkipPastMaxValueIsStillRefused() {
    PeerHeaderValidator v = validator(Long.MAX_VALUE);
    assertFalse(v.verify(header(5, Long.MIN_VALUE + 1)), "counter == m + 2 is still refused");
    assertFalse(v.verify(header(5, 0)), "a wrapped-around zero is still refused");
  }
}
