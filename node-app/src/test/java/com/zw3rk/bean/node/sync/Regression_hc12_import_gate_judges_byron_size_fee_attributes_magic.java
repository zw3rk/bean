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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.byron.ByronAddress;
import com.zw3rk.bean.ledger.byron.ByronGenesisUtxo;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * HC12 (c): the from-genesis import gate refuses a Byron transaction that the node's {@code
 * validateTxAux} / {@code validateTx} refuses (cardano-ledger a8202cd7f3, identical at c3a0e07e89,
 * {@code eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Validation.hs:183-295}): above {@code
 * maxTxSize}, below the minimum fee, 128 or more bytes of unknown attributes, or an output of
 * another network. The parameters are the Byron genesis's {@code blockVersionData}.
 *
 * <p>Uses only the store's public surface, so it runs unchanged against the parent commit, where
 * the gate judged a Byron transaction by its inputs and value alone and stored every negative
 * below.
 */
final class Regression_hc12_import_gate_judges_byron_size_fee_attributes_magic {

  // A real preview Byron address (attribute 2 = magic 2), funded at genesis.
  private static final String FUNDED =
      "FHnt4NL7yPXvDWHa8bVs73UEUdJd64VxWXSFNqetECtYfTd9TtJguJ14Lu3feth";
  private static final byte[] VOUCHER_KEY = SyntheticConwayChain.filled(32, 0x7A);
  private static final byte[] BYRON_GENESIS_HASH = SyntheticConwayChain.filled(32, 0x5F);
  private static final long FUNDED_COIN = 30_000_000_000_000_000L;
  private static final long VOUCHER_COIN = 7_000_000L;

  /** The Byron genesis: protocol magic 2, with or without blockVersionData. */
  private static Path byronGenesis(Path dir, boolean withParameters) throws IOException {
    String json =
        "{\"protocolConsts\":{\"k\":432,\"protocolMagic\":2},\"startTime\":1666656000,"
            + (withParameters
                ? "\"blockVersionData\":{\"maxTxSize\":\"4096\",\"txFeePolicy\":"
                    + "{\"summand\":\"155381000000000\",\"multiplier\":\"43946000000\"}},"
                : "")
            + "\"nonAvvmBalances\":{\""
            + FUNDED
            + "\":\""
            + FUNDED_COIN
            + "\"},\"avvmDistr\":{\""
            + Base64.getUrlEncoder().encodeToString(VOUCHER_KEY)
            + "\":\""
            + VOUCHER_COIN
            + "\"}}";
    return Files.writeString(dir.resolve("byron-genesis.json"), json);
  }

  private static ChainStore store(ImmutableDb db, Path dir, boolean withParameters)
      throws IOException {
    return FromGenesisSyncMain.openStore(
        FromGenesisSyncMain.Options.parse(
            new String[] {
              "--magic",
              "2",
              "--expected-utxo",
              "1024",
              "--genesis-hash",
              HexFormat.of().formatHex(BYRON_GENESIS_HASH),
              "--byron-genesis",
              byronGenesis(dir, withParameters).toString()
            }),
        db);
  }

  private static byte[] funded() {
    return ByronAddress.fromBase58(FUNDED).toCbor();
  }

  private static byte[] fundedTxId() {
    return Blake2b.hash256(funded());
  }

  private static byte[] voucherTxId() {
    // CN130: this fixture is a magic-2 (preview-style) genesis; its redeem addresses carry the magic.
    return Blake2b.hash256(
        ByronGenesisUtxo.redeemAddress(VOUCHER_KEY, java.util.OptionalLong.of(2L)));
  }

  /** A Byron address with root zero, the given attributes, type 0. */
  private static byte[] address(long[] keys, byte[][] values) {
    CborWriter w = new CborWriter().writeMapHeader(keys.length);
    for (int i = 0; i < keys.length; i++) {
      w.writeUInt(keys[i]).writeBytes(values[i]);
    }
    return ByronAddress.encode(new byte[28], w.toByteArray(), 0);
  }

  private static byte[] magic(long m) {
    return new CborWriter().writeUInt(m).toByteArray();
  }

  /** {@code [[txin], [txout...], attributes]}: one input, {@code coin} to each output. */
  private static byte[] tx(
      byte[] spent, List<byte[]> outputs, long coinEach, byte[] attributesCbor) {
    byte[] outRef =
        new CborWriter().writeArrayHeader(2).writeBytes(spent).writeUInt(0).toByteArray();
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(3)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeCborInCbor(outRef)
            .writeArrayHeader(outputs.size());
    for (byte[] a : outputs) {
      w.writeArrayHeader(2).writeEncoded(a).writeUInt(coinEach);
    }
    return w.writeEncoded(attributesCbor).toByteArray();
  }

  private static byte[] noAttributes() {
    return new CborWriter().writeMapHeader(0).toByteArray();
  }

