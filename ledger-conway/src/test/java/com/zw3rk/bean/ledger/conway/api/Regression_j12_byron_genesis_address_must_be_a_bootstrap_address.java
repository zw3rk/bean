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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.byron.Base58;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.InputRef;
import java.util.Arrays;
import java.util.Map;
import java.util.function.Consumer;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;

/**
 * J12: a Byron genesis balance is funded only at an address the Byron decoder reads, a public-key
 * or redeem address whose attributes are a map. The seed checked the CRC and the 28-byte root and
 * then skipped the attributes and the address type without reading them, so an entry whose
 * attributes were not a map, or whose type was neither 0 nor 2, became a genesis output and was
 * taken out of the reserves, while {@code Addresses} classifies the same bytes as malformed.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, identical at {@code
 * cardano-ledger-conway-1.22.1.0}: a {@code nonAvvmBalances} key is read by {@code
 * decodeAddressBase58}, which is {@code decodeFull'} of an {@code Address} ({@code
 * eras/byron/ledger/impl/src/Cardano/Chain/Common/Address.hs:194-195, :233-243}); an address is
 * {@code decodeCrcProtected} of the triple root, attributes, type ({@code Address.hs:134-138,
 * :172-180}; {@code Common/CBOR.hs:125-140}); the attributes are {@code decCBOR @(Map Word8
 * ByteString)} with key 2 a canonical {@code Word32} ({@code Common/Attributes.hs:213-235}; {@code
 * Common/AddrAttributes.hs:121-143}); and the type is {@code 0} ({@code ATVerKey}) or {@code 2}
 * ({@code ATRedeem}), anything else {@code DecoderErrorUnknownTag} ({@code
 * Common/AddrSpendingData.hs:108-113}). The genesis UTxO is built from these decoded addresses
 * ({@code Genesis/NonAvvmBalances.hs:61-62}; {@code UTxO/GenesisUTxO.hs:16-32}).
 */
final class Regression_j12_byron_genesis_address_must_be_a_bootstrap_address {

  private static final LedgerAccountingProvider.EpochSchedule SCHEDULE =
      new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L);

  // ---- fails before the fix ------------------------------------------------------------------

  /**
   * Address types 1 and 3, attributes that are an array, an unsigned integer or a map with a
   * non-bytes value: each passed the CRC and root checks and was funded.
   */
  @Test
  void aBalanceAtAnAddressTheByronDecoderRefusesIsRefused() {
    Map<String, byte[]> refused =
        Map.of(
            "type 1", address(writer -> writer.writeMapHeader(0), 1L),
            "type 3", address(writer -> writer.writeMapHeader(0), 3L),
            "array attributes", address(writer -> writer.writeArrayHeader(0), 0L),
            "integer attributes", address(writer -> writer.writeUInt(0L), 0L),
            "attribute value not bytes",
                address(writer -> writer.writeMapHeader(1).writeUInt(2L).writeUInt(1L), 0L));
    refused.forEach(
        (what, address) -> {
          String base58 = Base58.encode(address);
          IllegalArgumentException decode =
              assertThrows(
                  IllegalArgumentException.class,
                  () -> LedgerAccountingGenesisSeed.decodeByronAddress(base58),
                  what + " must not decode as a Byron address");
          assertTrue(decode.getMessage().contains("Byron address"), decode.getMessage());

          LedgerAccountingProvider.GenesisInputs inputs = inputsFunding(base58);
          assertThrows(
              IllegalArgumentException.class,
              () -> LedgerAccountingGenesisSeed.parseByronGenesisUtxo(inputs.byronJson()),
              what + " must not become a genesis output");
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  LedgerAccountingProvider.fromGenesis(
                      LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs),
                      LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7),
                      inputs),
              what + " must not seed an accounting fold");
        });
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /**
   * A public-key or redeem address with empty attributes, and one carrying the testnet network
   * magic, decode to their own bytes and fund the output keyed by the hash of those bytes.
   */
  @Test
  void aPublicKeyOrRedeemAddressWithMapAttributesIsFunded() {
    Map<String, byte[]> accepted =
        Map.of(
            "type 0", address(writer -> writer.writeMapHeader(0), 0L),
            "type 2", address(writer -> writer.writeMapHeader(0), 2L),
            "type 0 with network magic 2",
                address(
                    writer ->
                        writer
                            .writeMapHeader(1)
                            .writeUInt(2L)
                            .writeBytes(new CborWriter().writeUInt(2L).toByteArray()),
                    0L));
    accepted.forEach(
        (what, address) -> {
          String base58 = Base58.encode(address);
          assertArrayEquals(
              address, LedgerAccountingGenesisSeed.decodeByronAddress(base58), what + " decodes");
          Map<InputRef, Long> utxo =
              LedgerAccountingGenesisSeed.parseByronGenesisUtxo(inputsFunding(base58).byronJson());
          assertEquals(
              1_000L, utxo.get(new InputRef(Blake2b.hash256(address), 0L)), what + " is funded");
          assertEquals(3, utxo.size(), what + ": the fixture's two outputs and this one");
        });
  }

  /** A Byron address over a 28-byte root with the given attributes and type, CRC-protected. */
  private static byte[] address(Consumer<CborWriter> attributes, long type) {
    byte[] root = new byte[28];
    Arrays.fill(root, (byte) 0x5a);
    CborWriter payloadWriter = new CborWriter().writeArrayHeader(3).writeBytes(root);
    attributes.accept(payloadWriter);
    byte[] payload = payloadWriter.writeUInt(type).toByteArray();
    CRC32 crc = new CRC32();
    crc.update(payload);
    return new CborWriter()
        .writeArrayHeader(2)
        .writeCborInCbor(payload)
        .writeUInt(crc.getValue())
        .toByteArray();
  }

  /** The fixture genesis with one more non-AVVM balance of 1000 lovelace at {@code base58}. */
  private static LedgerAccountingProvider.GenesisInputs inputsFunding(String base58) {
    LedgerAccountingProvider.GenesisInputs base =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    String anchor = "\"nonAvvmBalances\": {";
    assertTrue(base.byronJson().contains(anchor), "the fixture has a non-AVVM block");
    String byron = base.byronJson().replace(anchor, anchor + "\n    \"" + base58 + "\": \"1000\",");
    return new LedgerAccountingProvider.GenesisInputs(
        byron, base.shelleyJson(), base.alonzoJson(), base.conwayJson(), SCHEDULE);
  }
}
