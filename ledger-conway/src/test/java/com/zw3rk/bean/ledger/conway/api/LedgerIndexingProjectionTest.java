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
import java.lang.foreign.ValueLayout;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Adversarial contract tests for the immutable, owner-neutral indexing projection. */
final class LedgerIndexingProjectionTest {

  private static final byte[] INPUT_A = filled(32, 0x11);
  private static final byte[] INPUT_B = filled(32, 0x22);
  private static final byte[] COLLATERAL = filled(32, 0x33);
  private static final byte[] ADDRESS = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x41);
  private static final byte[] COLLATERAL_ADDRESS = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x40);
  private static final byte[] STAKE_KEY = filled(28, 0x51);
  private static final byte[] POOL_ID = filled(28, 0x52);
  private static final byte[] POLICY_A = filled(28, 0x61);
  private static final byte[] POLICY_B = filled(28, 0x62);
  private static final byte[] NATIVE_KEY = filled(28, 0x71);
  private static final byte[] ASSET_A = new byte[] {0x01};
  private static final byte[] ASSET_B = new byte[] {0x02};
  private static final byte[] PLUTUS_V1 = new byte[] {0x01, 0x11};
  private static final byte[] PLUTUS_V2 = new byte[] {0x02, 0x22};
  private static final byte[] PLUTUS_V3 = new byte[] {0x03, 0x33};
  private static final byte[] SPEND_A = new CborWriter().writeUInt(101).toByteArray();
  private static final byte[] SPEND_B = new CborWriter().writeUInt(202).toByteArray();
  private static final byte[] MINT_REDEEMER = new CborWriter().writeUInt(303).toByteArray();
  private static final byte[] WITNESS_DATUM =
      new CborWriter().writeArrayHeader(2).writeUInt(1).writeUInt(2).toByteArray();
  private static final byte[] INLINE_DATUM =
      new CborWriter().writeMapHeader(1).writeUInt(7).writeUInt(8).toByteArray();
  private static final byte[] DATUM_HASH = filled(32, 0x72);
  private static final byte[] NATIVE_SCRIPT =
      new CborWriter().writeArrayHeader(2).writeUInt(0).writeBytes(NATIVE_KEY).toByteArray();
  private static final BigInteger LARGE_MINT = BigInteger.valueOf(Long.MAX_VALUE);

  @Test
  void validEffectsUseLedgerInputOrderAndPreserveEveryArtifactAndScriptLanguage() {
    byte[] body = validBody();
    byte[] witnesses = richWitnesses();
    byte[] auxiliary =
        new CborWriter().writeMapHeader(1).writeUInt(7).writeText("exact").toByteArray();

    LedgerIndexingProjection.IndexingView view =
        LedgerIndexingProjection.fromStandalone(standalone(body, witnesses, true, auxiliary));

    assertArrayEquals(Blake2b.hash256(body), view.transaction().txId());
    assertArrayEquals(body, view.transaction().components().bodyCbor());
    assertArrayEquals(witnesses, view.transaction().components().witnessSetCbor());
    assertArrayEquals(auxiliary, view.transaction().components().auxiliaryDataCbor());
    assertTrue(view.transaction().phase2Valid());

    List<LedgerIndexingProjection.Spend> spends = view.effects().spends();
    assertEquals(2, spends.size());
    assertArrayEquals(
        INPUT_A, spends.get(0).input().txId(), "redeemer pointers use ledger TxIn ordering");
    assertArrayEquals(INPUT_B, spends.get(1).input().txId());
    assertArrayEquals(SPEND_A, spends.get(0).redeemer().orElseThrow().cbor());
    assertArrayEquals(SPEND_B, spends.get(1).redeemer().orElseThrow().cbor());

    List<LedgerIndexingProjection.CreatedOutput> outputs = view.effects().createdOutputs();
    assertEquals(4, outputs.size());
    for (int i = 0; i < outputs.size(); i++) {
      assertEquals(i, outputs.get(i).index());
    }
    LedgerIndexingProjection.Output first = outputs.get(0).output();
    assertArrayEquals(ADDRESS, first.address());
    LedgerIndexingProjection.InlineDatum inline =
        (LedgerIndexingProjection.InlineDatum) first.datum().orElseThrow();
    assertArrayEquals(INLINE_DATUM, inline.cbor());
    assertArrayEquals(Blake2b.hash256(INLINE_DATUM), inline.hash());
    LedgerIndexingProjection.DatumHash datumHash =
        (LedgerIndexingProjection.DatumHash) outputs.get(1).output().datum().orElseThrow();
    assertArrayEquals(DATUM_HASH, datumHash.hash());

    assertScript(
        outputs.get(0).output().referenceScript().orElseThrow(),
        LedgerIndexingProjection.ScriptLanguage.NATIVE,
        NATIVE_SCRIPT);
    assertScript(
        outputs.get(1).output().referenceScript().orElseThrow(),
        LedgerIndexingProjection.ScriptLanguage.PLUTUS_V1,
        PLUTUS_V1);
    assertScript(
        outputs.get(2).output().referenceScript().orElseThrow(),
        LedgerIndexingProjection.ScriptLanguage.PLUTUS_V2,
        PLUTUS_V2);
    assertScript(
        outputs.get(3).output().referenceScript().orElseThrow(),
        LedgerIndexingProjection.ScriptLanguage.PLUTUS_V3,
        PLUTUS_V3);

    List<LedgerTransactionProjection.Asset> mint = view.effects().mint();
    assertEquals(2, mint.size());
    assertArrayEquals(POLICY_A, mint.get(0).policyId(), "mint order is policy/name order");
    assertEquals(LARGE_MINT, mint.get(0).quantity());
    assertArrayEquals(POLICY_B, mint.get(1).policyId());
    assertEquals(BigInteger.valueOf(-7), mint.get(1).quantity());
    assertEquals(4, view.declared().outputs().size());
    assertTrue(view.declared().collateralReturn().isEmpty());
    assertEquals(mint, view.declared().mint());

    assertEquals(2, view.effects().stakeChanges().size());
    assertEquals(
        LedgerIndexingProjection.StakeChangeKind.REGISTER,
        view.effects().stakeChanges().get(0).kind());
    assertEquals(
        LedgerIndexingProjection.StakeChangeKind.DELEGATE,
        view.effects().stakeChanges().get(1).kind());
    assertArrayEquals(STAKE_KEY, view.effects().stakeChanges().get(1).credential().hash());
    assertArrayEquals(POOL_ID, view.effects().stakeChanges().get(1).pool().orElseThrow().id());

    assertEquals(1, view.artifacts().datums().size());
    assertArrayEquals(WITNESS_DATUM, view.artifacts().datums().get(0).cbor());
    assertArrayEquals(Blake2b.hash256(WITNESS_DATUM), view.artifacts().datums().get(0).hash());
    assertEquals(4, view.artifacts().scripts().size());
    assertScript(
        view.artifacts().scripts().get(0),
        LedgerIndexingProjection.ScriptLanguage.NATIVE,
        NATIVE_SCRIPT);
    assertScript(
        view.artifacts().scripts().get(1),
        LedgerIndexingProjection.ScriptLanguage.PLUTUS_V1,
        PLUTUS_V1);
    assertScript(
        view.artifacts().scripts().get(2),
        LedgerIndexingProjection.ScriptLanguage.PLUTUS_V2,
        PLUTUS_V2);
    assertScript(
        view.artifacts().scripts().get(3),
        LedgerIndexingProjection.ScriptLanguage.PLUTUS_V3,
        PLUTUS_V3);

    assertEquals(3, view.artifacts().redeemers().size());
    LedgerIndexingProjection.Redeemer mintRedeemer = view.artifacts().redeemers().get(2);
    assertEquals(LedgerIndexingProjection.RedeemerPurpose.MINT, mintRedeemer.purpose());
    assertEquals(0, mintRedeemer.index());
    assertArrayEquals(MINT_REDEEMER, mintRedeemer.cbor());
    assertEquals(31, mintRedeemer.memory());
    assertEquals(32, mintRedeemer.steps());
  }

  @Test
  void rawComponentEntrySnapshotsExactBytesAndRejectsNonComponentInput() {
    byte[] body = validBody();
    byte[] witnesses = richWitnesses();
    byte[] auxiliary =
        new CborWriter().writeMapHeader(1).writeUInt(9).writeText("components").toByteArray();
    byte[] expectedBody = body.clone();
    byte[] expectedWitnesses = witnesses.clone();
    byte[] expectedAuxiliary = auxiliary.clone();

    LedgerIndexingProjection.IndexingView view =
        LedgerIndexingProjection.fromComponents(body, witnesses, true, auxiliary);
    mutate(body);
    mutate(witnesses);
    mutate(auxiliary);

    assertArrayEquals(expectedBody, view.transaction().components().bodyCbor());
    assertArrayEquals(expectedWitnesses, view.transaction().components().witnessSetCbor());
    assertArrayEquals(expectedAuxiliary, view.transaction().components().auxiliaryDataCbor());
    assertTrue(view.transaction().phase2Valid());
    assertEquals(2, view.effects().spends().size());
    assertEquals(4, view.artifacts().scripts().size());

    byte[] trailingBody = Arrays.copyOf(expectedBody, expectedBody.length + 1);
    trailingBody[trailingBody.length - 1] = (byte) 0xf6;
    assertThrows(
        RuntimeException.class,
        () ->
            LedgerIndexingProjection.fromComponents(
                trailingBody, expectedWitnesses, true, expectedAuxiliary));
    assertThrows(
        NullPointerException.class,
        () -> LedgerIndexingProjection.fromComponents(expectedBody, null, true, null));
  }

  @Test
  void projectedInlineDatumReadsThroughZeroCopyViewAndRedeemerLengthSkipsCopy() {
    byte[] body = validBody();
    byte[] witnesses = richWitnesses();
    byte[] auxiliary =
        new CborWriter().writeMapHeader(1).writeUInt(7).writeText("exact").toByteArray();
    LedgerIndexingProjection.IndexingView view =
        LedgerIndexingProjection.fromStandalone(standalone(body, witnesses, true, auxiliary));

    LedgerIndexingProjection.InlineDatum inline =
        (LedgerIndexingProjection.InlineDatum)
            view.effects().createdOutputs().get(0).output().datum().orElseThrow();
    assertEquals(INLINE_DATUM.length, inline.cborLength());
    assertTrue(inline.cborSegment().isReadOnly(), "the shared view must stay read-only");
    assertArrayEquals(INLINE_DATUM, inline.cborSegment().toArray(ValueLayout.JAVA_BYTE));
    byte[] direct = new byte[INLINE_DATUM.length];
    inline.copyCborTo(direct, 0);
    assertArrayEquals(INLINE_DATUM, direct);
    // The defensive-copy contract of cbor() is unchanged: mutating a returned copy stays
    // invisible through every other accessor.
    byte[] copy = inline.cbor();
    copy[0] ^= (byte) 0xFF;
    assertArrayEquals(INLINE_DATUM, inline.cbor());
    assertArrayEquals(INLINE_DATUM, inline.cborSegment().toArray(ValueLayout.JAVA_BYTE));

    LedgerIndexingProjection.Redeemer spend =
        view.effects().spends().get(0).redeemer().orElseThrow();
    assertEquals(SPEND_A.length, spend.cborLength());
    assertArrayEquals(SPEND_A, spend.cbor());
  }

  @Test
  void eraNeutralStandaloneAcceptsExactDijkstraAndConwayButRejectsOtherEnvelopes() {
    byte[] body = validBody();
    byte[] witnesses = richWitnesses();
    byte[] auxiliary =
        new CborWriter().writeMapHeader(1).writeUInt(9).writeText("era-neutral").toByteArray();
    byte[] conway = standalone(body, witnesses, true, auxiliary);
    byte[] dijkstra = dijkstraStandalone(body, witnesses, auxiliary);

    LedgerIndexingProjection.IndexingView conwayView =
        LedgerIndexingProjection.fromEraNeutralStandalone(conway);
    LedgerIndexingProjection.IndexingView dijkstraView =
        LedgerIndexingProjection.fromEraNeutralStandalone(dijkstra);

    assertArrayEquals(Blake2b.hash256(body), conwayView.transaction().txId());
    assertArrayEquals(conwayView.transaction().txId(), dijkstraView.transaction().txId());
    assertTrue(conwayView.transaction().phase2Valid());
    assertTrue(dijkstraView.transaction().phase2Valid());
    assertEquals(4, dijkstraView.declared().outputs().size());
    assertTrue(
        dijkstraView.declared().outputs().get(0).datum().orElseThrow()
            instanceof LedgerIndexingProjection.InlineDatum);
    assertTrue(
        dijkstraView.declared().outputs().get(1).datum().orElseThrow()
            instanceof LedgerIndexingProjection.DatumHash);
    assertTrue(dijkstraView.declared().outputs().get(2).datum().isEmpty());
    assertArrayEquals(auxiliary, dijkstraView.transaction().components().auxiliaryDataCbor());

    byte[] twoElements =
        new CborWriter()
            .writeArrayHeader(2)
            .writeEncoded(body)
            .writeEncoded(witnesses)
            .toByteArray();
    byte[] fiveElements =
        new CborWriter()
            .writeArrayHeader(5)
            .writeEncoded(body)
            .writeEncoded(witnesses)
            .writeBool(true)
            .writeNull()
            .writeNull()
            .toByteArray();
    byte[] trailing = Arrays.copyOf(dijkstra, dijkstra.length + 1);
    trailing[trailing.length - 1] = (byte) 0xf6;

    assertThrows(
        RuntimeException.class,
        () -> LedgerIndexingProjection.fromEraNeutralStandalone(twoElements));
    assertThrows(
        RuntimeException.class,
        () -> LedgerIndexingProjection.fromEraNeutralStandalone(fiveElements));
    assertThrows(
        RuntimeException.class, () -> LedgerIndexingProjection.fromEraNeutralStandalone(trailing));
  }

  @Test
  void phaseTwoInvalidTransactionAppliesOnlyCollateralButRetainsArtifacts() {
    byte[] body = invalidBody();
    byte[] witnesses = richWitnesses();
    byte[] auxiliary =
        new CborWriter().writeMapHeader(1).writeUInt(8).writeText("invalid").toByteArray();

    LedgerIndexingProjection.IndexingView view =
        LedgerIndexingProjection.fromStandalone(standalone(body, witnesses, false, auxiliary));

    assertFalse(view.transaction().phase2Valid());
    assertEquals(1, view.effects().spends().size());
    assertArrayEquals(COLLATERAL, view.effects().spends().get(0).input().txId());
    assertTrue(view.effects().spends().get(0).redeemer().isEmpty());
    assertEquals(1, view.effects().createdOutputs().size());
    assertEquals(
        1,
        view.effects().createdOutputs().get(0).index(),
        "collateral return follows the declared normal-output vector");
    assertArrayEquals(
        COLLATERAL_ADDRESS, view.effects().createdOutputs().get(0).output().address());
    assertTrue(view.effects().mint().isEmpty());
    assertTrue(view.effects().stakeChanges().isEmpty());
    assertEquals(
        1,
        view.declared().outputs().size(),
        "ordinary body outputs remain visible even when they do not apply");
    assertArrayEquals(ADDRESS, view.declared().outputs().getFirst().address());
    assertEquals(
        BigInteger.ONE,
        view.declared().mint().getFirst().quantity(),
        "declared mint remains visible independently of applied effects");
    LedgerIndexingProjection.Output collateralReturn =
        view.declared().collateralReturn().orElseThrow();
    assertArrayEquals(COLLATERAL_ADDRESS, collateralReturn.address());
    assertEquals(2_000_000, collateralReturn.value().lovelace());

    assertEquals(1, view.artifacts().datums().size());
    assertEquals(4, view.artifacts().scripts().size());
    assertEquals(3, view.artifacts().redeemers().size());
    assertArrayEquals(auxiliary, view.transaction().components().auxiliaryDataCbor());
  }

  @Test
  void blockProjectionIsOrderedImmutableAndFailsClosedWithTheBaseProjection() {
    byte[] first = validBody();
    byte[] second = invalidBody();
    byte[] witnesses = richWitnesses();

    List<LedgerIndexingProjection.IndexingView> projected =
        LedgerIndexingProjection.fromBlockSegments(
            List.of(
                array(first, second),
                array(witnesses, witnesses),
                new CborWriter().writeMapHeader(0).toByteArray(),
                new CborWriter().writeArrayHeader(1).writeUInt(1).toByteArray()));

    assertEquals(2, projected.size());
    assertTrue(projected.get(0).transaction().phase2Valid());
    assertFalse(projected.get(1).transaction().phase2Valid());
    assertThrows(UnsupportedOperationException.class, () -> projected.clear());

    assertThrows(
        RuntimeException.class,
        () ->
            LedgerIndexingProjection.fromBlockSegments(
                List.of(
                    array(first),
                    new CborWriter().writeArrayHeader(0).toByteArray(),
                    new CborWriter().writeMapHeader(0).toByteArray(),
                    new CborWriter().writeArrayHeader(0).toByteArray())));
    assertThrows(
        RuntimeException.class,
        () ->
            LedgerIndexingProjection.fromStandalone(
                Arrays.copyOf(
                    standalone(first, witnesses, true, null),
                    standalone(first, witnesses, true, null).length - 1)));
  }

  @Test
  void everyArrayAndCollectionIsDefensivelyImmutable() {
    LedgerIndexingProjection.IndexingView view =
        LedgerIndexingProjection.fromStandalone(
            standalone(validBody(), richWitnesses(), true, null));

    byte[] expectedTxId = view.transaction().txId();
    byte[] expectedInput = view.effects().spends().get(0).input().txId();
    byte[] expectedRedeemer = view.effects().spends().get(0).redeemer().orElseThrow().cbor();
    byte[] expectedAddress = view.effects().createdOutputs().get(0).output().address();
    LedgerIndexingProjection.InlineDatum inline =
        (LedgerIndexingProjection.InlineDatum)
            view.effects().createdOutputs().get(0).output().datum().orElseThrow();
    byte[] expectedInline = inline.cbor();
    LedgerIndexingProjection.Script reference =
        view.effects().createdOutputs().get(0).output().referenceScript().orElseThrow();
    byte[] expectedReference = reference.cbor();
    byte[] expectedReferenceHash =
        view.effects().createdOutputs().get(0).output().referenceScriptHash();
    byte[] expectedWitnessDatum = view.artifacts().datums().get(0).cbor();
    byte[] expectedWitnessScript = view.artifacts().scripts().get(0).cbor();
    byte[] expectedStake = view.effects().stakeChanges().get(0).credential().hash();
    byte[] expectedPool = view.effects().stakeChanges().get(1).pool().orElseThrow().id();

    mutate(view.transaction().txId());
    mutate(view.effects().spends().get(0).input().txId());
    mutate(view.effects().spends().get(0).redeemer().orElseThrow().cbor());
    mutate(view.effects().createdOutputs().get(0).output().address());
    mutate(inline.cbor());
    mutate(inline.hash());
    mutate(reference.cbor());
    mutate(reference.hash());
    mutate(view.effects().createdOutputs().get(0).output().referenceScriptHash());
    mutate(view.artifacts().datums().get(0).cbor());
    mutate(view.artifacts().scripts().get(0).cbor());
    mutate(view.effects().stakeChanges().get(0).credential().hash());
    mutate(view.effects().stakeChanges().get(1).pool().orElseThrow().id());

    assertArrayEquals(expectedTxId, view.transaction().txId());
    assertArrayEquals(expectedInput, view.effects().spends().get(0).input().txId());
    assertArrayEquals(
        expectedRedeemer, view.effects().spends().get(0).redeemer().orElseThrow().cbor());
    assertArrayEquals(expectedAddress, view.effects().createdOutputs().get(0).output().address());
    assertArrayEquals(expectedInline, inline.cbor());
    assertArrayEquals(expectedReference, reference.cbor());
    assertArrayEquals(
        expectedReferenceHash,
        view.effects().createdOutputs().get(0).output().referenceScriptHash());
    assertArrayEquals(expectedWitnessDatum, view.artifacts().datums().get(0).cbor());
    assertArrayEquals(expectedWitnessScript, view.artifacts().scripts().get(0).cbor());
    assertArrayEquals(expectedStake, view.effects().stakeChanges().get(0).credential().hash());
    assertArrayEquals(expectedPool, view.effects().stakeChanges().get(1).pool().orElseThrow().id());

    List<List<?>> immutable =
        List.of(
            view.effects().spends(),
            view.effects().createdOutputs(),
            view.effects().mint(),
            view.effects().stakeChanges(),
            view.declared().outputs(),
            view.declared().mint(),
            view.artifacts().datums(),
            view.artifacts().scripts(),
            view.artifacts().redeemers());
    for (List<?> values : immutable) {
      assertThrows(UnsupportedOperationException.class, () -> clear(values));
    }
  }

  @Test
  void publicProjectionResultsContainNoPrivateLedgerModelType() {
    String rejectedPrefix = "com.zw3rk.bean.ledger.conway.";
    String allowedPrefix = "com.zw3rk.bean.ledger.conway.api.";
    List<Class<?>> apiTypes =
        List.of(
            LedgerIndexingProjection.class,
            LedgerIndexingProjection.ProjectableTransaction.class,
            LedgerIndexingProjection.IndexingView.class,
            LedgerIndexingProjection.BodyFacts.class,
            LedgerIndexingProjection.Withdrawal.class,
            LedgerIndexingProjection.DeclaredBody.class,
            LedgerIndexingProjection.AppliedEffects.class,
            LedgerIndexingProjection.WitnessArtifacts.class,
            LedgerIndexingProjection.Spend.class,
            LedgerIndexingProjection.CreatedOutput.class,
            LedgerIndexingProjection.Output.class,
            LedgerIndexingProjection.OutputDatum.class,
            LedgerIndexingProjection.DatumHash.class,
            LedgerIndexingProjection.InlineDatum.class,
            LedgerIndexingProjection.Datum.class,
            LedgerIndexingProjection.Script.class,
            LedgerIndexingProjection.Redeemer.class,
            LedgerIndexingProjection.Credential.class,
            LedgerIndexingProjection.Pool.class,
            LedgerIndexingProjection.StakeChange.class);

    for (Class<?> apiType : apiTypes) {
      for (Method method : apiType.getDeclaredMethods()) {
        if (Modifier.isPublic(method.getModifiers())) {
          assertOwnerNeutral(method.toGenericString(), rejectedPrefix, allowedPrefix);
        }
      }
      for (Constructor<?> constructor : apiType.getDeclaredConstructors()) {
        if (Modifier.isPublic(constructor.getModifiers())) {
          assertOwnerNeutral(constructor.toGenericString(), rejectedPrefix, allowedPrefix);
        }
      }
    }
  }

  @Test
  void historicalValueOnlyRetainsAuthoritativeByronFactsDefensively() {
    byte[] transactionId = filled(32, 0x71);
    byte[] inputId = filled(32, 0x72);
    byte[] address = filled(43, 0x73);
    LedgerIndexingProjection.IndexingView view =
        LedgerIndexingProjection.historicalValueOnly(
            transactionId,
            List.of(new LedgerTransactionProjection.Input(inputId, 4)),
            List.of(
                new LedgerTransactionProjection.Output(
                    address, new LedgerTransactionProjection.Value(9_000_000, List.of()))));

    transactionId[0] = 0;
    inputId[0] = 0;
    address[0] = 0;
    assertEquals(0x71, Byte.toUnsignedInt(view.transaction().txId()[0]));
    assertEquals(0x72, Byte.toUnsignedInt(view.transaction().inputs().getFirst().txId()[0]));
    assertEquals(0x73, Byte.toUnsignedInt(view.declared().outputs().getFirst().address()[0]));
    assertEquals(9_000_000, view.transaction().outputs().getFirst().value().lovelace());
    assertTrue(view.transaction().phase2Valid());
    assertEquals(1, view.effects().spends().size());
    assertEquals(1, view.effects().createdOutputs().size());
    assertEquals(LedgerIndexingProjection.BodyFacts.EMPTY, view.bodyFacts());
  }

  @Test
  void createdOutputRetainsExactCborDefensively() {
    byte[] exactOutput = output(ADDRESS, 4_000_000, INLINE_DATUM, 0, NATIVE_SCRIPT);
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(exactOutput)
            .writeUInt(2)
            .writeUInt(170_000)
            .toByteArray();
    LedgerIndexingProjection.Output created =
        LedgerIndexingProjection.fromStandalone(
                standalone(body, new CborWriter().writeMapHeader(0).toByteArray(), true, null))
            .effects()
            .createdOutputs()
            .getFirst()
            .output();

    assertArrayEquals(exactOutput, created.exactCbor());
    mutate(created.exactCbor());
    assertArrayEquals(exactOutput, created.exactCbor());
  }

  private static byte[] validBody() {
    return new CborWriter()
        .writeMapHeader(5)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(2)
        .writeArrayHeader(2)
        .writeBytes(INPUT_B)
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeBytes(INPUT_A)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(4)
        .writeEncoded(output(ADDRESS, 4_000_000, INLINE_DATUM, 0, NATIVE_SCRIPT))
        .writeEncoded(outputWithDatumHash(ADDRESS, 3_000_000, DATUM_HASH, 1, PLUTUS_V1))
        .writeEncoded(output(ADDRESS, 2_000_000, null, 2, PLUTUS_V2))
        .writeEncoded(output(ADDRESS, 1_000_000, null, 3, PLUTUS_V3))
        .writeUInt(2)
        .writeUInt(170_000)
        .writeUInt(4)
        .writeArrayHeader(2)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeEncoded(credential(false, STAKE_KEY))
        .writeArrayHeader(3)
        .writeUInt(2)
        .writeEncoded(credential(false, STAKE_KEY))
        .writeBytes(POOL_ID)
        .writeUInt(9)
        .writeMapHeader(2)
        .writeBytes(POLICY_B)
        .writeMapHeader(1)
        .writeBytes(ASSET_B)
        .writeInteger(BigInteger.valueOf(-7))
        .writeBytes(POLICY_A)
        .writeMapHeader(1)
        .writeBytes(ASSET_A)
        .writeInteger(LARGE_MINT)
        .toByteArray();
  }

  private static byte[] invalidBody() {
    return new CborWriter()
        .writeMapHeader(9)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(INPUT_A)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(output(ADDRESS, 4_000_000, null, -1, null))
        .writeUInt(2)
        .writeUInt(170_000)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeEncoded(credential(false, STAKE_KEY))
        .writeUInt(9)
        .writeMapHeader(1)
        .writeBytes(POLICY_A)
        .writeMapHeader(1)
        .writeBytes(ASSET_A)
        .writeInteger(BigInteger.ONE)
        .writeUInt(13)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(COLLATERAL)
        .writeUInt(3)
        .writeUInt(16)
        .writeEncoded(output(COLLATERAL_ADDRESS, 2_000_000, null, 3, PLUTUS_V3))
        .writeUInt(17)
        .writeUInt(2_000_000)
        .writeUInt(22)
        .writeUInt(1)
        .toByteArray();
  }

  private static byte[] richWitnesses() {
    return new CborWriter()
        .writeMapHeader(6)
        .writeUInt(1)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeEncoded(NATIVE_SCRIPT)
        .writeUInt(3)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeBytes(PLUTUS_V1)
        .writeUInt(4)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeEncoded(WITNESS_DATUM)
        .writeUInt(5)
        .writeMapHeader(3)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeEncoded(SPEND_A)
        .writeArrayHeader(2)
        .writeUInt(11)
        .writeUInt(12)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeEncoded(SPEND_B)
        .writeArrayHeader(2)
        .writeUInt(21)
        .writeUInt(22)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeEncoded(MINT_REDEEMER)
        .writeArrayHeader(2)
        .writeUInt(31)
        .writeUInt(32)
        .writeUInt(6)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeBytes(PLUTUS_V2)
        .writeUInt(7)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeBytes(PLUTUS_V3)
        .toByteArray();
  }

  private static byte[] output(
      byte[] address, long lovelace, byte[] datum, int scriptType, byte[] script) {
    int entries = 2 + (datum == null ? 0 : 1) + (scriptType < 0 ? 0 : 1);
    CborWriter writer =
        new CborWriter()
            .writeMapHeader(entries)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(lovelace);
    if (datum != null) {
      writer.writeUInt(2).writeArrayHeader(2).writeUInt(1).writeTag(24).writeBytes(datum);
    }
    if (scriptType >= 0) {
      CborWriter encoded = new CborWriter().writeArrayHeader(2).writeUInt(scriptType);
      if (scriptType == 0) {
        encoded.writeEncoded(script);
      } else {
        encoded.writeBytes(script);
      }
      writer.writeUInt(3).writeTag(24).writeBytes(encoded.toByteArray());
    }
    return writer.toByteArray();
  }

  private static byte[] outputWithDatumHash(
      byte[] address, long lovelace, byte[] datumHash, int scriptType, byte[] script) {
    CborWriter encoded =
        new CborWriter().writeArrayHeader(2).writeUInt(scriptType).writeBytes(script);
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(lovelace)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(datumHash)
        .writeUInt(3)
        .writeTag(24)
        .writeBytes(encoded.toByteArray())
        .toByteArray();
  }

  private static byte[] credential(boolean script, byte[] hash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(script ? 1 : 0)
        .writeBytes(hash)
        .toByteArray();
  }

  private static byte[] standalone(byte[] body, byte[] witnesses, boolean valid, byte[] auxiliary) {
    CborWriter writer =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(body)
            .writeEncoded(witnesses)
            .writeBool(valid);
    if (auxiliary == null) {
      writer.writeNull();
    } else {
      writer.writeEncoded(auxiliary);
    }
    return writer.toByteArray();
  }

  private static byte[] dijkstraStandalone(byte[] body, byte[] witnesses, byte[] auxiliary) {
    CborWriter writer =
        new CborWriter().writeArrayHeader(3).writeEncoded(body).writeEncoded(witnesses);
    if (auxiliary == null) {
      writer.writeNull();
    } else {
      writer.writeEncoded(auxiliary);
    }
    return writer.toByteArray();
  }

  private static byte[] array(byte[]... items) {
    CborWriter writer = new CborWriter().writeArrayHeader(items.length);
    for (byte[] item : items) {
      writer.writeEncoded(item);
    }
    return writer.toByteArray();
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static void assertScript(
      LedgerIndexingProjection.Script actual,
      LedgerIndexingProjection.ScriptLanguage language,
      byte[] cbor) {
    assertEquals(language, actual.language());
    assertArrayEquals(cbor, actual.cbor());
    byte[] tagged = new byte[cbor.length + 1];
    tagged[0] = (byte) language.tag();
    System.arraycopy(cbor, 0, tagged, 1, cbor.length);
    assertArrayEquals(Blake2b.hash224(tagged), actual.hash());
  }

  private static void assertOwnerNeutral(
      String signature, String rejectedPrefix, String allowedPrefix) {
    String withoutAllowed = signature.replace(allowedPrefix, "");
    assertFalse(
        withoutAllowed.contains(rejectedPrefix),
        () -> "private ledger implementation type leaked: " + signature);
  }

  private static void mutate(byte[] bytes) {
    if (bytes.length > 0) {
      bytes[0] ^= 0x01;
    }
  }

  @SuppressWarnings({"rawtypes", "unchecked"})
  private static void clear(List<?> list) {
    ((List) list).clear();
  }
}
