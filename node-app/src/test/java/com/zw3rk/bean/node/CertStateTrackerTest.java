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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** The CertStateTracker folds blocks into CertState and rolls back precisely (HE-B2.5). */
final class CertStateTrackerTest {

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential keyCred(int b) {
    return new Credential(false, fill(28, b));
  }

  private static Certificates certs(Cert... cs) {
    return new Certificates(0, 0, false, 0, 0, List.of(cs));
  }

  private static CertStateTracker tracker() {
    return new CertStateTracker(
        CertState.EMPTY, () -> new ProtocolParams(0, 0, 2_000_000, 500_000_000), 10);
  }

  @Test
  void foldsCertificatesAndRollsBackPrecisely() {
    Credential staker = keyCred(0x01);
    byte[] poolId = fill(28, 0xAB);
    String poolHex = HexFormat.of().formatHex(poolId);

    CertStateTracker t = tracker();

    // Block at slot 100: register the stake key + a pool.
    t.foldCerts(
        certs(
            new Cert.RegStaking(staker, OptionalLong.empty()),
            new Cert.PoolRegister(poolId, new byte[32], null)));
    t.commitCheckpoint(new LedgerPoint(100, fill(32, 0x11)));
    assertTrue(t.state().isStakeRegistered(staker), "stake key registered at slot 100");
    assertTrue(t.state().isPoolRegistered(poolHex), "pool registered at slot 100");

    // Block at slot 200: deregister the stake key.
    t.foldCerts(certs(new Cert.UnRegStaking(staker, OptionalLong.empty())));
    t.commitCheckpoint(new LedgerPoint(200, fill(32, 0x22)));
    assertFalse(t.state().isStakeRegistered(staker), "stake key deregistered at slot 200");

    // Reorg back to slot 100 — the deregistration is undone; the pool registration survives.
    t.rollbackTo(new LedgerPoint(100, fill(32, 0x11)));
    assertTrue(t.state().isStakeRegistered(staker), "rollback restores the stake key");
    assertTrue(t.state().isPoolRegistered(poolHex), "the pre-rollback pool registration survives");
  }

  @Test
  void rollbackBelowAllHistoryRestoresTheSeed() {
    CertStateTracker t = tracker();
    t.foldCerts(certs(new Cert.RegStaking(keyCred(0x07), OptionalLong.empty())));
    t.commitCheckpoint(new LedgerPoint(50, fill(32, 0x33)));
    t.rollbackTo(new LedgerPoint(10, fill(32, 0x44))); // below every checkpoint → seed (EMPTY)
    assertFalse(t.state().isStakeRegistered(keyCred(0x07)), "rollback below history restores seed");
  }

