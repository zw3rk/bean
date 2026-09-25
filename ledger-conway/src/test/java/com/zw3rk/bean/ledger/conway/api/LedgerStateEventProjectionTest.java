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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** Contract tests for the owner-neutral certificate-state projection. */
final class LedgerStateEventProjectionTest {

  @Test
  void projectsStakeAndCommitteeStateWithoutExportingCertificateClasses() {
    Credential stake = Credential.keyHash(filled(28, 0x11));
    Credential cold = Credential.scriptHash(filled(28, 0x22));
    Credential hot = Credential.keyHash(filled(28, 0x33));
    byte[] pool = filled(28, 0x44);

    LedgerStateEventProjection.Events events =
        LedgerStateEventProjection.fromBlockTransaction(
            transaction(
                true,
                new Cert.RegStaking(stake, OptionalLong.of(2_000_000L)),
                new Cert.DelegStaking(stake, new Cert.Delegatee.Stake(pool)),
                new Cert.AuthHotCommittee(cold, hot),
                new Cert.ResignColdCommittee(cold)));

    assertEquals(2, events.stake().size());
    LedgerStateEventProjection.StakeRegistered registered =
        assertInstanceOf(
            LedgerStateEventProjection.StakeRegistered.class, events.stake().getFirst());
    assertArrayEquals(stake.hash(), registered.credential().hash());
    assertEquals(OptionalLong.of(2_000_000L), registered.deposit());

    LedgerStateEventProjection.StakeDelegated delegated =
        assertInstanceOf(LedgerStateEventProjection.StakeDelegated.class, events.stake().get(1));
    assertArrayEquals(pool, delegated.pool().orElseThrow().id());

    assertEquals(2, events.committee().size());
    LedgerStateEventProjection.CommitteeHotAuthorized authorized =
        assertInstanceOf(
            LedgerStateEventProjection.CommitteeHotAuthorized.class, events.committee().getFirst());
    assertArrayEquals(cold.hash(), authorized.cold().hash());
    assertArrayEquals(hot.hash(), authorized.hot().hash());
    assertInstanceOf(
        LedgerStateEventProjection.CommitteeColdResigned.class, events.committee().get(1));

    for (Method method : LedgerStateEventProjection.class.getDeclaredMethods()) {
      if (Modifier.isPublic(method.getModifiers())) {
        assertFalse(
            method.getReturnType().getName().startsWith(Cert.class.getName()),
            () -> "public projection return leaks " + method.getReturnType());
        assertFalse(
            Arrays.stream(method.getParameterTypes())
                .anyMatch(type -> type.getName().startsWith(Cert.class.getName())),
            () -> "public projection parameter leaks Cert through " + method);
        assertFalse(
            Arrays.asList(method.getParameterTypes()).contains(BlockTransaction.class),
            () -> "public projection parameter leaks BlockTransaction through " + method);
      }
    }
  }

  @Test
  void projectsVoteDelegationAndUnregistrationInCertificateOrder() {
    Credential stake = Credential.keyHash(filled(28, 0x11));
    Credential drep = Credential.scriptHash(filled(28, 0x22));
    byte[] pool = filled(28, 0x33);

    LedgerStateEventProjection.Events events =
        LedgerStateEventProjection.fromBlockTransaction(
            transaction(
                true,
                new Cert.DelegStaking(stake, new Cert.Delegatee.Vote(new Cert.DRep.Cred(drep))),
                new Cert.UnRegStaking(stake, OptionalLong.of(2_000_000L)),
                new Cert.RegDeleg(
                    stake,
                    new Cert.Delegatee.StakeVote(pool, new Cert.DRep.AlwaysAbstain()),
                    2_000_000L),
                new Cert.DelegStaking(stake, new Cert.Delegatee.Stake(pool)),
                new Cert.DelegStaking(
                    stake, new Cert.Delegatee.Vote(new Cert.DRep.AlwaysNoConfidence()))));

    assertEquals(4, events.vote().size(), "pool-only delegation carries no vote event");

    LedgerStateEventProjection.VoteDelegated credentialDelegation =
        assertInstanceOf(LedgerStateEventProjection.VoteDelegated.class, events.vote().getFirst());
    LedgerStateEventProjection.CredentialDRep credentialDRep =
        assertInstanceOf(
            LedgerStateEventProjection.CredentialDRep.class, credentialDelegation.drep());
    assertArrayEquals(stake.hash(), credentialDelegation.credential().hash());
    assertArrayEquals(drep.hash(), credentialDRep.credential().hash());

    assertInstanceOf(LedgerStateEventProjection.VoteDelegationCleared.class, events.vote().get(1));
    LedgerStateEventProjection.VoteDelegated abstain =
        assertInstanceOf(LedgerStateEventProjection.VoteDelegated.class, events.vote().get(2));
    assertInstanceOf(LedgerStateEventProjection.AlwaysAbstain.class, abstain.drep());
    LedgerStateEventProjection.VoteDelegated noConfidence =
        assertInstanceOf(LedgerStateEventProjection.VoteDelegated.class, events.vote().get(3));
    assertInstanceOf(LedgerStateEventProjection.AlwaysNoConfidence.class, noConfidence.drep());
  }

