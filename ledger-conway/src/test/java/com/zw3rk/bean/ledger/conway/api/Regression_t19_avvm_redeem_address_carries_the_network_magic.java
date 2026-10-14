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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Sha3;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.RequiresNetworkMagic;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.InputRef;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;

/**
 * T19: on a network whose node configuration sets {@code RequiresNetworkMagic} to {@code
 * RequiresMagic}, each AVVM balance of the Byron genesis funds the redeem address that carries the
 * protocol magic as its attribute 2, and its genesis output is keyed by the hash of that address.
 * The seed always derived the address with an empty attribute map (the {@code RequiresNoMagic}
 * form) and dropped the protocol magic it had read, so on such a network the genesis output was
 * keyed by the hash of an address the chain does not use, and a Byron transaction spending the real
 * one was refused as spending a missing output.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, identical at {@code
 * cardano-ledger-conway-1.22.1.0}: {@code genesisUtxo} funds {@code makeRedeemAddress networkMagic}
 * with {@code networkMagic = makeNetworkMagic (configProtocolMagic config)} ({@code
 * eras/byron/ledger/impl/src/Cardano/Chain/UTxO/GenesisUTxO.hs:16-28}); {@code makeNetworkMagic} is
 * {@code NetworkTestnet (getProtocolMagic pm)} under {@code RequiresMagic} and {@code
 * NetworkMainOrStage} under {@code RequiresNoMagic} ({@code Chain/Common/NetworkMagic.hs:80-83});
 * the setting is the node configuration's {@code configReqNetMagic} ({@code
 * Chain/Genesis/Config.hs:81, :106-110}); the address hashes {@code [type, spending data,
 * attributes]} into its root ({@code Chain/Common/Address.hs:255-264, :291-299}) and {@code
 * NetworkTestnet x} is the attribute {@code 2 => serialize x} ({@code
 * Chain/Common/AddrAttributes.hs:89-119}); the genesis input is {@code TxInUtxo (hash of the
 * address) 0} ({@code Chain/UTxO/UTxO.hs:121-131}). cardano-node reads the setting from its
 * configuration, {@code RequiresNoMagic} when absent ({@code
 * cardano-node/src/Cardano/Node/Configuration/POM.hs:598-599}).
 */
final class Regression_t19_avvm_redeem_address_carries_the_network_magic {

  private static final String AVVM_PUBLIC_KEY = "-0BJDi-gauylk4LptQTgjMeo7kY9lTCbZv12vwOSTZk=";

  /** The mainnet-form id the seed already pins ({@code LedgerAccountingGenesisSeedCodecTest}). */
  private static final String NO_MAGIC_AVVM_TX_ID =
      "8ee33c9906974706223d7d500d63bbee2369d7150f972757a9fdded2f706b938";

