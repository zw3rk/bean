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
package com.zw3rk.bean.cbor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.TxPartGrammar.Part;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * N3: the native scripts of an {@code auxiliary_data} item are typed wherever a transaction part is
 * walked, so a block (or a Dijkstra sub-transaction) that carries a malformed one is refused as a
 * block.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}. A block body decodes every auxiliary-data item
 * while it decodes the block ({@code auxDataMap <- decCBOR}, {@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:226-228}). Both forms that hold
 * scripts decode each one as the era's native script: the list form {@code [metadata, scripts]} by
 * {@code decodeStrictSeq decCBOR} ({@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:
 * 245-252}; Allegra and Mary {@code eras/allegra/impl/src/Cardano/Ledger/Allegra/TxAuxData.hs:
 * 186-210}), the tag-259 map by its field 1 ({@code TxAuxData.hs:292-295}). A native script is the
 * record-sum {@code Summands "TimelockRaw"} ({@code
 * eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:235-245}): tag 0 holds a {@code KeyHash},
 * which is a 28-byte {@code Hash} ({@code packByteString}, {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:547-553}); a definite
 * header must equal the record size and an indefinite one must end on the break ({@code
 * decodeRecordSum}, {@code Decoding/Decoder.hs:660-664, :690-698}); any tag above 5 is {@code
 * Invalid} ({@code Scripts.hs:245}). A sub-transaction's auxiliary data is decoded by the same
 * decoder ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:180-184}).
 *
 * <p>The tag the relays run, {@code cardano-ledger-conway-1.22.1.0}, has the same rule for every
 * decoder version below 12: {@code Alonzo/BlockBody/Internal.hs:223-225}, {@code
 * Alonzo/TxAuxData.hs:212-219, :227-230}, {@code Allegra/TxAuxData.hs:182-206}, {@code
 * Allegra/Scripts.hs:211-221}, {@code Decoding/Decoder.hs:635-639, :665-672}; its {@code Hash}
 * decoder is the class default of cardano-crypto-class ({@code Decoding/DecCBOR.hs:479}), which
 * fails unless the string is exactly the digest size ({@code packedBytesSizeGuard}).
 *
 * <p>Before the fix the walk skipped the scripts as one item, and no reader on the block path typed
 * them. Hand-built inputs; no dataset byte is used.
 */
final class TxPartGrammarAuxNativeScriptTest {

  private static final HexFormat HEX = HexFormat.of();

  private static final int CONWAY = 9;
  private static final int DIJKSTRA = 12;

  private static byte[] hex(String spaced) {
    return HEX.parseHex(spaced.replace(" ", ""));
  }

  /** A definite byte string of {@code n} bytes, as hex. */
  private static String bytes(int n) {
    String head = n < 24 ? String.format("%02x", 0x40 + n) : "58" + String.format("%02x", n);
    return head + "1c".repeat(n);
  }

  /** {@code [0, keyhash]} with a key hash of {@code n} bytes. */
  private static String pubkey(int n) {
    return "82 00 " + bytes(n);
  }

  /** The list form {@code [metadata, [script]]} with empty metadata. */
  private static String listForm(String script) {
    return "82 a0 81 " + script;
  }

  /** The tag-259 form {@code #6.259({1: [script]})}. */
  private static String tagForm(String script) {
    return "d9 0103 a1 01 81 " + script;
  }

  private static void refused(String aux, int version) {
    assertThrows(
        CborException.class,
        () -> TxPartGrammar.check(hex(aux), Part.AUXILIARY_DATA, version),
        aux + " @" + version);
  }

  private static void accepted(String aux, int version) {
    assertDoesNotThrow(
        () -> TxPartGrammar.check(hex(aux), Part.AUXILIARY_DATA, version), aux + " @" + version);
  }

  private static void refusedAtBoth(String script) {
    for (int version : new int[] {CONWAY, DIJKSTRA}) {
      refused(listForm(script), version);
      refused(tagForm(script), version);
    }
  }

  private static void acceptedAtBoth(String script) {
    for (int version : new int[] {CONWAY, DIJKSTRA}) {
      accepted(listForm(script), version);
      accepted(tagForm(script), version);
    }
  }

  // ---- (-) the defect: a key hash that is not 28 bytes ---------------------------------------

  @Test
  void aKeyHashThatIsNot28BytesIsRefusedInBothForms() {
    for (int size : new int[] {0, 1, 27, 29, 32}) {
      refusedAtBoth(pubkey(size));
    }
  }

  @Test
  void aShortKeyHashIsRefusedAtAnyDepth() {
    refusedAtBoth("82 01 81 " + pubkey(27)); // script_all
    refusedAtBoth("82 02 82 " + pubkey(28) + pubkey(27)); // script_any beside a real key
    refusedAtBoth("83 03 01 81 " + pubkey(27)); // script_n_of_k
    refusedAtBoth("82 01 81 82 02 81 " + pubkey(1)); // two levels down
  }

  @Test
  void theSecondScriptOfTheListIsTypedToo() {
    for (int version : new int[] {CONWAY, DIJKSTRA}) {
      refused("82 a0 82 " + pubkey(28) + pubkey(27), version);
      refused("d9 0103 a1 01 82 " + pubkey(28) + pubkey(27), version);
    }
  }

  // ---- (-) the same decoder's other refusals --------------------------------------------------

  @Test
  void aNativeScriptWithTheWrongFieldCountIsRefused() {
    refusedAtBoth("83 00 " + bytes(28) + " 00"); // [0, keyhash, extra]
    refusedAtBoth("81 04"); // [4]: the slot is missing
    refusedAtBoth("83 01 80 00"); // [1, [], extra]
    refusedAtBoth("82 03 01"); // [3, 1]: the script list is missing
    refusedAtBoth("9f 00 " + bytes(28) + " 00 ff"); // indefinite, an extra term before the break
  }

