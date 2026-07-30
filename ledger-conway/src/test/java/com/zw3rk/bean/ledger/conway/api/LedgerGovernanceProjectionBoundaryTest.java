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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Fail-closed and value-semantics tests for the governance owner boundary. */
final class LedgerGovernanceProjectionBoundaryTest {

  @Test
  void phaseTwoInvalidBodyIsStillStrictlyDecodedBeforeReturningEmptyGovernance() {
    byte[] valid =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(20)
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(5)
            .writeBytes(filled(29, 0x21))
            .writeArrayHeader(1)
            .writeUInt(6)
            .writeNull()
            .toByteArray();

    LedgerGovernanceProjection.TransactionGovernance projected =
        LedgerGovernanceProjection.fromBody(valid, false);
    assertArrayEquals(Blake2b.hash256(valid), projected.txId());
    assertEquals(java.util.List.of(), projected.proposals());
    assertEquals(java.util.List.of(), projected.votes());
    assertEquals(java.util.List.of(), projected.anchorEvents());

    byte[] malformed =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(20)
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(5)
            .writeBytes(filled(29, 0x21))
            .writeArrayHeader(1)
            .writeUInt(7)
            .writeNull()
            .toByteArray();
    assertThrows(
        RuntimeException.class, () -> LedgerGovernanceProjection.fromBody(malformed, false));
  }

  @Test
  void rejectsTrailingCborAndGovernanceUnderPreConwaySemantics() {
    byte[] empty = new CborWriter().writeMapHeader(0).toByteArray();
    assertEquals(
        java.util.List.of(),
        LedgerGovernanceProjection.fromBody(
                empty, true, LedgerStateEventProjection.BodyFormat.PRE_CONWAY)
            .proposals());

    byte[] governance =
        new CborWriter().writeMapHeader(1).writeUInt(19).writeMapHeader(0).toByteArray();
    assertThrows(
        IllegalArgumentException.class,
        () ->
            LedgerGovernanceProjection.fromBody(
                governance, true, LedgerStateEventProjection.BodyFormat.PRE_CONWAY));

    byte[] trailing = Arrays.copyOf(empty, empty.length + 1);
    trailing[trailing.length - 1] = (byte) 0xf6;
    assertThrows(
        IllegalArgumentException.class, () -> LedgerGovernanceProjection.fromBody(trailing, true));
  }

  @Test
  void projectedArraysAreOwnedAndEveryValueUsesContentEquality() {
    byte[] txId = filled(32, 0x10);
    byte[] actionTxId = filled(32, 0x11);
    byte[] voterHash = filled(28, 0x12);
    byte[] rewardAccount = filled(29, 0x13);
    byte[] update = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] guardrail = filled(28, 0x14);
    byte[] anchorHash = filled(32, 0x15);

    var actionId = new LedgerGovernanceProjection.ActionId(actionTxId, 2);
    var voter =
        new LedgerGovernanceProjection.Voter(LedgerGovernanceProjection.Role.CC_HOT_KEY, voterHash);
    var anchor = new LedgerStateEventProjection.Anchor("https://a", anchorHash);
    var action =
        new LedgerGovernanceProjection.ParameterChange(
            Optional.of(actionId), update, Optional.of(guardrail));
    var proposal =
        new LedgerGovernanceProjection.Proposal(
            actionId, 7, rewardAccount, action, Optional.of(anchor));
    var vote =
        new LedgerGovernanceProjection.VotingProcedure(
            voter, actionId, LedgerGovernanceProjection.Vote.YES, Optional.of(anchor));
    var projected =
        new LedgerGovernanceProjection.TransactionGovernance(
            txId,
            java.util.List.of(proposal),
            java.util.List.of(vote),
            java.util.List.of(new LedgerGovernanceProjection.ProposalAnchor(actionId, anchor)));

