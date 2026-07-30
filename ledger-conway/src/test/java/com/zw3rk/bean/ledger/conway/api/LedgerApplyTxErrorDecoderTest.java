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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.HardForkApplyTxErrCodec;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Contract tests for the owner-neutral transaction-rejection decoder. */
final class LedgerApplyTxErrorDecoderTest {

  @Test
  void decodesInputsValuesAndGovernanceWithoutLeakingMutableLedgerObjects() {
    byte[] txId = filled(32, 0x11);
    LedgerApplyTxErrorDecoder.BadInputsUtxo badInputs =
        assertInstanceOf(
            LedgerApplyTxErrorDecoder.BadInputsUtxo.class,
            decode(
                new ConwayApplyTxErr.BadInputsUtxo(
                    List.of(new Transaction.Input(txId, 7)))));
    mutate(txId);
    mutate(badInputs.inputs().getFirst().txId());
    assertArrayEquals(filled(32, 0x11), badInputs.inputs().getFirst().txId());
    assertEquals(7, badInputs.inputs().getFirst().index());

    byte[] policy = filled(28, 0x22);
    byte[] name = new byte[] {0x33};
    MultiAsset assets =
        new MultiAsset(
            Map.of(new AssetId(policy, name), BigInteger.ONE.shiftLeft(70).negate()));
    LedgerApplyTxErrorDecoder.ValueNotConserved mismatch =
        assertInstanceOf(
            LedgerApplyTxErrorDecoder.ValueNotConserved.class,
            decode(new ConwayApplyTxErr.ValueNotConserved(5, assets, 4, MultiAsset.EMPTY)));
    mutate(policy);
    mutate(name);
    mutate(mismatch.consumed().assets().getFirst().policyId());
    assertArrayEquals(filled(28, 0x22), mismatch.consumed().assets().getFirst().policyId());
    assertArrayEquals(new byte[] {0x33}, mismatch.consumed().assets().getFirst().assetName());
    assertEquals(BigInteger.ONE.shiftLeft(70).negate(), mismatch.consumed().assets().getFirst().quantity());

    byte[] voterHash = filled(28, 0x44);
    LedgerApplyTxErrorDecoder.VotersDoNotExist voters =
        assertInstanceOf(
            LedgerApplyTxErrorDecoder.VotersDoNotExist.class,
            decode(
                new ConwayApplyTxErr.VotersDoNotExist(
                    List.of(new ConwayApplyTxErr.Voter(2, voterHash)))));
    mutate(voterHash);
    mutate(voters.voters().getFirst().hash().value());
    assertArrayEquals(filled(28, 0x44), voters.voters().getFirst().hash().value());
  }

  @Test
  void decodesCopiedOutputsAndReturnsEmptyForMalformedWire() {
    byte[] address = filled(29, 0x55);
    ConwayApplyTxErr.OutputTooBig.Output rawOutput =
        new ConwayApplyTxErr.OutputTooBig.Output(address, 2_000_000, MultiAsset.EMPTY);
    LedgerApplyTxErrorDecoder.BabbageOutputTooSmall failure =
        assertInstanceOf(
            LedgerApplyTxErrorDecoder.BabbageOutputTooSmall.class,
            decode(
                new ConwayApplyTxErr.BabbageOutputTooSmall(
                    List.of(new ConwayApplyTxErr.BabbageOutputTooSmall.Entry(rawOutput, 1_000_000)))));
    mutate(address);
    mutate(failure.entries().getFirst().output().address());
    assertArrayEquals(filled(29, 0x55), failure.entries().getFirst().output().address());
    assertEquals(2_000_000, failure.entries().getFirst().output().value().lovelace());
    assertEquals(1_000_000, failure.entries().getFirst().minimumRequired());

    assertTrue(LedgerApplyTxErrorDecoder.decodeFirst(new byte[0]).isEmpty());
    assertTrue(
        LedgerApplyTxErrorDecoder.decodeFirst(
                HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.InputSetEmpty()))
            .isPresent());
  }

  @Test
  void everyPublicSignatureIsOwnerNeutral() {
    Set<String> rejected =
        Set.of(
            "com.zw3rk.bean.ledger.conway.AssetId",
            "com.zw3rk.bean.ledger.conway.ConwayApplyTxErr",
            "com.zw3rk.bean.ledger.conway.HardForkApplyTxErrCodec",
            "com.zw3rk.bean.ledger.conway.MultiAsset",
            "com.zw3rk.bean.ledger.conway.Transaction");
    ArrayDeque<Class<?>> pending = new ArrayDeque<>();
    pending.add(LedgerApplyTxErrorDecoder.class);
    pending.add(LedgerApplyTxErrorProjection.class);
    while (!pending.isEmpty()) {
      Class<?> type = pending.removeFirst();
      pending.addAll(Arrays.asList(type.getDeclaredClasses()));
      if (!Modifier.isPublic(type.getModifiers())) {
        continue;
      }
      for (Method method : type.getDeclaredMethods()) {
        if (Modifier.isPublic(method.getModifiers())) {
          assertNeutral(method.toGenericString(), rejected);
        }
      }
      for (Constructor<?> constructor : type.getDeclaredConstructors()) {
        if (Modifier.isPublic(constructor.getModifiers())) {
          assertNeutral(constructor.toGenericString(), rejected);
        }
      }
    }
  }

  private static LedgerApplyTxErrorDecoder.Failure decode(ConwayApplyTxErr failure) {
    return LedgerApplyTxErrorDecoder.decodeFirst(HardForkApplyTxErrCodec.encode(failure))
        .orElseThrow();
  }

  private static void assertNeutral(String signature, Set<String> rejected) {
    for (String type : rejected) {
      assertFalse(signature.contains(type), () -> "private ledger type leaked: " + signature);
    }
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static void mutate(byte[] bytes) {
    bytes[0] ^= 1;
  }
}
