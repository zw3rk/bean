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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.TxPartGrammar.Part;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * HC50: the walk's {@code sequence} took the set tag 258 before every list it reads, at every
 * decoder version. Upstream takes the tag only where the field is a set at that version
 * (cardano-ledger {@code a8202cd7f3}, {@code cardano-ledger-conway-1.22.1.0} the same):
 *
 * <ul>
 *   <li>body key 1, outputs, is a {@code StrictSeq} in every era ({@code Shelley/TxBody.hs:108} …
 *       {@code Conway/TxBody.hs:127}, {@code Dijkstra/TxBody.hs:171}), read by {@code
 *       decodeStrictSeq} = {@code decodeCollection decodeListLenOrIndef}, which fails on a tag
 *       ({@code Decoding/Decoder.hs:1146-1147}): refused at every version;
 *   <li>body key 4, certificates, is a {@code StrictSeq} from Shelley to Babbage ({@code
 *       Babbage/TxBody.hs:133}) and an {@code OSet} from Conway ({@code Conway/TxBody.hs:130}),
 *       whose {@code decodeOSet} starts with {@code allowTag setTag} ({@code
 *       Data/OSet/Strict.hs:109-116}, {@code Decoder.hs:1073-1075}): refused below version 9, read
 *       from 9;
 *   <li>witness key 4, Plutus data, is {@code decodeList} below version 9 and {@code allowTag
 *       setTag} from 9 ({@code Alonzo/TxWits.hs:337-350}): refused below 9, read from 9.
 * </ul>
 *
 * Every Shelley-to-Babbage ledger that produced the chain read these fields with {@code
 * decodeListLenOrIndef} too (the 2020 Shelley ledger {@code 19edce3fdd}: {@code
 * Shelley/Spec/Ledger/TxData.hs:803-819} over {@code Serialization.hs:208-212, :247-248}), so no
 * block of chain history carries the tag there.
 */
final class Regression_hc50_set_tag_only_on_set_fields_at_their_version {

  private static final HexFormat HEX = HexFormat.of();

  private static final int[] PRE_CONWAY = {2, 3, 4, 5, 7};
  private static final int[] CONWAY_ON = {9, 12};

  /** {@code {key: 258([])}}. */
  private static byte[] tagged(int key) {
    return HEX.parseHex("a1" + String.format("%02x", key) + "d9010280");
  }

  /** {@code {key: []}}. */
  private static byte[] untagged(int key) {
    return HEX.parseHex("a1" + String.format("%02x", key) + "80");
  }

  /** {@code {1: 258([[addr, coin]])}}: one legacy output inside the tag. */
  private static final byte[] TAGGED_OUTPUT =
      HEX.parseHex("a101" + "d90102" + "81" + "82" + "4401020304" + "1a000f4240");

  /** (−) A tagged outputs array is refused at every version: a StrictSeq takes no tag. */
  @Test
  void taggedOutputsAreRefusedAtEveryVersion() {
    for (int v : new int[] {2, 3, 4, 5, 7, 9, 12}) {
      assertThrows(
          CborException.class, () -> TxPartGrammar.check(tagged(1), Part.BODY, v), "v" + v);
      assertThrows(
          CborException.class, () -> TxPartGrammar.check(TAGGED_OUTPUT, Part.BODY, v), "v" + v);
    }
  }

  /** (−) Tagged certificates are refused below Conway: a StrictSeq there. */
  @Test
  void taggedCertificatesAreRefusedBeforeConway() {
    for (int v : PRE_CONWAY) {
      assertThrows(
          CborException.class, () -> TxPartGrammar.check(tagged(4), Part.BODY, v), "v" + v);
    }
  }

  /** (+) From Conway the certificates are an OSet, and the tag is allowed. */
  @Test
  void taggedCertificatesReadFromConway() {
    for (int v : CONWAY_ON) {
      assertDoesNotThrow(() -> TxPartGrammar.check(tagged(4), Part.BODY, v), "v" + v);
    }
  }

  /** (+) The proposal procedures (an OSet, Conway on) keep the tag. */
  @Test
  void taggedProposalProceduresRead() {
    for (int v : CONWAY_ON) {
      assertDoesNotThrow(() -> TxPartGrammar.check(tagged(20), Part.BODY, v), "v" + v);
    }
  }

  /** (−) Tagged Plutus data in a witness set is refused below Conway; (+) read from it. */
  @Test
  void taggedPlutusDataFollowsTheVersion() {
    for (int v : PRE_CONWAY) {
      assertThrows(
          CborException.class, () -> TxPartGrammar.check(tagged(4), Part.WITNESS_SET, v), "v" + v);
    }
    for (int v : CONWAY_ON) {
      assertDoesNotThrow(() -> TxPartGrammar.check(tagged(4), Part.WITNESS_SET, v), "v" + v);
    }
  }

  /** (+) The untagged forms read at every version. */
  @Test
  void untaggedListsReadAtEveryVersion() {
    for (int v : new int[] {2, 3, 4, 5, 7, 9, 12}) {
      for (int key : new int[] {1, 4}) {
        assertDoesNotThrow(() -> TxPartGrammar.check(untagged(key), Part.BODY, v), "v" + v);
      }
      assertDoesNotThrow(() -> TxPartGrammar.check(untagged(4), Part.WITNESS_SET, v), "v" + v);
    }
  }

  /** (+) {@link TxPartGrammar#normalize} judges nothing: a tagged list is no reason to refuse. */
  @Test
  void normalizeStillRefusesNothing() {
    byte[] body =
        HEX.parseHex("a101" + "d90102" + "9f" + "82" + "4401020304" + "1a000f4240" + "ff");
    assertArrayEquals(body, TxPartGrammar.normalize(body, Part.BODY));
  }
}
