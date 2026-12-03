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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** PV9 reverse memberships do not identify the current account delegation at checkpoint time. */
final class Pv9CheckpointDRepPointerTest {
  private static final Credential STAKER = credential(0x11);
  private static final Credential D1 = credential(0x21);
  private static final Credential D2 = credential(0x22);

  @Test
  void d1ToD2SurvivesRestoreMigrationAndD1Deregistration() {
    assertMigrationPreservesCurrentPointer(D1, D2);
  }

  @Test
  void d2ToD1SurvivesRestoreMigrationAndD1Deregistration() {
    assertMigrationPreservesCurrentPointer(D2, D1);
  }

  private static void assertMigrationPreservesCurrentPointer(Credential first, Credential current) {
    LedgerState ledger = new LedgerState();
    ledger.seedDRepDelegationProtocolMajor(9);
    apply(ledger, register(D1), register(D2), delegate(first), delegate(current));
    assertEquals(Set.of(STAKER), ledger.delegatorsOf(D1));
    assertEquals(Set.of(STAKER), ledger.delegatorsOf(D2));

    LedgerState restored = roundTrip(ledger);
    assertEquals(Map.of(STAKER, current), restored.snapshot().stakeDRep().orElseThrow());
    assertEquals(ledger.delegatorsOf(D1), restored.delegatorsOf(D1));
    assertEquals(ledger.delegatorsOf(D2), restored.delegatorsOf(D2));
    restored.setDRepDelegationProtocolMajor(10, Set.of(D1, D2));
    assertEquals(Set.of(STAKER), restored.delegatorsOf(current));
    assertTrue(restored.delegatorsOf(first).isEmpty(), "migration drops only stale membership");

    apply(restored, deregister(D1));
    if (current.equals(D1)) {
      assertTrue(restored.drepDelegationCleared(STAKER));
      assertTrue(restored.delegatorsOf(D1).isEmpty());
      assertTrue(restored.snapshot().stakeDRep().orElse(Map.of()).isEmpty());
    } else {
      assertFalse(restored.drepDelegationCleared(STAKER));
      assertEquals(Set.of(STAKER), restored.delegatorsOf(D2));
      assertEquals(Map.of(STAKER, D2), restored.snapshot().stakeDRep().orElseThrow());
    }
  }

  @Test
  void emptyCurrentPointersDoNotResurrectStaleMembership() {
    LedgerState ledger = new LedgerState();
    apply(ledger, register(D1), register(D2), delegate(D1), delegate(D2), deregister(D1));
    assertEquals(Set.of(STAKER), ledger.delegatorsOf(D2), "PV9 retains stale D2 membership");
    LedgerState restored = roundTrip(ledger);
    assertEquals(Map.of(), restored.snapshot().stakeDRep().orElseThrow());
    restored.setDRepDelegationProtocolMajor(10, Set.of(D2));
    assertTrue(restored.delegatorsOf(D2).isEmpty());
  }

  @Test
  void legacyCheckpointWithoutPointerFieldStillRestoresReverseMembership() {
    LedgerState ledger = new LedgerState();
    apply(ledger, register(D1), delegate(D1));
    byte[] current = LedgerStateCheckpointCodec.encode(ledger.snapshot());
    CborReader reader = new CborReader(MemorySegment.ofArray(current));
    long arity = reader.readArrayHeader();
    CborWriter legacy = new CborWriter().writeArrayHeader(arity - 1).writeText(reader.readTextString());
    assertEquals(16, reader.readUInt());
    legacy.writeUInt(15);
    for (long i = 0; i < arity - 3; i++) {
      legacy.writeEncoded(CborSegments.bytes(reader.readRawItem()));
    }
    LedgerState.Snapshot decoded = LedgerStateCheckpointCodec.decode(legacy.toByteArray());
    assertTrue(decoded.stakeDRep().isEmpty(), "legacy absence differs from an exact empty map");
    LedgerState restored = new LedgerState();
    restored.restore(decoded);
    restored.setDRepDelegationProtocolMajor(10, Set.of(D1));
    assertEquals(Set.of(STAKER), restored.delegatorsOf(D1));
    apply(restored, deregister(D1));
    assertTrue(restored.drepDelegationCleared(STAKER));
  }

  private static LedgerState roundTrip(LedgerState ledger) {
    byte[] encoded = LedgerStateCheckpointCodec.encode(ledger.snapshot());
    LedgerState restored = new LedgerState();
    restored.restore(LedgerStateCheckpointCodec.decode(encoded));
    assertArrayEquals(encoded, LedgerStateCheckpointCodec.encode(restored.snapshot()));
    return restored;
  }

  private static CborWriter deregister(Credential drep) {
    return encodeCredential(new CborWriter().writeArrayHeader(3).writeUInt(17), drep)
        .writeUInt(500_000_000L);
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
}
