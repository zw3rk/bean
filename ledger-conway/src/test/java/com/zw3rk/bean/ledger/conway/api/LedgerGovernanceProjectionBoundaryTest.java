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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Fail-closed and value-semantics tests for the governance owner boundary. */
final class LedgerGovernanceProjectionBoundaryTest {

  @Test
  void phaseTwoInvalidBodyIsStillStrictlyDecodedBeforeReturningEmptyGovernance() {
    byte[] valid =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0) // inputs
            .writeArrayHeader(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2) // fee
            .writeUInt(0)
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
            .writeMapHeader(4)
            .writeUInt(0) // inputs
            .writeArrayHeader(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2) // fee
            .writeUInt(0)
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
    // The minimal body: only the required keys 0 (inputs), 1 (outputs) and 2 (fee).
    byte[] empty =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    assertEquals(
        java.util.List.of(),
        LedgerGovernanceProjection.fromBody(
                empty, true, LedgerStateEventProjection.BodyFormat.PRE_CONWAY)
            .proposals());

    byte[] governance =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(19)
            .writeMapHeader(0)
            .toByteArray();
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
  void rejectsUnsignedGovernanceDiscriminantsThatWouldAliasAfterIntNarrowing() {
    byte[] highBodyKey =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0x1_0000_0014L)
            .writeArrayHeader(0)
            .toByteArray();
    assertThrows(
        IllegalStateException.class, () -> LedgerGovernanceProjection.fromBody(highBodyKey, true));

    byte[] highVote =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(19)
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(filled(28, 0x41))
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x42))
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0x1_0000_0001L)
            .writeNull()
            .toByteArray();
    assertThrows(
        IllegalStateException.class, () -> LedgerGovernanceProjection.fromBody(highVote, true));

    byte[] highActionTag =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(20)
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(5)
            .writeBytes(filled(29, 0x43))
            .writeArrayHeader(1)
            .writeUInt(0x1_0000_0006L)
            .writeNull()
            .toByteArray();
    assertThrows(
        IllegalStateException.class,
        () -> LedgerGovernanceProjection.fromBody(highActionTag, true));
  }

  @Test
  void rejectsOutOfRangeActionIndexEvenForPhaseTwoInvalidAndRejectsHighVoterRole() {
    byte[] highActionIndex =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(19)
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(filled(28, 0x51))
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x52))
            .writeUInt(65_536)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeNull()
            .toByteArray();
    assertThrows(
        IllegalStateException.class,
        () -> LedgerGovernanceProjection.fromBody(highActionIndex, false));

    byte[] highRole =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(19)
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0x1_0000_0000L)
            .writeBytes(filled(28, 0x53))
            .writeMapHeader(0)
            .toByteArray();
    assertThrows(
        IllegalStateException.class, () -> LedgerGovernanceProjection.fromBody(highRole, true));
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
        new LedgerGovernanceProjection.VoteRecord(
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
                new LedgerGovernanceProjection.VoteRecord(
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
  void publicValuesRejectOutOfRangeUnsignedWireValues() {
    var actionId = new LedgerGovernanceProjection.ActionId(filled(32, 0x31), 0);
    var action = new LedgerGovernanceProjection.InfoAction();
    var credential = new LedgerStateEventProjection.Credential(false, filled(28, 0x32));

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new LedgerGovernanceProjection.Proposal(
                actionId, -1, filled(29, 0x33), action, Optional.empty()));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LedgerGovernanceProjection.Withdrawal(filled(29, 0x34), -1));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LedgerGovernanceProjection.CommitteeMember(credential, -1));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LedgerGovernanceProjection.ProtocolVersion(-1, 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LedgerGovernanceProjection.ProtocolVersion(0, -1));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LedgerGovernanceProjection.Rational(BigInteger.valueOf(-1), BigInteger.ONE));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LedgerGovernanceProjection.Rational(BigInteger.ZERO, BigInteger.ZERO));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LedgerGovernanceProjection.Rational(BigInteger.TWO, BigInteger.ONE));
    BigInteger aboveMaxWord64 = BigInteger.ONE.shiftLeft(64);
    assertThrows(
        IllegalArgumentException.class,
        () -> new LedgerGovernanceProjection.Rational(aboveMaxWord64, aboveMaxWord64));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LedgerGovernanceProjection.Rational(BigInteger.ZERO, aboveMaxWord64));
  }

  @Test
  void publicAbiContainsOnlyJdkAndOwnerNeutralApiTypes() {
    List<Class<?>> publicSurface = new java.util.ArrayList<>();
    publicSurface.add(LedgerGovernanceProjection.class);
    publicSurface.addAll(Arrays.asList(LedgerGovernanceProjection.class.getDeclaredClasses()));
    for (Class<?> type : publicSurface) {
      for (Method method : type.getDeclaredMethods()) {
        if (Modifier.isPublic(method.getModifiers())) {
          assertOwnerNeutral(method.getGenericReturnType(), method.toString());
          for (var parameter : method.getGenericParameterTypes()) {
            assertOwnerNeutral(parameter, method.toString());
          }
        }
      }
      for (var constructor : type.getDeclaredConstructors()) {
        if (Modifier.isPublic(constructor.getModifiers())) {
          for (var parameter : constructor.getGenericParameterTypes()) {
            assertOwnerNeutral(parameter, constructor.toString());
          }
        }
      }
      if (type.isRecord()) {
        for (var component : type.getRecordComponents()) {
          assertOwnerNeutral(component.getGenericType(), component.toString());
        }
      }
    }
  }

  private static void assertOwnerNeutral(Type type, String origin) {
    switch (type) {
      case Class<?> clazz -> {
        String name = clazz.getName();
        if (clazz.isArray()) {
          assertOwnerNeutral(clazz.getComponentType(), origin);
        } else {
          assertTrue(
              clazz.isPrimitive()
                  || name.startsWith("java.")
                  || name.startsWith("com.zw3rk.bean.ledger.conway.api."),
              () -> "unsupported public governance type " + name + " through " + origin);
        }
      }
      case ParameterizedType parameterized -> {
        assertOwnerNeutral(parameterized.getRawType(), origin);
        if (parameterized.getOwnerType() != null) {
          assertOwnerNeutral(parameterized.getOwnerType(), origin);
        }
        for (Type argument : parameterized.getActualTypeArguments()) {
          assertOwnerNeutral(argument, origin);
        }
      }
      case GenericArrayType array -> assertOwnerNeutral(array.getGenericComponentType(), origin);
      case WildcardType wildcard -> {
        for (Type bound : wildcard.getLowerBounds()) {
          assertOwnerNeutral(bound, origin);
        }
        for (Type bound : wildcard.getUpperBounds()) {
          assertOwnerNeutral(bound, origin);
        }
      }
      case TypeVariable<?> variable -> {
        for (Type bound : variable.getBounds()) {
          assertOwnerNeutral(bound, origin);
        }
      }
      default -> throw new AssertionError("unhandled reflection type " + type);
    }
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
