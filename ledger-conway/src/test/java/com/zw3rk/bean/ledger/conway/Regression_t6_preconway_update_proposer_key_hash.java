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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.UpdateProposals.Update;
import java.util.HexFormat;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Regression (defect <b>T6</b>, the decoder part): the key of a pre-Conway proposal was read as a
 * byte string of any length and stored as a genesis vote.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}. The proposals are a {@code Map (KeyHash
 * GenesisRole) (PParamsUpdate era)} ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:270-271, :290}); a {@code KeyHash} is a
 * {@code Hash ADDRHASH}, Blake2b-224 ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Keys/Internal.hs:132-136}), and a hash decodes from a
 * byte string of exactly its size ({@code packByteString}, {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:547-553}), which below
 * decoder version 12 is a definite string ({@code decodeBytes}, {@code
 * Decoding/Decoder.hs:358-363}). The same at {@code cardano-ledger-conway-1.22.1.0} ({@code
 * Shelley/PParams.hs:269-270, :287}, {@code Hashes.hs:124, :162-163}, {@code
 * Decoding/DecCBOR.hs:479} over {@code FromCBOR (Hash h a)}).
 *
 * <p>This is the length rule only. That every key is one of the genesis keys ({@code
 * Shelley/Rules/Ppup.hs:163-168}) and that its delegate signed the transaction ({@code
 * Shelley/UTxO.hs:188-201}) are not checked by this decoder.
 */
final class Regression_t6_preconway_update_proposer_key_hash {

  private static final HexFormat HEX = HexFormat.of();

  /** {@code {0: 44}}: one proposed value. */
  private static final String PROPOSAL = "a100182c";

  /** A body {@code {6: [{key: {0: 44}}, 5]}} whose proposal key is the given CBOR item. */
  private static byte[] bodyWithKey(String keyItemHex) {
    return HEX.parseHex("a10682a1" + keyItemHex + PROPOSAL + "05");
  }

  private static void assertRefused(String keyItemHex) {
    assertThrows(
        RuntimeException.class,
        () -> UpdateProposals.fromTxBody(bodyWithKey(keyItemHex)),
        keyItemHex);
  }

  // ---- fails before the fix ------------------------------------------------------------------

  /** A key of 27, 29, 32 or no bytes is not a key hash: the update does not decode. */
  @Test
  void aProposalKeyOfAnotherLengthIsRefused() {
    assertRefused("581b" + "aa".repeat(27));
    assertRefused("581d" + "aa".repeat(29));
    assertRefused("5820" + "aa".repeat(32));
    assertRefused("40");
  }

  /** Below decoder version 12 the hash is a definite byte string: 28 bytes in chunks are not. */
  @Test
  void aChunkedProposalKeyIsRefused() {
    assertRefused("5f" + "4e" + "aa".repeat(14) + "4e" + "aa".repeat(14) + "ff");
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /** A 28-byte key decodes as before, keyed by its hex. */
  @Test
  void aKeyHashOf28BytesStillDecodes() {
    String key = "aa".repeat(28);
    Update update = UpdateProposals.fromTxBody(bodyWithKey("581c" + key)).orElseThrow();
    assertEquals(Set.of(key), update.byGenesisKey().keySet());
    assertEquals(5L, update.targetEpoch());
  }
}