  @Test
  void phaseTwoInvalidTransactionProjectsNoLedgerStateChanges() {
    Credential stake = Credential.keyHash(filled(28, 0x55));
    LedgerStateEventProjection.Events events =
        LedgerStateEventProjection.fromBlockTransaction(
            transaction(
                false,
                new Cert.RegStaking(stake, OptionalLong.empty()),
                new Cert.AuthHotCommittee(stake, stake)));

    assertEquals(List.of(), events.stake());
    assertEquals(List.of(), events.committee());
    assertEquals(List.of(), events.vote());
  }

  @Test
  void projectedIdentifiersOwnTheirBytes() {
    byte[] hash = filled(28, 0x66);
    LedgerStateEventProjection.Credential projected =
        new LedgerStateEventProjection.Credential(false, hash);
    hash[0] = 0;
    assertEquals((byte) 0x66, projected.hash()[0]);

    byte[] exposed = projected.hash();
    exposed[0] = 0;
    assertEquals((byte) 0x66, projected.hash()[0]);

    LedgerStateEventProjection.Credential sameValue =
        new LedgerStateEventProjection.Credential(false, filled(28, 0x66));
    assertEquals(projected, sameValue);
    assertEquals(projected.hashCode(), sameValue.hashCode());
  }

  @Test
  void standaloneProjectionRejectsDijkstraThreeElementEnvelope() {
    byte[] dijkstraEnvelope =
        new CborWriter()
            .writeArrayHeader(3)
            .writeMapHeader(0)
            .writeMapHeader(0)
            .writeNull()
            .toByteArray();

    assertThrows(
        IllegalArgumentException.class,
        () -> LedgerStateEventProjection.fromStandalone(dijkstraEnvelope));
  }

  @Test
  void exactBodyProjectionRejectsTrailingBytesAndHonorsPhaseTwoValidity() {
    // Empty but for the required keys 0 (inputs), 1 (outputs) and 2 (fee).
    byte[] emptyBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();

    assertEquals(List.of(), LedgerStateEventProjection.fromBody(emptyBody, true).vote());
    assertEquals(List.of(), LedgerStateEventProjection.fromBody(emptyBody, false).vote());

    byte[] trailing = Arrays.copyOf(emptyBody, emptyBody.length + 1);
    trailing[trailing.length - 1] = (byte) 0xf6;
    assertThrows(
        IllegalArgumentException.class, () -> LedgerStateEventProjection.fromBody(trailing, true));
  }

  private static BlockTransaction transaction(boolean valid, Cert... certs) {
    Transaction transaction =
        new Transaction(
            filled(32, 0x77),
            List.of(),
            List.of(),
            0L,
            0L,
            0L,
            new Certificates(0, 0, false, 0L, 0L, List.of(certs)));
    return new BlockTransaction(
        transaction, new byte[0], new WitnessSet(List.of()), new byte[0], null, valid);
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
