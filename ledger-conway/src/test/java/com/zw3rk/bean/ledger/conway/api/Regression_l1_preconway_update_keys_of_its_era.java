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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.GenesisKeysFixture;
import com.zw3rk.bean.ledger.conway.UpdateProposals;
import com.zw3rk.bean.ledger.conway.api.PreConwayUpdateFold.Tx;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression (defect <b>L1</b>): a pre-Conway parameter update may name only the parameters of the
 * era of the block that carries it.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}: below decoder version 12 a {@code
 * PParamsUpdate} is {@code decode $ SparseKeyed …} over the keys of {@code eraPParams @era}, and
 * any other key is {@code invalidField}, which fails the decode of the transaction ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:262-291}, {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:159-160}). The era's
 * keys: Shelley, Allegra and Mary 0 to 16 ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/
 * PParams.hs:508-526}); Alonzo 0 to 14 and 16 to 24 ({@code Alonzo/PParams.hs:344-369}); Babbage 0
 * to 11, 14 and 16 to 24 ({@code Babbage/PParams.hs:204-227}). {@code
 * cardano-ledger-conway-1.22.1.0} has the same lists and the same decoder ({@code
 * Core/PParams.hs:245-264}, {@code Shelley/PParams.hs:488-506}, {@code Alonzo/PParams.hs:344-369},
 * {@code Babbage/PParams.hs:203-226}, {@code Coders.hs:159-160}).
 *
 * <p>The fixture ({@link PreConwayUpdateFold}) folds Shelley blocks (protocol major 2) through the
 * provider, with seven genesis keys, a quorum of five and epochs of 86400 slots: an update of epoch
 * 0 is enacted by the first block of epoch 1.
 */
final class Regression_l1_preconway_update_keys_of_its_era {

  private static final HexFormat HEX = HexFormat.of();
  private static final long FEE = 200_000L;
  private static final long VOTED_MIN_FEE_A = 99L;

  /**
   * Fails before the fix: a Shelley update that carries {@code coinsPerUTxOWord} (key 17, an Alonzo
   * parameter) beside {@code minFeeA} is not a Shelley {@code PParamsUpdate}, so the transaction
   * does not decode and its block is refused. The provider applied it and the boundary enacted the
   * {@code minFeeA} beside the foreign key.
   */
  @Test
  void aShelleyUpdateNamingAnAlonzoParameterIsRefused() {
    PreConwayUpdateFold fold = PreConwayUpdateFold.fromGenesis();
    Tx tx = updateOf(fold, fields(0, VOTED_MIN_FEE_A, 17, 34_482L));
    byte[] before = fold.provider.checkpoint();
    LedgerAccountingProvider.Block block = fold.block(10L, tx);

    CborException refusal =
        assertThrows(
            CborException.class,
            () ->
                fold.provider.apply(
                    block,
                    List.of(
                        GenesisKeysFixture.witnessSet(
                            tx.transactionId(), PreConwayUpdateFold.delegates(5)))));

    assertEquals(
        "protocol_param_update key 17 is not a parameter of the Shelley era (protocol major 2)",
        refusal.getMessage());
    assertArrayEquals(before, fold.provider.checkpoint(), "a refused block changes nothing");
    foldEmpty(fold, PreConwayUpdateFold.EPOCH_SLOTS + 1L);
    assertEquals(PreConwayUpdateFold.GENESIS_MIN_FEE_A, fold.minFeeA(), "nothing is enacted");
  }

  /** The valid neighbour: {@code minUTxOValue} (key 15) is a Shelley parameter. */
  @Test
  void aShelleyUpdateNamingAShelleyParameterIsEnacted() {
    PreConwayUpdateFold fold = PreConwayUpdateFold.fromGenesis();
    Tx tx = updateOf(fold, fields(0, VOTED_MIN_FEE_A, 15, 1_000_000L));
    LedgerAccountingProvider.Block block = fold.block(10L, tx);
    fold.provider.apply(
        block,
        List.of(
            GenesisKeysFixture.witnessSet(tx.transactionId(), PreConwayUpdateFold.delegates(5))));
    fold.applied(block, tx);

    foldEmpty(fold, PreConwayUpdateFold.EPOCH_SLOTS + 1L);

    assertEquals(VOTED_MIN_FEE_A, fold.minFeeA(), "the boundary enacts what the quorum signed");
  }

  // ---- the decoder, era by era ---------------------------------------------------------------

  /** Each era refuses the keys it does not have, beside a {@code minFeeA} it does have. */
  @Test
  void eachEraRefusesTheKeysItHasNoParameterFor() {
    for (int major : new int[] {2, 3, 4}) {
      for (int key = 17; key <= 24; key++) {
        assertRefusedAt(major, key);
      }
    }
    for (int major : new int[] {5, 6}) {
      assertRefusedAt(major, 15);
    }
    for (int major : new int[] {7, 8}) {
      assertRefusedAt(major, 12);
      assertRefusedAt(major, 13);
      assertRefusedAt(major, 15);
    }
  }

