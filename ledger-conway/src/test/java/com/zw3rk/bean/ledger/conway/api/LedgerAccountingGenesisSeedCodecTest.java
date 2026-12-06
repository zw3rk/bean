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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.byron.Base58;
import com.zw3rk.bean.ledger.byron.ByronAddress;
import com.zw3rk.bean.ledger.byron.ByronGenesisUtxo;
import com.zw3rk.bean.ledger.byron.ByronTx;
import com.zw3rk.bean.ledger.byron.ByronUtxoReplay;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.InputRef;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

final class LedgerAccountingGenesisSeedCodecTest {

  private static final String NON_AVVM_ADDRESS =
      "FHnt4NL7yPXvDWHa8bVs73UEUdJd64VxWXSFNqetECtYfTd9TtJguJ14Lu3feth";
  private static final String NON_AVVM_ADDRESS_CBOR =
      "82d818582483581c5d5e698eba3dd9452add99a1af9461beb0ba61b8bece26e7399878dda1024102001a36d41aba";
  private static final String NON_AVVM_TX_ID =
      "4843cf2e582b2f9ce37600e5ab4cc678991f988f8780fed05407f9537f7712bd";
  private static final String AVVM_PUBLIC_KEY = "-0BJDi-gauylk4LptQTgjMeo7kY9lTCbZv12vwOSTZk=";
  private static final String AVVM_ADDRESS =
      "82d818582183581cccdf735b7d5cafe44e65e75a82fd4305fe7712924a8e1196fefdbddfa0021a9cbc2ffe";
  private static final String AVVM_TX_ID =
      "8ee33c9906974706223d7d500d63bbee2369d7150f972757a9fdded2f706b938";

  private static final String SHELLEY =
      """
      {
        "maxLovelaceSupply": 45000000000000000,
        "epochLength": 86400,
        "activeSlotsCoeff": 0.05,
        "securityParam": 432,
        "updateQuorum": 5,
        "protocolParams": {
          "minFeeA": 44,
          "minFeeB": 155381,
          "maxBlockBodySize": 65536,
          "maxTxSize": 16384,
          "maxBlockHeaderSize": 1100,
          "keyDeposit": 2000000,
          "poolDeposit": 500000000,
          "eMax": 18,
          "nOpt": 150,
          "a0": 0.3,
          "rho": 0.003,
          "tau": 0.20,
          "decentralisationParam": 1,
          "protocolVersion": { "major": 2, "minor": 0 },
          "minUTxOValue": 1000000,
          "minPoolCost": 340000000
        }
      }
      """;

  private static final String ALONZO =
      """
      {
        "lovelacePerUTxOWord": 34482,
        "executionPrices": {
          "prMem": { "numerator": 577, "denominator": 10000 },
          "prSteps": { "numerator": 721, "denominator": 10000000 }
        },
        "maxTxExUnits": { "exUnitsMem": 10000000, "exUnitsSteps": 10000000000 },
        "maxBlockExUnits": { "exUnitsMem": 50000000, "exUnitsSteps": 40000000000 },
        "maxValueSize": 5000,
        "collateralPercentage": 150,
        "maxCollateralInputs": 3
      }
      """;

  private static final String CONWAY =
      """
      {
        "poolVotingThresholds": {
          "motionNoConfidence": 0.51,
          "committeeNormal": 0.52,
          "committeeNoConfidence": 0.53,
          "hardForkInitiation": 0.54,
          "ppSecurityGroup": 0.55
        },
        "dRepVotingThresholds": {
          "motionNoConfidence": 0.61,
          "committeeNormal": 0.62,
          "committeeNoConfidence": 0.63,
          "updateToConstitution": 0.64,
          "hardForkInitiation": 0.65,
          "ppNetworkGroup": 0.66,
          "ppEconomicGroup": 0.67,
          "ppTechnicalGroup": 0.68,
          "ppGovGroup": 0.69,
          "treasuryWithdrawal": 0.70
        },
        "committeeMinSize": 0,
        "committeeMaxTermLength": 365,
        "govActionLifetime": 30,
        "govActionDeposit": 100000000000,
        "dRepDeposit": 500000000,
        "dRepActivity": 20,
        "committee": {
          "members": {
            "keyHash-73737373737373737373737373737373737373737373737373737373": 20
          },
          "threshold": { "numerator": 2, "denominator": 3 }
        }
      }
      """;

