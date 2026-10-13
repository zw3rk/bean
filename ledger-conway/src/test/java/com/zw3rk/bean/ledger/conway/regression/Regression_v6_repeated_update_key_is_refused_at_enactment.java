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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.EnactedParamUpdate;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * V6: a {@code protocol_param_update} that carries a key twice is not an update, and enacting one
 * is refused rather than resolved in favour of the later value.
 *
 * <p>The rule is the decoder's. {@code DecCBOR (PParamsUpdate era)} reads the map with {@code
 * SparseKeyed} below decoder version 12 and with {@code decodeSparseKeyed} from 12 (cardano-ledger
 * {@code a8202cd7f3} {@code libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:262-267});
 * both fail a key already seen ({@code applyField}: {@code if Set.member tag seen then duplicateKey
 * name tag}, {@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:
 * 565-570}; {@code step}: {@code "Duplicate field key"}, {@code Decoding/Decoder.hs:1268-1271}).
 * {@code cardano-ledger-conway-1.22.1.0}, the relays' revision, reads it with {@code SparseKeyed}
 * at every version ({@code Core/PParams.hs:245-252}; {@code Coders.hs} is the same file).
 *
 * <p>The transaction gate has refused such a map on every wire and block path since {@code
 * PParamUpdateGrammar}, and σ's reader of an enacted update ({@link EnactedParamUpdate#decode})
 * refuses it too. {@link Enact#applyParameterChange} read the same bytes and kept the last value.
 */
final class Regression_v6_repeated_update_key_is_refused_at_enactment {

  private static final HexFormat HEX = HexFormat.of();

  /** A 31-field Conway array: field {@code i} is the unsigned integer {@code i}. */
  private static byte[] pparams() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      w.writeUInt(i);
    }
    return w.toByteArray();
  }

  private static long uintAt(byte[] array, int index) {
    CborReader r = new CborReader(MemorySegment.ofArray(array));
    r.readArrayHeader();
    for (int i = 0; i < index; i++) {
      r.skipValue();
    }
    return r.readUInt();
  }

  /** The defect: {@code {2: 256, 2: 512}} enacted 512. Upstream does not decode the map. */
  @Test
  void aKeyCarriedTwiceIsRefused() {
    byte[] twice = HEX.parseHex("a2" + "02190100" + "02190200");

    IllegalArgumentException refused =
        assertThrows(
            IllegalArgumentException.class, () -> Enact.applyParameterChange(pparams(), twice));

    assertTrue(refused.getMessage().contains("key 2"), refused.getMessage());
  }

  /** The same map in the indefinite length form ({@code getSparseBlockIndef}) is refused too. */
  @Test
  void aKeyCarriedTwiceInAnIndefiniteMapIsRefused() {
    byte[] twice = HEX.parseHex("bf" + "02190100" + "02190200" + "ff");

    assertThrows(
        IllegalArgumentException.class, () -> Enact.applyParameterChange(pparams(), twice));
  }

  /**
   * The rule is by key, not by slot: key 48 has no slot in a 31-field array and its value is
   * skipped, but the second key 48 is still a key already seen.
   */
  @Test
  void aKeyWithoutASlotCarriedTwiceIsRefused() {
    byte[] twice = HEX.parseHex("a2" + "183007" + "183008");

    assertThrows(
        IllegalArgumentException.class, () -> Enact.applyParameterChange(pparams(), twice));
  }

  /** The valid neighbour: distinct keys all apply, in either length form. */
  @Test
  void distinctKeysAllApply() {
    String definite = "a2" + "02190100" + "03190200";
    String indefinite = "bf" + "02190100" + "03190200" + "ff";
    for (String update : new String[] {definite, indefinite}) {
      byte[] enacted = Enact.applyParameterChange(pparams(), HEX.parseHex(update));
      assertEquals(256, uintAt(enacted, 2), update);
      assertEquals(512, uintAt(enacted, 3), update);
      assertEquals(4, uintAt(enacted, 4), update);
    }
  }

  /** The neighbour reader: σ's reader of an enacted update refuses the same bytes. */
  @Test
  void sigmasReaderRefusesTheSameUpdate() {
    byte[] twice = HEX.parseHex("a2" + "02190100" + "02190200");

    assertThrows(RuntimeException.class, () -> EnactedParamUpdate.decode(twice));
  }
}