  /**
   * transaction_body { 0: inputs, 1: [], 2: 0, 4: certs [ (3, op, vrf, …) ] } — pool registration.
   */
  private static byte[] poolRegBody(byte[] poolId, byte[] vrf) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0) // inputs
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(10)
        .writeUInt(3) // pool_registration
        .writeBytes(poolId) // operator (pool key hash)
        .writeBytes(vrf) // vrf key hash
        .writeUInt(0) // pledge
        .writeUInt(170_000_000L) // cost
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1) // margin = 0/1
        .writeBytes(fill(29, 0xE0)) // reward_account
        .writeArrayHeader(0) // pool_owners
        .writeArrayHeader(0) // relays
        .writeNull() // pool_metadata
        .toByteArray();
  }

  /**
   * A Dijkstra (Leios) ranking block — HFC block arm 8 — wrapping the given raw tx bodies: a
   * 10-field Praos {@code header_body} plus the four Conway body segments and two Leios {@code
   * StrictMaybe} (null) cert segments.
   */
  private static byte[] dijkstraBlock(byte[]... txBodies) {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2) // header = [header_body, body_signature]
            .writeArrayHeader(10) // header_body (10-field Praos layout, shared with Conway)
            .writeUInt(1) // 0 block_number
            .writeUInt(100) // 1 slot
            .writeNull() // 2 prev_hash
            .writeBytes(fill(32, 0x11)) // 3 issuer_vkey
            .writeBytes(fill(32, 0x22)) // 4 vrf_vkey
            .writeArrayHeader(2)
            .writeBytes(fill(64, 0x33)) // 5 vrf_cert = [output, proof]
            .writeBytes(fill(80, 0x44))
            .writeUInt(0) // 6 block_body_size
            .writeBytes(fill(32, 0x00)) // 7 block_body_hash
            .writeArrayHeader(4)
            .writeBytes(fill(32, 0x55))
            .writeUInt(0) // 8 operational_cert
            .writeUInt(0)
            .writeBytes(fill(64, 0x66))
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0) // 9 protocol_version = [major, minor]
            .writeBytes(fill(448, 0x77)) // body_signature (kes_signature)
            .toByteArray();
    CborWriter txSeg = new CborWriter().writeArrayHeader(txBodies.length);
    for (byte[] b : txBodies) {
      txSeg.writeEncoded(b);
    }
    // transaction_witness_sets: one empty witness set per body.
    CborWriter witSeg = new CborWriter().writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      witSeg.writeMapHeader(0);
    }
    byte[] emptyArray = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8) // Dijkstra cardanoBlock union arm
        .writeArrayHeader(7) // header + six segregated-witness body segments
        .writeEncoded(header)
        .writeEncoded(txSeg.toByteArray()) // 0 transaction_bodies
        .writeEncoded(witSeg.toByteArray()) // 1 transaction_witness_sets
        .writeEncoded(emptyMap) // 2 auxiliary_data_set
        .writeEncoded(emptyArray) // 3 invalid_transactions
        .writeNull() // 4 leios_cert (StrictMaybe = null)
        .writeNull() // 5 peras_cert (StrictMaybe = null)
        .toByteArray();
  }

  @Test
  void foldsCertificatesFromADijkstraEraBlock() {
    byte[] poolId = fill(28, 0xAB);
    String poolHex = HexFormat.of().formatHex(poolId);

    CertStateTracker t = tracker();
    // The pre-fix gate (`!block.isConway() → return`) dropped every Dijkstra-era block.
    t.applyBlock(
        new LedgerPoint(100, fill(32, 0x11)), dijkstraBlock(poolRegBody(poolId, fill(32, 0xCD))));

    assertTrue(
        t.state().isPoolRegistered(poolHex),
        "a Dijkstra-era block folds its Conway-shaped certificates");
  }

  // ── AD7: same-slot identity is by point (slot and hash), fail loud like the wired siblings ──

  /** AD7 (-): a different block at the current slot is a fork folded without a switch. */
  @Test
  void ad7ASameSlotForkSiblingFailsLoud() {
    CertStateTracker t = tracker();
    byte[] poolId = fill(28, 0xAB);
    t.applyBlock(
        new LedgerPoint(100, fill(32, 0x11)), dijkstraBlock(poolRegBody(poolId, fill(32, 0xCD))));
    assertThrows(
        IllegalStateException.class,
        () ->
            t.applyBlock(
                new LedgerPoint(100, fill(32, 0x99)),
                dijkstraBlock(poolRegBody(fill(28, 0xAC), fill(32, 0xCD)))));
    assertFalse(
        t.state().isPoolRegistered(HexFormat.of().formatHex(fill(28, 0xAC))),
        "the sibling was not folded");
  }

  /** AD7 (+, regression): re-delivery of the very same point stays an idempotent skip. */
  @Test
  void ad7TheSamePointRedeliveredIsSkipped() {
    CertStateTracker t = tracker();
    byte[] block = dijkstraBlock(poolRegBody(fill(28, 0xAB), fill(32, 0xCD)));
    t.applyBlock(new LedgerPoint(100, fill(32, 0x11)), block);
    CertState before = t.state();
    t.applyBlock(new LedgerPoint(100, fill(32, 0x11)), block);
    assertTrue(before == t.state(), "re-delivery folds nothing");
    t.rollbackTo(new LedgerPoint(100, fill(32, 0x11))); // idempotent rollback to the tip
    assertTrue(before == t.state());
  }

  /** AD7 (-): a same-slot rollback target that is not the tip fails loud and changes nothing. */
  @Test
  void ad7ASameSlotRollbackToASiblingFailsLoud() {
    CertStateTracker t = tracker();
    t.applyBlock(
        new LedgerPoint(100, fill(32, 0x11)),
        dijkstraBlock(poolRegBody(fill(28, 0xAB), fill(32, 0xCD))));
    CertState before = t.state();
    assertThrows(
        IllegalStateException.class, () -> t.rollbackTo(new LedgerPoint(100, fill(32, 0x99))));
    assertTrue(before == t.state());
  }
}
