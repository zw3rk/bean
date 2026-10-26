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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * T107 (S4-R7-C5) — the certificates array (tx body key 4) and the pool owners array accept the
 * optional CBOR set tag only when it is exactly 258. A foreign tag (e.g. 300) is refused instead of
 * being swallowed by a tag-agnostic {@code readTag}, while untagged and tag-258 arrays still
 * decode.
 */
final class Regression_r7_stake_cert_set_tag {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** certificates = [ (2, [0, staker], poolId) ] as a tx body carrying only key 4. */
  private static byte[] bodyWithDelegation(Long certsTag) {
    byte[] staker = filled(28, 0x11);
    byte[] poolId = filled(28, 0xAA);
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(4);
    if (certsTag != null) {
      w.writeTag(certsTag);
    }
    w.writeArrayHeader(1).writeArrayHeader(3).writeUInt(2);
    w.writeArrayHeader(2).writeUInt(0).writeBytes(staker);
    w.writeBytes(poolId);
    return w.toByteArray();
  }

  @Test
  void certificatesArrayWithNon258TagIsRejected() {
    StakeDelegationCerts.TxStakeCerts untagged =
        StakeDelegationCerts.fromTxBody(bodyWithDelegation(null));
    assertEquals(1, untagged.poolDelegations().size(), "untagged certificates still decode");

    StakeDelegationCerts.TxStakeCerts tagged =
        StakeDelegationCerts.fromTxBody(bodyWithDelegation(258L));
    assertEquals(1, tagged.poolDelegations().size(), "tag-258 certificates still decode");
    assertArrayEquals(
        filled(28, 0xAA), tagged.poolDelegations().get(0).poolId(), "…byte-identically");

    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () -> StakeDelegationCerts.fromTxBody(bodyWithDelegation(300L)),
            "a certificates array wrapped in tag 300 must be refused");
    assertTrue(
        refused.getMessage().contains("expected set tag 258, got 300"),
        "the refusal names the offending tag: " + refused.getMessage());
  }

  /** A pool registration whose owners array is wrapped in {@code ownersTag}. */
  private static byte[] bodyWithPoolOwners(Long ownersTag) {
    byte[] poolId = filled(28, 0xAA);
    byte[] vrf = filled(32, 0xBB);
    byte[] rewardAcct = new byte[29];
    rewardAcct[0] = (byte) 0xE1;
    Arrays.fill(rewardAcct, 1, 29, (byte) 0x44);
    byte[] owner = filled(28, 0x88);
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(4);
    w.writeArrayHeader(1);
    w.writeArrayHeader(10).writeUInt(3); // pool_registration, 10 fields
    w.writeBytes(poolId).writeBytes(vrf);
    w.writeUInt(1_000_000L).writeUInt(340L);
    w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(50); // margin 1/50
    w.writeBytes(rewardAcct);
    if (ownersTag != null) {
      w.writeTag(ownersTag);
    }
    w.writeArrayHeader(1).writeBytes(owner); // pool_owners
    w.writeArrayHeader(0); // relays
    w.writeNull(); // pool_metadata
    return w.toByteArray();
  }

  @Test
  void poolOwnersArrayWithNon258TagIsRejected() {
    StakeDelegationCerts.TxStakeCerts untagged =
        StakeDelegationCerts.fromTxBody(bodyWithPoolOwners(null));
    assertEquals(
        List.of(Credential.keyHash(filled(28, 0x88))),
        untagged.poolRegistrations().get(0).params().owners(),
        "untagged owners still decode");

    StakeDelegationCerts.TxStakeCerts tagged =
        StakeDelegationCerts.fromTxBody(bodyWithPoolOwners(258L));
    assertEquals(
        List.of(Credential.keyHash(filled(28, 0x88))),
        tagged.poolRegistrations().get(0).params().owners(),
        "tag-258 owners still decode");

    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () -> StakeDelegationCerts.fromTxBody(bodyWithPoolOwners(300L)),
            "a pool owners array wrapped in tag 300 must be refused");
    assertTrue(
        refused.getMessage().contains("expected set tag 258, got 300"),
        "the refusal names the offending tag: " + refused.getMessage());
  }
}
