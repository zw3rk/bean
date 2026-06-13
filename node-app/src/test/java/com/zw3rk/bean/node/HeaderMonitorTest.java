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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The CONS-1 Praos header monitor's control flow: it validates headers only within the snapshot
 * epoch and only for issuers in the snapshot pool distribution, and surfaces a divergence when a
 * header fails Praos validation. (A header that genuinely <em>passes</em> needs real KES/VRF/ocert
 * crypto, exercised by the live-oracle soak; here we drive the deterministic monitor logic.)
 */
final class HeaderMonitorTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A Conway header [header_body, kes_sig] with the given slot and issuer (other fields filler).
   */
  private static byte[] header(long slot, byte[] issuerVkey) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1) // 0 block_number
        .writeUInt(slot) // 1 slot
        .writeNull() // 2 prev_hash
        .writeBytes(issuerVkey) // 3 issuer cold vkey
        .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44)) // 5 vrf_cert [output, proof]
        .writeUInt(4) // 6 block_body_size
        .writeBytes(filled(32, 0x55)) // 7 block_body_hash
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x66))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x77)) // 8 operational_cert
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0) // 9 [protocol_version]
        .writeBytes(filled(448, 0x88)) // body_signature (KES)
        .toByteArray();
  }

  private static PoolDistribution distrWith(byte[] issuerVkey, long num, long den) {
    byte[] poolId = Blake2b.hash224(issuerVkey); // poolId = Blake2b-224(cold vkey)
    return new PoolDistribution(
        List.of(new PoolDistribution.PoolStake(poolId, filled(32, 0x01), num, den, 1_000_000)),
        1_000_000);
  }

  private static HeaderMonitor monitor(long snapshotEpoch, PoolDistribution distr) {
    return new HeaderMonitor(
        filled(32, 0x0E), // epoch nonce
        snapshotEpoch,
        EpochSchedule.forNetwork("preview"),
        distr,
        Ratio.of(1, 20),
        129_600,
        62);
  }

  @Test
  void pausesBeyondTheSnapshotEpoch() {
    byte[] issuer = filled(32, 0xAB);
    HeaderMonitor m = monitor(0, distrWith(issuer, 1, 100)); // snapshot epoch 0 (Preview)
    // slot 90000 is in epoch 1 (Preview epoch length 86400) — beyond the snapshot epoch → paused.
    boolean ok = m.check(header(90_000, issuer));
    assertFalse(ok, "a header beyond the snapshot epoch is not validated");
    assertEquals(0, m.checkedCount(), "no in-epoch validation performed");
  }

  @Test
  void skipsHeaderWhoseIssuerIsNotInTheDistribution() {
    byte[] knownIssuer = filled(32, 0xAB);
    byte[] otherIssuer = filled(32, 0xCD);
    HeaderMonitor m = monitor(0, distrWith(knownIssuer, 1, 100));
    // in-epoch (slot 100 → epoch 0) but the issuer is not in the snapshot distribution → skipped.
    boolean ok = m.check(header(100, otherIssuer));
    assertFalse(ok, "an unknown issuer's header is not validated (σ unknown)");
    assertEquals(0, m.checkedCount());
  }

  @Test
  void validatesInEpochAndFlagsADivergenceForAnInvalidHeader() {
    byte[] issuer = filled(32, 0xAB);
    HeaderMonitor m = monitor(0, distrWith(issuer, 1, 100));
    // in-epoch + known issuer → the monitor runs full Praos validation. This synthetic header has a
    // bogus operational cert / KES / VRF, so validation fails — a divergence the monitor surfaces.
    boolean ok = m.check(header(100, issuer));
    assertFalse(ok, "a header with bogus crypto fails Praos validation");
    assertEquals(1, m.checkedCount(), "the header was validated in-epoch");
    assertEquals(1, m.divergenceCount(), "and the failure was recorded as a divergence");
  }
}