  /** Store the chain start (EBB) and one main block carrying {@code byronTx}. */
  private static long storeChainStartWith(Path dir, boolean withParameters, byte[] byronTx)
      throws IOException {
    byte[] ebb = SyntheticByronChain.boundary(0, BYRON_GENESIS_HASH);
    byte[] main = SyntheticTxChain.byronMain(0, 0, SyntheticByronChain.hashOf(ebb), byronTx);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = store(db, dir, withParameters);
      try {
        store.applyAndStore(List.of(ebb, main));
      } finally {
        assertEquals(0, store.replay().danglingInputs(), "fixture: every input resolves");
        assertEquals(0, store.replay().conservationViolations(), "fixture: value is conserved");
      }
      return db.size();
    }
  }

  private static void assertRefused(Path dir, byte[] byronTx, String check) {
    ProtocolException refused =
        assertThrows(ProtocolException.class, () -> storeChainStartWith(dir, true, byronTx));
    assertTrue(refused.getMessage().contains(check), refused.getMessage());
  }

  // ------------------------------------------------------------------ positive controls

  @Test
  void aTransactionThatPaysTheMinimumFeeIsStored(@TempDir Path dir) throws IOException {
    // 1 ADA fee for a ~100-byte transaction: well above 155381 + 43.946 * size.
    byte[] t = tx(fundedTxId(), List.of(funded()), FUNDED_COIN - 1_000_000, noAttributes());
    assertEquals(2, storeChainStartWith(dir, true, t));
  }

  @Test
  void aRedemptionPaysNoMinimumFee(@TempDir Path dir) throws IOException {
    // Every input is a redeem (AVVM) address: the minimum fee is zero (isRedeemUTxO).
    byte[] t = tx(voucherTxId(), List.of(funded()), VOUCHER_COIN, noAttributes());
    assertEquals(2, storeChainStartWith(dir, true, t));
  }

  @Test
  void withoutBlockVersionDataTheFeeAndSizeAbstain(@TempDir Path dir) throws IOException {
    // No genesis parameters: the fold cannot know the policy in force, so it accepts.
    byte[] t = tx(fundedTxId(), List.of(funded()), FUNDED_COIN - 1_000, noAttributes());
    assertEquals(2, storeChainStartWith(dir, false, t));
  }

  // ------------------------------------------------------------------ negatives

  @Test
  void aFeeBelowTheMinimumIsRefused(@TempDir Path dir) {
    byte[] t = tx(fundedTxId(), List.of(funded()), FUNDED_COIN - 1_000, noAttributes());
    assertRefused(dir, t, "TxValidationFeeTooSmall");
  }

  @Test
  void aTransactionAboveMaxTxSizeIsRefused(@TempDir Path dir) {
    List<byte[]> outs = new ArrayList<>();
    for (int i = 0; i < 100; i++) {
      outs.add(funded());
    }
    byte[] t = tx(fundedTxId(), outs, 1_000_000, noAttributes());
    assertTrue(t.length > 4096, "fixture: " + t.length);
    assertRefused(dir, t, "TxValidationTxTooLarge");
  }

  @Test
  void unknownTransactionAttributesOf128BytesAreRefused(@TempDir Path dir) {
    byte[] attributes =
        new CborWriter().writeMapHeader(1).writeUInt(9).writeBytes(new byte[128]).toByteArray();
    byte[] t = tx(fundedTxId(), List.of(funded()), FUNDED_COIN - 1_000_000, attributes);
    assertRefused(dir, t, "TxValidationUnknownAttributes");
  }

  @Test
  void unknownAddressAttributesOf128BytesAreRefused(@TempDir Path dir) {
    byte[] out = address(new long[] {2, 7}, new byte[][] {magic(2), new byte[128]});
    byte[] t = tx(fundedTxId(), List.of(out), FUNDED_COIN - 1_000_000, noAttributes());
    assertRefused(dir, t, "TxValidationUnknownAddressAttributes");
  }

  @Test
  void anOutputWithoutTheNetworksMagicIsRefused(@TempDir Path dir) {
    // HC12-L1: the store's fold knows the network's RequiresNetworkMagic from its protocol magic
    // (magic 2 is preview: RequiresMagic), so an output without attribute 2 is refused. Before,
    // the setting reached no production fold and this output was accepted (abstained).
    byte[] out = address(new long[] {}, new byte[][] {});
    byte[] t = tx(fundedTxId(), List.of(out), FUNDED_COIN - 1_000_000, noAttributes());
    assertRefused(dir, t, "TxValidationNetworkMagicMismatch");
  }

  @Test
  void anOutputOfAnotherNetworkIsRefused(@TempDir Path dir) {
    // Magic 5 on a magic-2 network: refused whatever the node configuration's
    // RequiresNetworkMagic, which this tool does not read.
    byte[] out = address(new long[] {2}, new byte[][] {magic(5)});
    byte[] t = tx(fundedTxId(), List.of(out), FUNDED_COIN - 1_000_000, noAttributes());
    assertRefused(dir, t, "TxValidationNetworkMagicMismatch");
  }
}
