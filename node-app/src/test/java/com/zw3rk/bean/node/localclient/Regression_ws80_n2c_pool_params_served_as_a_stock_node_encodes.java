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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * WS80 (owner decision 2026-10-01, option C): {@code GetStakePoolParams} and {@code GetPoolState}
 * serve a pool's parameters the way a stock node encodes them. Bean holds the registration
 * certificate's {@code relays} and {@code metadata} bytes and writes them as held; a stock node
 * answers {@code EncCBOR StakePoolParams} of the decoded parameters (cardano-ledger {@code
 * a8202cd7f3} {@code libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:418-433},
 * {@code :625-629}, {@code :649-694}): the relays a sequence (definite up to 23, {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:458-466}), each relay a
 * definite sum, the owners a tagged set in the same length rule ({@code :479-490}).
 */
class Regression_ws80_n2c_pool_params_served_as_a_stock_node_encodes {

  private static final HexFormat HEX = HexFormat.of();
  private static final String POOL = "07".repeat(28);
  private static final String VRF = "99".repeat(32);
  private static final String OWNER = "11".repeat(28);

  private static String served(List<Credential> owners, String rawRelays, String rawMetadata) {
    PoolParameters pp =
        new PoolParameters(
                340_000_000L,
                170_000_000L,
                Ratio.of(1, 100),
                Credential.keyHash(HEX.parseHex(OWNER)),
                owners,
                List.of())
            .withRawWire(
                Optional.of(HEX.parseHex(rawRelays)), Optional.of(HEX.parseHex(rawMetadata)));
    return HEX.formatHex(
        StakingQueryCodec.encodePoolParamsMap(
            List.of(
                new StakingQueryCodec.StakePoolParam(
                    HEX.parseHex(POOL), HEX.parseHex(VRF), pp, 1))));
  }

  /** The {@code map<poolId, StakePoolParams>} around stock-encoded owners, relays and metadata. */
  private static String stock(String owners, String relays, String metadata) {
    return "a1581c"
        + POOL
        + "89581c"
        + POOL
        + "5820"
        + VRF
        + "1a1443fd00"
        + "1a0a21fe80"
        + "d81e820118"
        + "64"
        + "581de1"
        + OWNER
        + owners
        + relays
        + metadata;
  }

  private static final String RELAY_NAME =
      "8301f6" + "6b" + "72656c61792e706f6f6c2e"; // [1, null, "relay.pool."]
  private static final String METADATA =
      "82" + "68" + "68747470733a2f2f" + "5820" + "33".repeat(32);

  /** Relays already stock-encoded are served unchanged (guard). */
  @Test
  void stockRelaysAndMetadataAreServedUnchanged() {
    String relays = "81" + RELAY_NAME;
    assertEquals(
        stock("d90102" + "81581c" + OWNER, relays, METADATA),
        served(List.of(Credential.keyHash(HEX.parseHex(OWNER))), relays, METADATA));
  }

  /**
   * A certificate whose relays are an indefinite list, with a relay port written in a wider head
   * than needed, is served definite and minimal: the stock node re-encodes the decoded {@code
   * StrictSeq StakePoolRelay}.
   */
  @Test
  void heldRelaysAreServedInTheStockForm() {
    String heldRelays = "9f" + "8400" + "1a00000bb9" + "4404030201" + "f6" + "ff";
    String stockRelays = "81" + "8400" + "190bb9" + "4404030201" + "f6";
    assertEquals(
        stock("d90102" + "81581c" + OWNER, stockRelays, METADATA),
        served(List.of(Credential.keyHash(HEX.parseHex(OWNER))), heldRelays, METADATA));
  }

  /** Held metadata framed indefinite is served as the definite {@code [url, hash]}. */
  @Test
  void heldMetadataIsServedInTheStockForm() {
    String relays = "81" + RELAY_NAME;
    assertEquals(
        stock("d90102" + "81581c" + OWNER, relays, METADATA),
        served(
            List.of(Credential.keyHash(HEX.parseHex(OWNER))),
            relays,
            "9f" + METADATA.substring(2) + "ff"));
  }

  /**
   * More than 23 owners: the tagged set switches to the indefinite list ({@code
   * Encoder.hs:479-490}).
   */
  @Test
  void moreThan23OwnersAreServedAsAnIndefiniteSet() {
    List<Credential> owners = new ArrayList<>();
    StringBuilder sorted = new StringBuilder();
    for (int i = 1; i <= 24; i++) {
      String h = String.format("%02x", i).repeat(28);
      owners.add(Credential.keyHash(HEX.parseHex(h)));
      sorted.append("581c").append(h);
    }
    String relays = "81" + RELAY_NAME;
    assertEquals(
        stock("d901029f" + sorted + "ff", relays, METADATA), served(owners, relays, METADATA));
  }
}
