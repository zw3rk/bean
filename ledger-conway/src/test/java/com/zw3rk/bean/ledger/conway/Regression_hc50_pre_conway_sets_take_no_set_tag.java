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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bodyWith;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.keyCredential;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.rewardAccount;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.zeros;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * HC50, the typed layer: {@link ConwayCbor#forEachSetItem} took the set tag 258 before every set
 * and list, including those of a pre-Conway body (read with {@code preConway = true}). Below
 * decoder version 9 upstream takes no tag on any of them (cardano-ledger {@code a8202cd7f3}; {@code
 * cardano-ledger-conway-1.22.1.0} the same):
 *
 * <ul>
 *   <li>certificates: {@code StrictSeq} ({@code Babbage/TxBody.hs:133}), {@code decodeStrictSeq}
 *       ({@code Decoding/Decoder.hs:1146-1147});
 *   <li>inputs, collateral, reference inputs, required signers, pool owners: {@code Set}, read by
 *       {@code decodeSet}, which below 9 is {@code Set.fromList <$> decodeCollection
 *       decodeListLenOrIndef} — "set tag 258 is not permitted" ({@code Decoder.hs:929-952});
 *   <li>witness keys 0 to 4: {@code decodeList} below 9 ({@code Alonzo/TxWits.hs:337-350, :629-634,
 *       :654-672, :690-702, :733-765}; Shelley's {@code Shelley/TxWits.hs:255-275}).
 * </ul>
 *
 * From Conway every one of them allows the tag ({@code allowTag setTag}).
 */
final class Regression_hc50_pre_conway_sets_take_no_set_tag {

  private static final byte[] TAG = hex("d90102");
  private static final byte[] INPUT = cat(hex("825820"), zeros(32), hex("00"));
  private static final byte[] KEY_HASH = cat(hex("581c"), zeros(28));
  private static final byte[] REGISTRATION = cat(hex("8200"), keyCredential());

  private static byte[] tagged(byte[] item) {
    return cat(TAG, hex("81"), item);
  }

  private static byte[] untagged(byte[] item) {
    return cat(hex("81"), item);
  }

  /** {@code [3, operator, vrf, 0, 0, 1/2, reward_account, owners, [], null]}. */
  private static byte[] pool(byte[] owners) {
    return cat(
        hex("8a03"),
        cat(hex("581c"), zeros(28)),
        cat(hex("5820"), zeros(32)),
        hex("0000d81e820102"),
        rewardAccount(),
        owners,
        hex("80f6"));
  }

  /** {@code {0: inputs, 1: [], 2: 0}} with {@code inputs} as given. */
  private static byte[] bodyWithInputs(byte[] inputs) {
    return cat(hex("a300"), inputs, hex("01800200"));
  }

  /** Bodies whose one set or list carries the tag (with {@code tag}) or not. */
  private static Map<String, byte[]> bodies(boolean tag) {
    java.util.function.Function<byte[], byte[]> list =
        tag ? item -> tagged(item) : item -> untagged(item);
    return Map.of(
        "inputs (0)", bodyWithInputs(list.apply(INPUT)),
        "certificates (4)", bodyWith(4, list.apply(REGISTRATION)),
        "collateral (13)", bodyWith(13, list.apply(INPUT)),
        "required signers (14)", bodyWith(14, list.apply(KEY_HASH)),
        "reference inputs (18)", bodyWith(18, list.apply(INPUT)),
        "pool owners", bodyWith(4, untagged(pool(list.apply(KEY_HASH)))));
  }

  private static void preConway(byte[] body) {
    ConwayTx.decodeBody(body, true, ConwayTx.BodyLevel.TOP_LEVEL, 7);
  }

  /** (−) Each tagged set of a pre-Conway body is refused, on both decode entries. */
  @Test
  void aTaggedSetIsRefusedBeforeConway() {
    bodies(true)
        .forEach(
            (field, body) -> {
              assertThrows(RuntimeException.class, () -> preConway(body), field);
              assertThrows(RuntimeException.class, () -> ConwayTx.decodeBody(body, true), field);
            });
  }

  /** (+) The same tagged sets decode in Conway. */
  @Test
  void aTaggedSetDecodesInConway() {
    bodies(true)
        .forEach(
            (field, body) ->
                assertDoesNotThrow(
                    () -> ConwayTx.decodeBody(body, false, ConwayTx.BodyLevel.TOP_LEVEL, 9),
                    field));
  }

  /** (+) The untagged lists decode before Conway. */
  @Test
  void anUntaggedSetDecodesBeforeConway() {
    bodies(false).forEach((field, body) -> assertDoesNotThrow(() -> preConway(body), field));
  }

  /** {@code {0: vkeywitnesses}}: one {@code [vkey, signature]} witness. */
  private static byte[] vkeyWitnesses(boolean tag) {
    byte[] witness = cat(hex("825820"), zeros(32), hex("5840"), zeros(64));
    return cat(hex("a100"), tag ? tagged(witness) : untagged(witness));
  }

  /** (−) A tagged witness field is refused below protocol version 9; (+) read from 9. */
  @Test
  void aTaggedWitnessFieldFollowsTheVersion() {
    for (int major : new int[] {2, 5, 7, 8}) {
      assertThrows(
          RuntimeException.class,
          () -> ConwayTx.decodeWitnessSet(vkeyWitnesses(true), major),
          "pv" + major);
      assertDoesNotThrow(
          () -> ConwayTx.decodeWitnessSet(vkeyWitnesses(false), major), "untagged pv" + major);
    }
    for (int major : new int[] {9, 10, 12}) {
      assertDoesNotThrow(() -> ConwayTx.decodeWitnessSet(vkeyWitnesses(true), major), "pv" + major);
    }
  }
}