  @Test
  void anUnknownNativeScriptTagIsRefused() {
    refusedAtBoth("82 07 00");
    // tag 6 (a Dijkstra guard) exists from decoder version 12 only
    refused(listForm("82 06 82 00 " + bytes(28)), CONWAY);
    refused(tagForm("82 06 82 00 " + bytes(28)), CONWAY);
  }

  @Test
  void aScriptsFieldThatIsNotAListIsRefused() {
    for (int version : new int[] {CONWAY, DIJKSTRA}) {
      refused("82 a0 00", version);
      refused("82 a0 a0", version);
      refused("d9 0103 a1 01 00", version);
      refused("82 a0 81 00", version); // a script that is not a record
    }
  }

  @Test
  void aChunkedKeyHashIsRefusedBelowDecoderVersion12() {
    String chunked = "82 00 5f " + bytes(28) + " ff";
    refused(listForm(chunked), CONWAY);
    refused(tagForm(chunked), CONWAY);
    accepted(listForm(chunked), DIJKSTRA);
    accepted(tagForm(chunked), DIJKSTRA);
  }

  // ---- (-) every path that walks a part -------------------------------------------------------

  @Test
  void aBlocksAuxiliaryDataSetIsRefused() {
    for (String aux : new String[] {listForm(pubkey(27)), tagForm(pubkey(27))}) {
      assertThrows(
          CborException.class, () -> TxPartGrammar.auxiliaryDataSet(hex("a1 00 " + aux), CONWAY));
      assertThrows(
          CborException.class,
          () -> TxPartGrammar.skipBodySegment(reader(hex("a1 00 " + aux)), 2, CONWAY));
    }
  }

  /** {@code {0: [], 1: [], 2: 0, 23: [[{0: [], 1: []}, {}, aux]]}}. */
  private static String bodyWithSubTransactionAux(String aux) {
    return "a4 00 80 01 80 02 00 17 81 83 a2 00 80 01 80 a0 " + aux;
  }

  @Test
  void aSubTransactionsAuxiliaryDataIsRefused() {
    for (String aux : new String[] {listForm(pubkey(27)), tagForm(pubkey(27))}) {
      assertThrows(
          CborException.class,
          () -> TxPartGrammar.check(hex(bodyWithSubTransactionAux(aux)), Part.BODY, DIJKSTRA),
          aux);
    }
  }

  // ---- (+) the valid neighbours ---------------------------------------------------------------

  @Test
  void a28ByteKeyHashIsAcceptedInBothFormsAtAnyDepth() {
    acceptedAtBoth(pubkey(28));
    acceptedAtBoth("82 01 81 " + pubkey(28));
    acceptedAtBoth("82 02 82 " + pubkey(28) + pubkey(28));
    acceptedAtBoth("83 03 01 81 " + pubkey(28));
    acceptedAtBoth("83 03 20 80"); // m = -1 is an Int
    acceptedAtBoth("82 01 80"); // script_all of nothing
  }

  @Test
  void timeLocksAndIndefiniteSpellingsAreAccepted() {
    acceptedAtBoth("82 04 05"); // invalid_before 5
    acceptedAtBoth("82 05 1b ffffffffffffffff"); // invalid_hereafter 2^64 - 1
    acceptedAtBoth("9f 00 " + bytes(28) + " ff"); // indefinite record, the break after the fields
    acceptedAtBoth("82 01 9f " + pubkey(28) + " ff"); // indefinite sub-script list
    for (int version : new int[] {CONWAY, DIJKSTRA}) {
      accepted("82 a0 80", version); // no scripts
      accepted("82 a0 9f " + pubkey(28) + " ff", version); // indefinite script list
      accepted("d9 0103 a1 01 80", version);
      accepted("d9 0103 a2 00 a0 01 81 " + pubkey(28), version); // metadata beside the scripts
      accepted("a1 01 02", version); // Shelley metadata holds no script
    }
  }

  @Test
  void theGuardArmIsAcceptedFromDecoderVersion12() {
    accepted(listForm("82 06 82 00 " + bytes(28)), DIJKSTRA);
    accepted(tagForm("82 06 82 01 " + bytes(28)), DIJKSTRA);
    refused(listForm("82 06 82 00 " + bytes(27)), DIJKSTRA);
    refused(tagForm("82 06 82 02 " + bytes(28)), DIJKSTRA); // credential tag 2 does not exist
  }

  @Test
  void theValidNeighboursPassEveryPathThatWalksAPart() {
    for (String aux : new String[] {listForm(pubkey(28)), tagForm(pubkey(28))}) {
      assertEquals(1, TxPartGrammar.auxiliaryDataSet(hex("a1 00 " + aux), CONWAY).size());
      assertDoesNotThrow(
          () -> TxPartGrammar.check(hex(bodyWithSubTransactionAux(aux)), Part.BODY, DIJKSTRA));
    }
  }

  /** {@link TxPartGrammar#normalize} only rewrites record headers: it never judges a script. */
  @Test
  void normalizeNeverRefuses() {
    for (String aux : new String[] {listForm(pubkey(27)), "9f ff a0 81 " + pubkey(27)}) {
      byte[] normalized = TxPartGrammar.normalize(hex(aux), Part.AUXILIARY_DATA);
      assertEquals(hex(aux).length, normalized.length);
    }
    byte[] plain = hex(tagForm(pubkey(27)));
    assertArrayEquals(plain, TxPartGrammar.normalize(plain, Part.AUXILIARY_DATA));
  }

  private static CborReader reader(byte[] bytes) {
    return new CborReader(java.lang.foreign.MemorySegment.ofArray(bytes));
  }
}