  private static final String BYRON =
      """
      {
        "protocolConsts": { "protocolMagic": 2 },
        "nonAvvmBalances": {
          "FHnt4NL7yPXvDWHa8bVs73UEUdJd64VxWXSFNqetECtYfTd9TtJguJ14Lu3feth":
            "30000000000000000",
          "FHnt4NL7yPXjpZtYj1YUiX9QYYUZGXDT9gA2PJXQFkTSMx3EgawXK5BUrCHdhe2": "0"
        },
        "avvmDistr": {
          "-0BJDi-gauylk4LptQTgjMeo7kY9lTCbZv12vwOSTZk=": "500",
          "-0Np4pyTOWF26iXWVIvu6fhz9QupwWRS2hcCaOEYlw0=": "0"
        }
      }
      """;

  private static final LedgerAccountingProvider.Configuration CONFIGURATION =
      new LedgerAccountingProvider.Configuration(45_000_000_000_000_000L, 20L, 86_400L, 7);

  private static final LedgerAccountingPreConwayState.EpochSchedule EPOCH_SCHEDULE =
      new LedgerAccountingPreConwayState.EpochSchedule(0L, 0L, 86_400L, 86_400L);

  @Test
  void exactGenesisFactorySeedsEveryInputAndOwnsRawProtocolBytes() {
    LedgerAccountingGenesisSeed.Seeded seed = seed();

    assertEquals(CONFIGURATION, seed.configuration());
    assertEquals("BYRON", seed.initialEra());
    assertEquals(2L, LedgerAccountingGenesisSeed.parseByronProtocolMagic(BYRON));
    assertArrayEquals(seed.rawProtocol(), seed.preConway().currentArray());
    assertEquals(2, seed.liveUtxo().size(), "one funded entry from each Byron funding map");
    byte[] avvmPublicKey = Base64.getUrlDecoder().decode(AVVM_PUBLIC_KEY);
    byte[] nonAvvmAddress = LedgerAccountingGenesisSeed.decodeByronAddress(NON_AVVM_ADDRESS);
    byte[] avvmAddress = LedgerAccountingGenesisSeed.deriveByronAvvmAddress(avvmPublicKey);
    assertEquals(NON_AVVM_ADDRESS_CBOR, HexFormat.of().formatHex(nonAvvmAddress));
    assertArrayEquals(ByronAddress.fromBase58(NON_AVVM_ADDRESS).toCbor(), nonAvvmAddress);
    assertArrayEquals(ByronGenesisUtxo.redeemAddress(avvmPublicKey), avvmAddress);
    assertEquals(AVVM_ADDRESS, HexFormat.of().formatHex(avvmAddress));
    InputRef nonAvvm = new InputRef(HexFormat.of().parseHex(NON_AVVM_TX_ID), 0L);
    InputRef avvm = new InputRef(HexFormat.of().parseHex(AVVM_TX_ID), 0L);
    assertEquals(30_000_000_000_000_000L, seed.liveUtxo().get(nonAvvm));
    assertEquals(500L, seed.liveUtxo().get(avvm));
    Pots pots = seed.ledger().pots().orElseThrow();
    assertEquals(0L, seed.ledger().currentEpoch());
    assertEquals(0L, pots.treasury());
    assertEquals(14_999_999_999_999_500L, pots.reserves());
    assertEquals(0L, pots.fees());

    byte[] callerBytes = seed.rawProtocol();
    byte first = callerBytes[0];
    callerBytes[0] ^= 0x7f;
    assertEquals(first, seed.rawProtocol()[0]);

    byte[] constructorBytes = seed.rawProtocol();
    Map<InputRef, Long> constructorUtxo = new LinkedHashMap<>(seed.liveUtxo());
    LedgerAccountingGenesisSeed.Seeded copied =
        new LedgerAccountingGenesisSeed.Seeded(
            seed.ledger(),
            seed.configuration(),
            seed.initialEra(),
            constructorBytes,
            constructorUtxo,
            seed.preConway());
    constructorBytes[0] ^= 0x7f;
    constructorUtxo.clear();
    assertEquals(first, copied.rawProtocol()[0]);
    assertEquals(2, copied.liveUtxo().size());
    assertThrows(UnsupportedOperationException.class, () -> copied.liveUtxo().clear());
  }