  /**
   * The valid neighbours: each era reads unsigned keys it has (a key's value type is not what this
   * rule judges), and without an era every pre-Conway key is read.
   */
  @Test
  void eachEraReadsTheKeysItHas() {
    for (int major : new int[] {2, 3, 4}) {
      assertReadAt(major, 15);
      assertReadAt(major, 16);
    }
    for (int major : new int[] {5, 6}) {
      assertReadAt(major, 16);
      assertReadAt(major, 17);
      assertReadAt(major, 22);
    }
    for (int major : new int[] {7, 8}) {
      assertReadAt(major, 6);
      assertReadAt(major, 17);
      assertReadAt(major, 24);
    }
    UpdateProposals.decodeParamsUpdate(fields(0, 1L, 15, 1L, 17, 1L, 24, 1L));
  }

  /**
   * Every parameter update mainnet made before Conway, read at the era of the epoch it was made in
   * (Shelley 208, Allegra 236, Mary 251, Alonzo 290, Babbage 365 to 506): none names a key of
   * another era. The fixture is that of {@code Regression_t6_mainnet_update_history_has_authority}.
   */
  @Test
  void everyMainnetUpdateNamesOnlyParametersOfItsEra() throws IOException {
    int read = 0;
    try (BufferedReader lines =
        new BufferedReader(
            new InputStreamReader(
                Regression_l1_preconway_update_keys_of_its_era.class.getResourceAsStream(
                    "/preconway-authority/mainnet-update-txs.tsv"),
                StandardCharsets.UTF_8))) {
      for (String line = lines.readLine(); line != null; line = lines.readLine()) {
        String[] row = line.split("\t");
        if (!row[0].equals("update")) {
          continue;
        }
        long epoch = Long.parseLong(row[1]);
        int major = epoch >= 365 ? 7 : epoch >= 290 ? 5 : epoch >= 251 ? 4 : epoch >= 236 ? 3 : 2;
        CborReader transaction = new CborReader(MemorySegment.ofArray(HEX.parseHex(row[4])));
        transaction.readArrayHeader();
        byte[] body = CborSegments.bytes(transaction.readRawItem());
        assertTrue(UpdateProposals.fromTxBody(body, major).isPresent(), row[3]);
        read++;
      }
    }
    assertEquals(62, read);
  }

  private static void assertRefusedAt(int major, int key) {
    byte[] update = fields(0, VOTED_MIN_FEE_A, key, 1L);
    CborException refusal =
        assertThrows(
            CborException.class,
            () -> UpdateProposals.decodeParamsUpdate(update, major),
            "key " + key + " at major " + major);
    assertTrue(
        refusal.getMessage().contains("key " + key + " is not a parameter"), refusal.getMessage());
  }

  private static void assertReadAt(int major, int key) {
    assertTrue(
        UpdateProposals.decodeParamsUpdate(fields(0, VOTED_MIN_FEE_A, key, 1L), major).has(key),
        "key " + key + " at major " + major);
  }

  // ---- fixture -------------------------------------------------------------------------------

  /** A {@code protocol_param_update} of unsigned fields, given as key, value, key, value, … */
  private static byte[] fields(long... keyValues) {
    CborWriter update = new CborWriter().writeMapHeader(keyValues.length / 2);
    for (int index = 0; index < keyValues.length; index += 2) {
      update.writeUInt(keyValues[index]).writeUInt(keyValues[index + 1]);
    }
    return update.toByteArray();
  }

  /**
   * A Shelley transaction on the fold's unspent output whose {@code update} has genesis keys 0 to 4
   * propose {@code paramsUpdate} for epoch 0: the body {@link PreConwayUpdateFold} builds, with
   * this update.
   */
  private static Tx updateOf(PreConwayUpdateFold fold, byte[] paramsUpdate) {
    String[] proposers = PreConwayUpdateFold.genesisKeys(5);
    CborWriter update = new CborWriter().writeArrayHeader(2).writeMapHeader(proposers.length);
    for (String proposer : proposers) {
      update.writeBytes(HEX.parseHex(proposer)).writeEncoded(paramsUpdate);
    }
    update.writeUInt(0L);
    PreConwayUpdateFold.Position at = fold.position();
    byte[] address = new byte[29];
    Arrays.fill(address, (byte) 0x31);
    address[0] = 0x60; // an enterprise key address of the test network
    long change = at.unspentCoin() - FEE;
    CborWriter body = new CborWriter().writeMapHeader(5);
    body.writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(at.unspent().transactionId())
        .writeUInt(at.unspent().index());
    body.writeUInt(1).writeArrayHeader(1).writeArrayHeader(2).writeBytes(address).writeUInt(change);
    body.writeUInt(2).writeUInt(FEE);
    body.writeUInt(3).writeUInt(1_000_000_000L);
    body.writeUInt(6).writeEncoded(update.toByteArray());
    byte[] encoded = body.toByteArray();
    return new Tx(encoded, Blake2b.hash256(encoded), change);
  }

  private static void foldEmpty(PreConwayUpdateFold fold, long slot) {
    LedgerAccountingProvider.Block block = fold.block(slot);
    fold.provider.apply(block);
    fold.applied(block);
  }
}
