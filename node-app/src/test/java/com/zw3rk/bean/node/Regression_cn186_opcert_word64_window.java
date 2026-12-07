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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * CN186 — the opcert counter window is {@code m <= n <= m + 1} on Word64 upstream. At {@code m =
 * 2^64 - 1} the membership form {@code {m, m + 1 mod 2^64}} admits n = m and the wrapped {@code n = 0},
 * which the reference (Word64 {@code m + 1 = 0}) refuses. The strict rule is gated default-off
 * (count first): off, the header
 * is admitted and the disagreement counted; on, it is refused.
 */
final class Regression_cn186_opcert_word64_window {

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

  @AfterEach
  void restoreGate() {
    PeerHeaderValidator.OPCERT_WORD64_ENFORCE = false;
  }

  /** (+) an ordinary window m, m+1 is admitted in both modes and is no disagreement. */
  @Test
  void ordinaryWindowIsAdmittedInBothModesWithoutDisagreement() {
    long before = PeerHeaderValidator.opcertWord64Disagreements();
    assertTrue(validator(5L).verify(header(5, 5L)));
    assertTrue(validator(5L).verify(header(5, 6L)));
    PeerHeaderValidator.OPCERT_WORD64_ENFORCE = true;
    assertTrue(validator(5L).verify(header(5, 5L)));
    assertTrue(validator(5L).verify(header(5, 6L)));
    assertFalse(validator(5L).verify(header(5, 7L)));
    assertEquals(before, PeerHeaderValidator.opcertWord64Disagreements());
  }

  /**
   * (-) enforced: at m = 2^64-1 upstream's {@code n <= m + 1} reads {@code n <= 0} (Word64 wrap),
   * so the wrapped n = 0 fails {@code m <= n} and n = m fails {@code n <= m + 1}: both refused.
   */
  @Test
  void word64MaxCounterWindowIsClosedWhenEnforced() {
    PeerHeaderValidator.OPCERT_WORD64_ENFORCE = true;
    assertFalse(validator(-1L).verify(header(5, 0)));
    assertFalse(validator(-1L).verify(header(5, -1L)));
  }

  /** Regression (default off): admitted as before, and the disagreement is counted. */
  @Test
  void wrappedZeroIsAdmittedAndCountedWhenGateOff() {
    long before = PeerHeaderValidator.opcertWord64Disagreements();
    assertTrue(validator(-1L).verify(header(5, 0)));
    assertEquals(before + 1, PeerHeaderValidator.opcertWord64Disagreements());
  }

  /** (+) the CON-12 successor across the signed boundary stays admitted when enforced. */
  @Test
  void signedBoundarySuccessorStillAdmittedWhenEnforced() {
    PeerHeaderValidator.OPCERT_WORD64_ENFORCE = true;
    assertTrue(validator(Long.MAX_VALUE).verify(header(5, Long.MIN_VALUE)));
    assertFalse(validator(Long.MAX_VALUE).verify(header(5, Long.MIN_VALUE + 1)));
  }
}