  @Test
  void byronGenesisAddressDerivationRejectsMalformedInputs() {
    assertThrows(
        IllegalArgumentException.class,
        () -> LedgerAccountingGenesisSeed.deriveByronAvvmAddress(new byte[31]));
    assertThrows(
        IllegalArgumentException.class,
        () -> LedgerAccountingGenesisSeed.decodeByronAddress("not-a-Byron-address"));

    byte[] corruptCrc = HexFormat.of().parseHex(NON_AVVM_ADDRESS_CBOR);
    corruptCrc[corruptCrc.length - 1] ^= 1;
    assertThrows(
        IllegalArgumentException.class,
        () -> LedgerAccountingGenesisSeed.decodeByronAddress(Base58.encode(corruptCrc)));
  }

  @Test
  void checkpointIsDeterministicRoundTripsAndBothHalvesRemainContinuable() {
    LedgerAccountingGenesisSeed.Seeded original = seed();
    original.preConway().observeBlockEra(0);
    original.preConway().observeBlockEra(1);
    byte[] checkpoint = LedgerAccountingGenesisSeed.encode(original);

    assertArrayEquals(checkpoint, LedgerAccountingGenesisSeed.encode(original));
    List<Map.Entry<InputRef, Long>> reverseEntries =
        new ArrayList<>(original.liveUtxo().entrySet());
    Collections.reverse(reverseEntries);
    Map<InputRef, Long> reverseUtxo = new LinkedHashMap<>();
    reverseEntries.forEach(entry -> reverseUtxo.put(entry.getKey(), entry.getValue()));
    assertArrayEquals(
        checkpoint,
        LedgerAccountingGenesisSeed.encode(
            new LedgerAccountingGenesisSeed.Seeded(
                original.ledger(),
                original.configuration(),
                original.initialEra(),
                original.rawProtocol(),
                reverseUtxo,
                original.preConway())),
        "UTxO map insertion order cannot affect canonical checkpoint bytes");
    LedgerAccountingGenesisSeed.Seeded restored = LedgerAccountingGenesisSeed.decode(checkpoint);
    assertArrayEquals(checkpoint, LedgerAccountingGenesisSeed.encode(restored));
    assertEquals(original.configuration(), restored.configuration());
    assertEquals(original.initialEra(), restored.initialEra());
    assertArrayEquals(original.rawProtocol(), restored.rawProtocol());
    assertEquals(original.liveUtxo(), restored.liveUtxo());
    assertArrayEquals(
        LedgerStateCheckpointCodec.encode(original.ledger().snapshot()),
        LedgerStateCheckpointCodec.encode(restored.ledger().snapshot()));

    original.preConway().observeBlockEra(2);
    restored.preConway().observeBlockEra(2);
    assertEquals(
        original.preConway().atEpochBoundary(0L),
        restored.preConway().atEpochBoundary(0L),
        "pv2 enters the already-seeded Shelley protocol shape");
    assertArrayEquals(original.preConway().currentArray(), restored.preConway().currentArray());

    ByronGenesisUtxo.GenesisEntry avvm =
        ByronGenesisUtxo.avvmEntry(
            Base64.getUrlDecoder().decode("-0BJDi-gauylk4LptQTgjMeo7kY9lTCbZv12vwOSTZk="), 500L);
    byte[] firstId = filled(32, 0x51);
    ByronTx firstSpend =
        new ByronTx(
            firstId,
            List.of(avvm.input()),
            List.of(new ByronTx.Output(avvm.output().address(), 493L)),
            List.of());
    ByronTx secondSpend =
        new ByronTx(
            filled(32, 0x52),
            List.of(new ByronTx.Input(firstId, 0L)),
            List.of(new ByronTx.Output(avvm.output().address(), 480L)),
            List.of());
    ByronUtxoReplay originalReplay = replay(original.liveUtxo());
    ByronUtxoReplay restoredReplay = replay(restored.liveUtxo());
    for (ByronTx spend : List.of(firstSpend, secondSpend)) {
      assertEquals(0L, originalReplay.apply(spend));
      assertEquals(0L, restoredReplay.apply(spend));
    }
    assertEquals(20L, originalReplay.totalFees(), "7 + 13 lovelace fees");
    assertEquals(originalReplay.totalFees(), restoredReplay.totalFees());
    assertEquals(2, originalReplay.utxoSize(), "one genesis output remains and one output is live");
    assertEquals(originalReplay.utxoSize(), restoredReplay.utxoSize());

    original.ledger().tickEpoch();
    restored.ledger().tickEpoch();
    assertArrayEquals(
        LedgerStateCheckpointCodec.encode(original.ledger().snapshot()),
        LedgerStateCheckpointCodec.encode(restored.ledger().snapshot()));
  }

