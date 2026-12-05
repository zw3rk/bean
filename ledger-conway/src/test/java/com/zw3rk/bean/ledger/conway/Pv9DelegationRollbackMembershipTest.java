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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** PV9 rollback must preserve reverse membership that predates a return delegation. */
final class Pv9DelegationRollbackMembershipTest {
  private static final Credential STAKER = credential(0x11);
  private static final Credential D1 = credential(0x21);
  private static final Credential D2 = credential(0x22);

  @Test
  void returnDelegationRollbackPreservesMembershipForDeregistration() {
    LedgerState ledger = new LedgerState();
    ledger.seedDRepDelegationProtocolMajor(9);
    ledger.enableJournal(10);
    LedgerPoint p1 = point(1);
    LedgerPoint p2 = point(2);
    ledger.beginBlock(p1);
    apply(ledger, register(D1), register(D2), delegate(D1));
    ledger.commitBlock();
    ledger.beginBlock(p2);
    apply(ledger, delegate(D2));
    ledger.commitBlock();
    ledger.beginBlock(point(3));
    apply(ledger, delegate(D1));
    ledger.commitBlock();

    ledger.rollbackTo(p2);
    assertEquals(Set.of(STAKER), ledger.delegatorsOf(D1), "PV9 retained D1 membership");
    assertEquals(Set.of(STAKER), ledger.delegatorsOf(D2));
    assertFalse(ledger.drepDelegationCleared(STAKER));

    ledger.beginBlock(point(4));
    apply(
        ledger,
        encodeCredential(new CborWriter().writeArrayHeader(3).writeUInt(17), D1)
            .writeUInt(500_000_000L));
    ledger.commitBlock();
    assertTrue(ledger.delegatorsOf(D1).isEmpty());
    assertTrue(ledger.drepDelegationCleared(STAKER), "D1 still owns the stale reverse membership");
    assertEquals(Set.of(STAKER), ledger.delegatorsOf(D2));

    ledger.rollbackTo(p2);
    assertEquals(Set.of(STAKER), ledger.delegatorsOf(D1));
    assertFalse(ledger.drepDelegationCleared(STAKER));
    ledger.rollbackTo(p1);
    assertEquals(Set.of(STAKER), ledger.delegatorsOf(D1));
    assertTrue(ledger.delegatorsOf(D2).isEmpty(), "undo removes only newly inserted membership");
  }

  private static void apply(LedgerState ledger, CborWriter... certificates) {
    CborWriter encoded = new CborWriter().writeArrayHeader(certificates.length);
    for (CborWriter certificate : certificates) {
      encoded.writeEncoded(certificate.toByteArray());
    }
    ledger.applyStakeCerts(
        StakeDelegationCerts.decodeCertificates(
            new CborReader(MemorySegment.ofArray(encoded.toByteArray()))));
  }

  private static CborWriter register(Credential drep) {
    return encodeCredential(new CborWriter().writeArrayHeader(4).writeUInt(16), drep)
        .writeUInt(500_000_000L)
        .writeNull();
  }

  private static CborWriter delegate(Credential drep) {
    CborWriter encoded = new CborWriter().writeArrayHeader(3).writeUInt(9);
    encodeCredential(encoded, STAKER);
    return encodeCredential(encoded, drep);
  }

  private static CborWriter encodeCredential(CborWriter encoded, Credential credential) {
    return encoded.writeArrayHeader(2).writeUInt(0).writeBytes(credential.hash());
  }

  private static Credential credential(int value) {
    byte[] hash = new byte[28];
    Arrays.fill(hash, (byte) value);
    return Credential.keyHash(hash);
  }

  private static LedgerPoint point(int slot) {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) slot);
    return new LedgerPoint(slot, hash);
  }
}