  private static final LedgerAccountingProvider.EpochSchedule SCHEDULE =
      new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L);

  private static final HexFormat HEX = HexFormat.of();

  // ---- fails before the fix ------------------------------------------------------------------

  /**
   * The fixture genesis (protocol magic 2, one AVVM balance of 500) under {@code RequiresMagic}
   * keys the AVVM output by the hash of the redeem address with attribute 2, and so does a genesis
   * of protocol magic 1097911063 (a five-byte magic); neither keeps the {@code RequiresNoMagic} id.
   */
  @Test
  void aRequiresMagicGenesisFundsTheTestnetRedeemAddress() {
    byte[] key = Base64.getUrlDecoder().decode(AVVM_PUBLIC_KEY);
    for (long magic : new long[] {2L, 1_097_911_063L}) {
      LedgerAccountingProvider.GenesisInputs inputs =
          inputs(magic, RequiresNetworkMagic.REQUIRES_MAGIC);
      byte[] expected = testnetRedeemAddress(key, magic);
      Addresses.PaymentAddress.Bootstrap decoded =
          assertInstanceOf(
              Addresses.PaymentAddress.Bootstrap.class, Addresses.decodePaymentAddress(expected));
      assertEquals(0, decoded.networkId(), "attribute 2 marks a Byron testnet address");

      Map<InputRef, Long> liveUtxo = seed(inputs).liveUtxo();
      assertEquals(
          500L,
          liveUtxo.get(new InputRef(Blake2b.hash256(expected), 0L)),
          "magic " + magic + ": the output of the testnet redeem address");
      assertFalse(
          liveUtxo.containsKey(new InputRef(HEX.parseHex(NO_MAGIC_AVVM_TX_ID), 0L)),
          "magic " + magic + ": no output at the RequiresNoMagic address");
      assertArrayEquals(
          expected,
          LedgerAccountingGenesisSeed.deriveByronAvvmAddress(
              key,
              LedgerAccountingGenesisSeed.networkMagic(
                  RequiresNetworkMagic.REQUIRES_MAGIC, magic)));
    }
  }

  /**
   * A provider seeded under {@code RequiresMagic} applies a Byron block whose transaction spends
   * the testnet redeem address's genesis output: the 7 lovelace it leaves are the block's fees.
   */
  @Test
  void aRequiresMagicProviderAppliesTheSpendOfThatOutput() {
    LedgerAccountingProvider.GenesisInputs inputs = inputs(2L, RequiresNetworkMagic.REQUIRES_MAGIC);
    LedgerAccountingProvider.ChainIdentity identity =
        LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromGenesis(
            identity, LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7), inputs);

    byte[] address = testnetRedeemAddress(Base64.getUrlDecoder().decode(AVVM_PUBLIC_KEY), 2L);
    LedgerAccountingProvider.ByronTransaction spend =
        new LedgerAccountingProvider.ByronTransaction(
            filled(32, 0x51),
            List.of(new InputRef(Blake2b.hash256(address), 0L)),
            List.of(
                new LedgerTransactionProjection.Output(
                    address, new LedgerTransactionProjection.Value(493L, List.of()))));
    provider.apply(
        new LedgerAccountingProvider.Block(
            identity,
            0L,
            Optional.empty(),
            new LedgerAccountingProvider.Point(1L, filled(32, 0x61)),
            0L,
            1,
            0,
            null,
            List.of(spend)));
    assertEquals(7L, provider.state().pots().orElseThrow().fees());
  }

  /**
   * The setting is a genesis input, so it is part of the chain identity derived from the inputs: an
   * identity derived under {@code RequiresNoMagic} does not prove {@code RequiresMagic} inputs.
   */
  @Test
  void theSettingIsPartOfTheChainIdentity() {
    LedgerAccountingProvider.GenesisInputs noMagic =
        inputs(2L, RequiresNetworkMagic.REQUIRES_NO_MAGIC);
    LedgerAccountingProvider.GenesisInputs magic = inputs(2L, RequiresNetworkMagic.REQUIRES_MAGIC);
    LedgerAccountingProvider.ChainIdentity noMagicIdentity =
        LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, noMagic);
    assertFalse(
        Arrays.equals(
            noMagicIdentity.genesisHash(),
            LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, magic)
                .genesisHash()));
    IllegalArgumentException refused =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                LedgerAccountingProvider.fromGenesis(
                    noMagicIdentity,
                    LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7),
                    magic));
    assertTrue(refused.getMessage().contains("genesis hash"), refused.getMessage());
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /**
   * {@code RequiresNoMagic}, explicit or by the node configuration's absent key, derives the
   * mainnet-form address and the same seed and chain identity as before; the configuration words
   * read as the node reads them.
   */
  @Test
  void requiresNoMagicKeepsTheMainnetRedeemAddressAndIdentity() {
    LedgerAccountingProvider.GenesisInputs base =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    assertEquals(RequiresNetworkMagic.REQUIRES_NO_MAGIC, base.requiresNetworkMagic());
    LedgerAccountingProvider.GenesisInputs explicit =
        inputs(2L, RequiresNetworkMagic.REQUIRES_NO_MAGIC);
    assertEquals(base, explicit);

    Map<InputRef, Long> liveUtxo = seed(explicit).liveUtxo();
    assertEquals(500L, liveUtxo.get(new InputRef(HEX.parseHex(NO_MAGIC_AVVM_TX_ID), 0L)));
    assertArrayEquals(
        LedgerAccountingGenesisSeed.encode(seed(base)),
        LedgerAccountingGenesisSeed.encode(seed(explicit)));
    assertArrayEquals(
        LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, base).genesisHash(),
        LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, explicit)
            .genesisHash());
    byte[] mainnetForm =
        LedgerAccountingGenesisSeed.deriveByronAvvmAddress(
            Base64.getUrlDecoder().decode(AVVM_PUBLIC_KEY));
    assertEquals(
        1,
        assertInstanceOf(
                Addresses.PaymentAddress.Bootstrap.class,
                Addresses.decodePaymentAddress(mainnetForm))
            .networkId());

    assertEquals(RequiresNetworkMagic.REQUIRES_NO_MAGIC, RequiresNetworkMagic.fromNodeConfig(null));
    assertEquals(
        RequiresNetworkMagic.REQUIRES_NO_MAGIC,
        RequiresNetworkMagic.fromNodeConfig("RequiresNoMagic"));
    assertEquals(
        RequiresNetworkMagic.REQUIRES_NO_MAGIC,
        RequiresNetworkMagic.fromNodeConfig("NMMustBeNothing"));
    assertEquals(
        RequiresNetworkMagic.REQUIRES_MAGIC, RequiresNetworkMagic.fromNodeConfig("RequiresMagic"));
    assertEquals(
        RequiresNetworkMagic.REQUIRES_MAGIC, RequiresNetworkMagic.fromNodeConfig("NMMustBeJust"));
    assertThrows(
        IllegalArgumentException.class, () -> RequiresNetworkMagic.fromNodeConfig("requiresMagic"));
  }

  /**
   * Preprod and preview set {@code RequiresMagic} in their node configurations and have no AVVM
   * balance: their real genesis files seed byte for byte as under {@code RequiresNoMagic}.
   */
  @Test
  void preprodAndPreviewSeedAsBeforeUnderTheirRealSetting() {
    for (String[] network :
        new String[][] {{"preprod", "4", "21600", "432000"}, {"preview", "0", "86400", "86400"}}) {
      long transitionEpoch = Long.parseLong(network[1]);
      long before = Long.parseLong(network[2]);
      LedgerAccountingProvider.EpochSchedule schedule =
          new LedgerAccountingProvider.EpochSchedule(
              transitionEpoch, transitionEpoch * before, before, Long.parseLong(network[3]));
      byte[][] seeds = new byte[2][];
      for (RequiresNetworkMagic setting : RequiresNetworkMagic.values()) {
        LedgerAccountingProvider.GenesisInputs inputs =
            new LedgerAccountingProvider.GenesisInputs(
                real(network[0], "byron"),
                real(network[0], "shelley"),
                real(network[0], "alonzo"),
                real(network[0], "conway"),
                schedule,
                setting);
        LedgerAccountingGenesisSeed.ShelleyParams shelley =
            LedgerAccountingGenesisSeed.parseShelley(inputs.shelleyJson());
        seeds[setting.ordinal()] =
            LedgerAccountingGenesisSeed.encode(
                LedgerAccountingGenesisSeed.seed(
                    "BYRON",
                    inputs.byronJson(),
                    inputs.shelleyJson(),
                    inputs.alonzoJson(),
                    inputs.conwayJson(),
                    setting,
                    new LedgerAccountingProvider.Configuration(
                        shelley.maxLovelaceSupply(),
                        shelley.slotCoeffInverse(),
                        shelley.epochLength(),
                        2160),
                    new LedgerAccountingPreConwayState.EpochSchedule(
                        schedule.transitionEpoch(),
                        schedule.transitionSlot(),
                        schedule.beforeEpochSlots(),
                        schedule.afterEpochSlots())));
      }
      assertArrayEquals(seeds[0], seeds[1], network[0]);
    }
  }

  /**
   * {@code makeRedeemAddress (NetworkTestnet magic) key}, spelled out from the Byron encoders
   * rather than from the seed: the attributes are the map {@code {2: serialize magic}}, the root is
   * {@code Blake2b-224 (SHA3-256 [2, [2, key], attributes])}, the payload {@code [root, attributes,
   * 2]} under tag 24 beside its CRC32.
   */
  private static byte[] testnetRedeemAddress(byte[] key, long magic) {
    String attributes = "a102" + bytesHead(uintHex(magic).length() / 2) + uintHex(magic);
    String addressPrime = "8302820258" + "20" + HEX.formatHex(key) + attributes;
    byte[] root = Blake2b.hash224(Sha3.hash256(HEX.parseHex(addressPrime)));
    String payload = "83581c" + HEX.formatHex(root) + attributes + "02";
    CRC32 crc = new CRC32();
    crc.update(HEX.parseHex(payload));
    return HEX.parseHex(
        "82d818" + bytesHead(payload.length() / 2) + payload + uintHex(crc.getValue()));
  }

  /** The canonical CBOR head of an unsigned integer and its argument, as hexadecimal. */
  private static String uintHex(long value) {
    if (value < 24) {
      return String.format("%02x", value);
    }
    if (value < 0x100) {
      return String.format("18%02x", value);
    }
    if (value < 0x1_0000) {
      return String.format("19%04x", value);
    }
    return String.format("1a%08x", value);
  }

  /** The canonical CBOR head of a byte string of {@code length} bytes (below 256). */
  private static String bytesHead(int length) {
    return length < 24 ? String.format("%02x", 0x40 + length) : String.format("58%02x", length);
  }

  private static LedgerAccountingProvider.GenesisInputs inputs(
      long magic, RequiresNetworkMagic setting) {
    LedgerAccountingProvider.GenesisInputs base =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    String fixtureMagic = "\"protocolConsts\": { \"protocolMagic\": 2 }";
    assertTrue(base.byronJson().contains(fixtureMagic), "the fixture spells " + fixtureMagic);
    String byron =
        base.byronJson()
            .replace(fixtureMagic, "\"protocolConsts\": { \"protocolMagic\": " + magic + " }");
    return new LedgerAccountingProvider.GenesisInputs(
        byron, base.shelleyJson(), base.alonzoJson(), base.conwayJson(), SCHEDULE, setting);
  }

  private static LedgerAccountingGenesisSeed.Seeded seed(
      LedgerAccountingProvider.GenesisInputs inputs) {
    return LedgerAccountingGenesisSeed.seed(
        "BYRON",
        inputs.byronJson(),
        inputs.shelleyJson(),
        inputs.alonzoJson(),
        inputs.conwayJson(),
        inputs.requiresNetworkMagic(),
        LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7),
        new LedgerAccountingPreConwayState.EpochSchedule(0L, 0L, 86_400L, 86_400L));
  }

  private static String real(String network, String era) {
    String path = "/genesis-real/" + network + "-" + era + "-genesis.json";
    try (InputStream json =
        Regression_t19_avvm_redeem_address_carries_the_network_magic.class.getResourceAsStream(
            path)) {
      if (json == null) {
        throw new IllegalStateException("missing test resource " + path);
      }
      return new String(json.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