  @Test
  void providerSpendsByronGenesisUtxoTransitionsAtPv2AndContinuesAfterCheckpoint() {
    LedgerAccountingProvider.GenesisInputs genesis =
        new LedgerAccountingProvider.GenesisInputs(
            BYRON,
            SHELLEY,
            ALONZO,
            CONWAY,
            new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L));
    LedgerAccountingProvider.ChainIdentity identity =
        LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, genesis);
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromGenesis(identity, CONFIGURATION, genesis);
    assertEquals("BYRON", provider.state().era());

    ByronGenesisUtxo.GenesisEntry avvm =
        ByronGenesisUtxo.avvmEntry(
            Base64.getUrlDecoder().decode("-0BJDi-gauylk4LptQTgjMeo7kY9lTCbZv12vwOSTZk="), 500L);
    byte[] firstId = filled(32, 0x51);
    LedgerAccountingProvider.ByronTransaction firstSpend =
        new LedgerAccountingProvider.ByronTransaction(
            firstId,
            List.of(input(avvm)),
            List.of(
                new LedgerTransactionProjection.Output(
                    avvm.output().address(),
                    new LedgerTransactionProjection.Value(493L, List.of()))));
    LedgerAccountingProvider.Point byronPoint =
        new LedgerAccountingProvider.Point(1L, filled(32, 0x61));
    provider.apply(
        new LedgerAccountingProvider.Block(
            identity, 0L, Optional.empty(), byronPoint, 0L, 1, 0, null, List.of(firstSpend)));
    assertEquals(7L, provider.state().pots().orElseThrow().fees());
    assertEquals("BYRON", provider.state().era());

    LedgerAccountingProvider.Point shelleyPoint =
        new LedgerAccountingProvider.Point(2L, filled(32, 0x62));
    provider.apply(
        new LedgerAccountingProvider.Block(
            identity, 1L, Optional.of(byronPoint), shelleyPoint, 0L, 2, 0, null, List.of()));
    assertEquals("SHELLEY", provider.state().era());

    LedgerAccountingProvider restored =
        LedgerAccountingProvider.restore(identity, provider.checkpoint());
    byte[] secondAddress = filled(29, 0x71);
    secondAddress[0] = 0x60;
    byte[] secondBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(firstId)
            .writeUInt(0L)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(secondAddress)
            .writeUInt(1)
            .writeUInt(480L)
            .writeUInt(2)
            .writeUInt(13L)
            .toByteArray();
    LedgerAccountingProvider.Point continuedPoint =
        new LedgerAccountingProvider.Point(3L, filled(32, 0x63));
    restored.apply(
        new LedgerAccountingProvider.Block(
            identity,
            2L,
            Optional.of(shelleyPoint),
            continuedPoint,
            0L,
            2,
            0,
            null,
            List.of(
                new LedgerAccountingProvider.BodyTransaction(
                    secondBody, true, LedgerStateEventProjection.BodyFormat.PRE_CONWAY))));

    assertEquals(
        13L,
        restored.state().pots().orElseThrow().fees(),
        "the Shelley fee: the translation from Byron starts with an empty fee pot");
    assertEquals(
        45_000_000_000_000_000L - 30_000_000_000_000_500L + 7L,
        restored.state().pots().orElseThrow().reserves(),
        "the 7 lovelace of Byron fees left the UTxO and are in the reserves");
    assertEquals("SHELLEY", restored.state().era());
    assertEquals(continuedPoint, restored.state().tip().orElseThrow());
  }

  /**
   * CN34: Byron validation treats a transaction's inputs as a set (Validation.hs:227 {@code
   * S.fromList}), so an input listed twice counts once in the fee and passes membership. The
   * accounting fold used to throw and refuse the block.
   */
  @Test
  void byronTransactionListingAnInputTwiceFoldsWithTheInputCountedOnce() {
    LedgerAccountingProvider.GenesisInputs genesis =
        new LedgerAccountingProvider.GenesisInputs(
            BYRON,
            SHELLEY,
            ALONZO,
            CONWAY,
            new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L));
    LedgerAccountingProvider.ChainIdentity identity =
        LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, genesis);
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromGenesis(identity, CONFIGURATION, genesis);
    ByronGenesisUtxo.GenesisEntry avvm =
        ByronGenesisUtxo.avvmEntry(
            Base64.getUrlDecoder().decode("-0BJDi-gauylk4LptQTgjMeo7kY9lTCbZv12vwOSTZk="), 500L);
    LedgerAccountingProvider.ByronTransaction twice =
        new LedgerAccountingProvider.ByronTransaction(
            filled(32, 0x51),
            List.of(input(avvm), input(avvm)),
            List.of(
                new LedgerTransactionProjection.Output(
                    avvm.output().address(),
                    new LedgerTransactionProjection.Value(493L, List.of()))));
    LedgerAccountingProvider.Point point = new LedgerAccountingProvider.Point(1L, filled(32, 0x61));
    provider.apply(
        new LedgerAccountingProvider.Block(
            identity, 0L, Optional.empty(), point, 0L, 1, 0, null, List.of(twice)));
    assertEquals(7L, provider.state().pots().orElseThrow().fees(), "500 counted once, minus 493");
  }

  /** (-) CN34 does not relax membership: an input that is not live still refuses the block. */
  @Test
  void byronTransactionSpendingAMissingInputIsStillRefused() {
    LedgerAccountingProvider.GenesisInputs genesis =
        new LedgerAccountingProvider.GenesisInputs(
            BYRON,
            SHELLEY,
            ALONZO,
            CONWAY,
            new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L));
    LedgerAccountingProvider.ChainIdentity identity =
        LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, genesis);
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromGenesis(identity, CONFIGURATION, genesis);
    ByronGenesisUtxo.GenesisEntry avvm =
        ByronGenesisUtxo.avvmEntry(
            Base64.getUrlDecoder().decode("-0BJDi-gauylk4LptQTgjMeo7kY9lTCbZv12vwOSTZk="), 500L);
    LedgerAccountingProvider.ByronTransaction missing =
        new LedgerAccountingProvider.ByronTransaction(
            filled(32, 0x52),
            List.of(new LedgerDryRun.InputRef(filled(32, 0x77), 0L)),
            List.of(
                new LedgerTransactionProjection.Output(
                    avvm.output().address(),
                    new LedgerTransactionProjection.Value(1L, List.of()))));
    LedgerAccountingProvider.Point point = new LedgerAccountingProvider.Point(1L, filled(32, 0x61));
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class,
        () ->
            provider.apply(
                new LedgerAccountingProvider.Block(
                    identity, 0L, Optional.empty(), point, 0L, 1, 0, null, List.of(missing))));
  }

  @Test
  void providerActivatesExactGenesisCommitteeOnlyAtConwayAndRollsItBack() throws IOException {
    LedgerAccountingProvider.GenesisInputs genesis =
        new LedgerAccountingProvider.GenesisInputs(
            BYRON,
            SHELLEY,
            ALONZO,
            realPreviewConwayGenesis(),
            new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L));
    LedgerAccountingProvider.ChainIdentity identity =
        LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, genesis);
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromGenesis(identity, CONFIGURATION, genesis);
    assertTrue(provider.committee().isEmpty(), "Byron must not expose a Conway committee");

    LedgerAccountingProvider.Point parent = null;
    int[] preConwayMajors = {2, 3, 4, 5, 7};
    for (int index = 0; index < preConwayMajors.length; index++) {
      LedgerAccountingProvider.Point point =
          new LedgerAccountingProvider.Point(index + 1L, filled(32, 0x70 + index));
      provider.apply(
          new LedgerAccountingProvider.Block(
              identity,
              index,
              Optional.ofNullable(parent),
              point,
              index,
              preConwayMajors[index],
              0,
              null,
              List.of()));
      assertTrue(
          provider.committee().isEmpty(),
          "pre-Conway era " + provider.state().era() + " must not expose a committee");
      parent = point;
    }

    byte[] beforeConway = provider.checkpoint();
    byte[] beforeConwayGovernance = governanceCheckpointOf(beforeConway);
    LedgerAccountingProvider.Frontier beforeConwayFrontier = provider.state().frontier();
    LedgerAccountingProvider.Point conwayPoint =
        new LedgerAccountingProvider.Point(6L, filled(32, 0x76));
    LedgerAccountingProvider.Block conwayBlock =
        new LedgerAccountingProvider.Block(
            identity, 5L, Optional.of(parent), conwayPoint, 5L, 9, 0, null, List.of());
    provider.apply(conwayBlock);

    LedgerAccountingProvider.CommitteeView committee = provider.committee().orElseThrow();
    assertTrue(committee.present());
    assertEquals(OptionalLong.of(5L), committee.currentEpoch());
    assertEquals(BigInteger.valueOf(2L), committee.threshold().numerator());
    assertEquals(BigInteger.valueOf(3L), committee.threshold().denominator());
    assertEquals(1, committee.members().size());
    assertEquals(
        new LedgerStateEventProjection.Credential(
            true,
            HexFormat.of().parseHex("ff9babf23fef3f54ec29132c07a8e23807d7b395b143ecd8ff79f4c7")),
        committee.members().getFirst().cold());
    assertTrue(committee.members().getFirst().hot().isEmpty());
    assertEquals(1000L, committee.members().getFirst().termEpoch());

    byte[] afterConway = provider.checkpoint();
    byte[] afterConwayGovernance = governanceCheckpointOf(afterConway);
    LedgerAccountingProvider restored = LedgerAccountingProvider.restore(identity, afterConway);
    assertArrayEquals(afterConway, restored.checkpoint());
    assertEquals(committee, restored.committee().orElseThrow());

    provider.rollbackTo(beforeConwayFrontier);
    assertTrue(provider.committee().isEmpty());
    assertArrayEquals(beforeConwayGovernance, governanceCheckpointOf(provider.checkpoint()));
    provider.apply(conwayBlock);
    assertArrayEquals(afterConwayGovernance, governanceCheckpointOf(provider.checkpoint()));
  }

  @Test
  void factoryRejectsInconsistentOrIncompleteInputsWithoutDefaults() {
    LedgerAccountingProvider.Configuration wrongSupply =
        new LedgerAccountingProvider.Configuration(45_000_000_000_000_001L, 20L, 86_400L, 7);
    LedgerAccountingProvider.Configuration wrongSlot =
        new LedgerAccountingProvider.Configuration(45_000_000_000_000_000L, 21L, 86_400L, 7);
    LedgerAccountingProvider.Configuration wrongEpoch =
        new LedgerAccountingProvider.Configuration(45_000_000_000_000_000L, 20L, 86_401L, 7);

    assertThrows(
        IllegalArgumentException.class,
        () -> factory("SHELLEY", BYRON, SHELLEY, ALONZO, CONWAY, CONFIGURATION));
    assertThrows(
        IllegalArgumentException.class,
        () -> factory("BYRON", BYRON, SHELLEY, ALONZO, CONWAY, wrongSupply));
    assertThrows(
        IllegalArgumentException.class,
        () -> factory("BYRON", BYRON, SHELLEY, ALONZO, CONWAY, wrongSlot));
    assertThrows(
        IllegalArgumentException.class,
        () -> factory("BYRON", BYRON, SHELLEY, ALONZO, CONWAY, wrongEpoch));
    assertThrows(
        IllegalArgumentException.class,
        () -> factory("BYRON", "{}", "{}", ALONZO, CONWAY, CONFIGURATION));
    assertThrows(
        IllegalArgumentException.class,
        () -> factory("BYRON", BYRON, SHELLEY, "{}", CONWAY, CONFIGURATION));
    assertThrows(
        IllegalArgumentException.class,
        () -> factory("BYRON", BYRON, SHELLEY, ALONZO, "{}", CONFIGURATION));
  }

  @Test
  void realTrackedConwayGenesisPinsTheFivePoolThresholdKeysInLedgerOrder() throws IOException {
    var params = LedgerAccountingGenesisSeed.conwayGenesisParams(realPreviewConwayGenesis());
    assertEquals(
        List.of(
            Ratio.of(51L, 100L),
            Ratio.of(51L, 100L),
            Ratio.of(51L, 100L),
            Ratio.of(51L, 100L),
            Ratio.of(51L, 100L)),
        params.poolVotingThresholds());
  }

  @Test
  void decoderRejectsWrongShapeCorruptionTrailingDataVersionAndNonCanonicalCbor() {
    byte[] checkpoint = LedgerAccountingGenesisSeed.encode(seed());

    byte[] wrongArity = checkpoint.clone();
    wrongArity[0] = (byte) 0x86;
    assertThrows(IllegalStateException.class, () -> LedgerAccountingGenesisSeed.decode(wrongArity));

    CborReader reader = new CborReader(MemorySegment.ofArray(checkpoint));
    reader.readArrayHeader();
    long magicStart = reader.position();
    String magic = reader.readTextString();
    long versionOffset = reader.position();

    byte[] wrongMagic = checkpoint.clone();
    int magicContentStart =
        Math.toIntExact(versionOffset - magic.getBytes(StandardCharsets.UTF_8).length);
    wrongMagic[magicContentStart] ^= 1;
    assertThrows(IllegalStateException.class, () -> LedgerAccountingGenesisSeed.decode(wrongMagic));

    byte[] wrongVersion = checkpoint.clone();
    wrongVersion[Math.toIntExact(versionOffset)] = 9;
    assertThrows(
        IllegalStateException.class, () -> LedgerAccountingGenesisSeed.decode(wrongVersion));

    CborReader corruptReader = new CborReader(MemorySegment.ofArray(checkpoint));
    assertEquals(9L, corruptReader.readArrayHeader());
    String corruptMagic = corruptReader.readTextString();
    assertEquals(3L, corruptReader.readUInt());
    byte[] ledgerCheckpoint = corruptReader.readByteString().toArray(ValueLayout.JAVA_BYTE);
    byte[] configuration = corruptReader.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    String initialEra = corruptReader.readTextString();
    byte[] rawProtocol = corruptReader.readByteString().toArray(ValueLayout.JAVA_BYTE);
    byte[] liveUtxo = corruptReader.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    byte[] corruptPreConway = corruptReader.readByteString().toArray(ValueLayout.JAVA_BYTE);
    byte[] fundAddresses = corruptReader.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    assertFalse(corruptReader.hasRemaining());
    corruptPreConway[0] = (byte) 0x88;
    byte[] corrupt =
        new CborWriter()
            .writeArrayHeader(9)
            .writeText(corruptMagic)
            .writeUInt(3L)
            .writeBytes(ledgerCheckpoint)
            .writeEncoded(configuration)
            .writeText(initialEra)
            .writeBytes(rawProtocol)
            .writeEncoded(liveUtxo)
            .writeBytes(corruptPreConway)
            .writeEncoded(fundAddresses)
            .toByteArray();
    assertThrows(RuntimeException.class, () -> LedgerAccountingGenesisSeed.decode(corrupt));

    byte[] truncated = Arrays.copyOf(checkpoint, checkpoint.length - 1);
    assertThrows(RuntimeException.class, () -> LedgerAccountingGenesisSeed.decode(truncated));

    byte[] trailing = Arrays.copyOf(checkpoint, checkpoint.length + 1);
    assertThrows(IllegalStateException.class, () -> LedgerAccountingGenesisSeed.decode(trailing));

    reader = new CborReader(MemorySegment.ofArray(checkpoint));
    assertEquals(9L, reader.readArrayHeader());
    String actualMagic = reader.readTextString();
    assertEquals(magicStart, 1L);
    assertEquals(3L, reader.readUInt());
    byte[][] remaining = new byte[7][];
    for (int index = 0; index < remaining.length; index++) {
      remaining[index] = reader.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    }
    assertFalse(reader.hasRemaining());
    CborWriter nonCanonical =
        new CborWriter()
            .writeArrayHeader(9)
            .writeText(actualMagic)
            .writeEncoded(new byte[] {(byte) 0x18, 0x03});
    for (byte[] item : remaining) {
      nonCanonical.writeEncoded(item);
    }
    assertThrows(
        IllegalStateException.class,
        () -> LedgerAccountingGenesisSeed.decode(nonCanonical.toByteArray()));
  }

  private static LedgerAccountingGenesisSeed.Seeded seed() {
    return factory("BYRON", BYRON, SHELLEY, ALONZO, CONWAY, CONFIGURATION);
  }

  /**
   * HC18: the last slot of an epoch of the shared genesis before its reward pulser starts, {@code
   * ceiling (4k / f)} with preview's {@code k = 432} and {@code f = 0.05}. An epoch whose blocks
   * all lie at or below it has no reward update; a fixture that expects one folds a block after it.
   */
  static final long PULSER_WAITS_THROUGH = 34_560L;

  static LedgerAccountingProvider.GenesisInputs providerGenesisInputs(
      LedgerAccountingProvider.EpochSchedule schedule) {
    return new LedgerAccountingProvider.GenesisInputs(BYRON, SHELLEY, ALONZO, CONWAY, schedule);
  }

  static LedgerAccountingProvider.Configuration providerConfiguration(int maxRollbackDepth) {
    return new LedgerAccountingProvider.Configuration(
        CONFIGURATION.maxLovelaceSupply(),
        CONFIGURATION.slotCoefficientInverse(),
        CONFIGURATION.epochLength(),
        maxRollbackDepth);
  }

  private static LedgerAccountingGenesisSeed.Seeded factory(
      String initialEra,
      String byron,
      String shelley,
      String alonzo,
      String conway,
      LedgerAccountingProvider.Configuration configuration) {
    return LedgerAccountingGenesisSeed.seed(
        initialEra, byron, shelley, alonzo, conway, configuration, EPOCH_SCHEDULE);
  }

  private static InputRef input(ByronGenesisUtxo.GenesisEntry entry) {
    return new InputRef(entry.input().txId(), entry.input().index());
  }

  private static ByronUtxoReplay replay(Map<InputRef, Long> liveUtxo) {
    ByronUtxoReplay replay = new ByronUtxoReplay();
    liveUtxo.forEach(
        (input, coin) -> replay.seedOutput(input.transactionId(), input.index(), coin));
    return replay;
  }

  private static byte[] filled(int length, int value) {
    byte[] bytes = new byte[length];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static byte[] governanceCheckpointOf(byte[] providerCheckpoint) {
    LedgerAccountingCheckpointCodec.Decoded decoded =
        LedgerAccountingCheckpointCodec.unwrap(providerCheckpoint);
    CborReader payload = new CborReader(MemorySegment.ofArray(decoded.payload()));
    assertEquals(21L, payload.readArrayHeader());
    for (int index = 0; index < 16; index++) {
      payload.skipValue();
    }
    return payload.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }

  private static String realPreviewConwayGenesis() throws IOException {
    for (Path candidate :
        List.of(
            Path.of(
                "node-diagnostics/src/main/resources/cost-model/genesis/preview-conway-genesis.json"),
            Path.of(
                "../node-diagnostics/src/main/resources/cost-model/genesis/preview-conway-genesis.json"),
            Path.of(
                "../../node-diagnostics/src/main/resources/cost-model/genesis/preview-conway-genesis.json"))) {
      if (Files.isRegularFile(candidate)) {
        return Files.readString(candidate);
      }
    }
    throw new IOException("tracked Preview Conway genesis fixture is not reachable");
  }
}