    txId[0] = 0;
    actionTxId[0] = 0;
    voterHash[0] = 0;
    rewardAccount[0] = 0;
    update[0] = 0;
    guardrail[0] = 0;
    anchorHash[0] = 0;
    assertEquals((byte) 0x10, projected.txId()[0]);
    assertEquals((byte) 0x11, projected.proposals().getFirst().id().txId()[0]);
    assertEquals((byte) 0x12, projected.votes().getFirst().voter().hash()[0]);
    assertEquals((byte) 0x13, projected.proposals().getFirst().rewardAccount()[0]);
    assertFalse(
        Arrays.equals(
            new byte[] {0},
            ((LedgerGovernanceProjection.ParameterChange) action).protocolParameterUpdate()));
    assertEquals(
        (byte) 0x14,
        ((LedgerGovernanceProjection.ParameterChange) action)
            .guardrailScriptHash()
            .orElseThrow()[0]);
    assertEquals((byte) 0x15, anchor.hash()[0]);

    projected.txId()[0] = 0;
    projected.proposals().getFirst().id().txId()[0] = 0;
    projected.votes().getFirst().voter().hash()[0] = 0;
    projected.proposals().getFirst().rewardAccount()[0] = 0;
    ((LedgerGovernanceProjection.ParameterChange) action).protocolParameterUpdate()[0] = 0;
    ((LedgerGovernanceProjection.ParameterChange) action).guardrailScriptHash().orElseThrow()[0] =
        0;

    var same =
        new LedgerGovernanceProjection.TransactionGovernance(
            filled(32, 0x10),
            java.util.List.of(
                new LedgerGovernanceProjection.Proposal(
                    new LedgerGovernanceProjection.ActionId(filled(32, 0x11), 2),
                    7,
                    filled(29, 0x13),
                    new LedgerGovernanceProjection.ParameterChange(
                        Optional.of(new LedgerGovernanceProjection.ActionId(filled(32, 0x11), 2)),
                        new CborWriter().writeMapHeader(0).toByteArray(),
                        Optional.of(filled(28, 0x14))),
                    Optional.of(
                        new LedgerStateEventProjection.Anchor("https://a", filled(32, 0x15))))),
            java.util.List.of(
                new LedgerGovernanceProjection.VotingProcedure(
                    new LedgerGovernanceProjection.Voter(
                        LedgerGovernanceProjection.Role.CC_HOT_KEY, filled(28, 0x12)),
                    new LedgerGovernanceProjection.ActionId(filled(32, 0x11), 2),
                    LedgerGovernanceProjection.Vote.YES,
                    Optional.of(
                        new LedgerStateEventProjection.Anchor("https://a", filled(32, 0x15))))),
            java.util.List.of(
                new LedgerGovernanceProjection.ProposalAnchor(
                    new LedgerGovernanceProjection.ActionId(filled(32, 0x11), 2),
                    new LedgerStateEventProjection.Anchor("https://a", filled(32, 0x15)))));
    assertEquals(same, projected);
    assertEquals(same.hashCode(), projected.hashCode());
  }

  @Test
  void publicAbiContainsOnlyJdkAndOwnerNeutralApiTypes() {
    for (Class<?> type : LedgerGovernanceProjection.class.getDeclaredClasses()) {
      for (Method method : type.getDeclaredMethods()) {
        if (Modifier.isPublic(method.getModifiers())) {
          assertOwnerNeutral(method.getGenericReturnType().getTypeName(), method.toString());
          for (var parameter : method.getGenericParameterTypes()) {
            assertOwnerNeutral(parameter.getTypeName(), method.toString());
          }
        }
      }
    }
    for (Method method : LedgerGovernanceProjection.class.getDeclaredMethods()) {
      if (Modifier.isPublic(method.getModifiers())) {
        assertOwnerNeutral(method.getGenericReturnType().getTypeName(), method.toString());
        for (var parameter : method.getGenericParameterTypes()) {
          assertOwnerNeutral(parameter.getTypeName(), method.toString());
        }
      }
    }
  }

  private static void assertOwnerNeutral(String signature, String method) {
    String internalPrefix = "com.zw3rk.bean.ledger.conway.";
    String apiPrefix = "com.zw3rk.bean.ledger.conway.api.";
    String withoutApiTypes = signature.replace(apiPrefix, "");
    assertFalse(
        withoutApiTypes.contains(internalPrefix),
        () -> "public governance projection leaks an internal ledger type through " + method);
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
