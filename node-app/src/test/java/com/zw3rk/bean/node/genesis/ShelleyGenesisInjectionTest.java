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
package com.zw3rk.bean.node.genesis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link ShelleyGenesisInjection} — the single reader for a genesis's funding and staking blocks.
 *
 * <p>Two layouts are legal, mirroring cardano-ledger's {@code resolveInjectionSource}: the legacy
 * top-level {@code initialFunds}/{@code staking}, and the newer {@code extraConfig.<block>.data}
 * injection layout upstream re-pinned magic 164 to. The tests below pin the resolution table (which
 * source wins, per block), the conflict rule, and — the point of the class — that every shape
 * matching neither layout <b>raises</b> instead of degrading to an empty genesis, while a genuinely
 * empty genesis stays legal.
 */
final class ShelleyGenesisInjectionTest {

  private static final String ADDRESS =
      "0066878003c80c68e610236f87f742f06c53f30e4b051720faeff49f855e81366cb6f3c0d14837614afcea669d"
          + "51b8be9519eaec4a237504f8";
  private static final String CREDENTIAL =
      "5e81366cb6f3c0d14837614afcea669d51b8be9519eaec4a237504f8";
  private static final String POOL = "747aca09f322d2dfc56243b839e2d573ab92287684e5e37d66ec0f87";
  private static final String VRF =
      "d8252bd637a90ba4dbd2cf63afda20a19888b7895ede067081ce7fb7411a972b";

  /** The legacy layout: everything at the top level. */
  private static String legacy(long coin) {
    return "{\"initialFunds\": {\""
        + ADDRESS
        + "\": "
        + coin
        + "}, \"staking\": {\"pools\": {\""
        + POOL
        + "\": {\"vrf\": \""
        + VRF
        + "\"}}, \"stake\": {\""
        + CREDENTIAL
        + "\": \""
        + POOL
        + "\"}}}";
  }

  /** The injection layout: emptied top level, data under {@code extraConfig}. */
  private static String injected(long coin) {
    return "{\"initialFunds\": {}, \"staking\": {\"pools\": {}, \"stake\": {}},"
        + " \"extraConfig\": {\"initialFunds\": {\"data\": {\""
        + ADDRESS
        + "\": "
        + coin
        + "}}, \"stakeCredentials\": {\"data\": {\""
        + CREDENTIAL
        + "\": \""
        + POOL
        + "\"}}, \"stakePools\": {\"data\": {\""
        + POOL
        + "\": {\"vrf\": \""
        + VRF
        + "\", \"blsKey\": null, \"metadata\": null, \"owners\": [], \"relays\": []}}}}}";
  }

  private static void assertFullyRead(ShelleyGenesisInjection g, long coin) {
    assertEquals(Map.of(ADDRESS, coin), g.initialFunds(), "the funded output");
    assertEquals(Map.of(CREDENTIAL, POOL), g.stakeCredentials(), "the pre-delegation");
    assertEquals(Map.of(POOL, VRF), g.stakePoolVrfKeyHashes(), "the pool's VRF key hash");
    assertEquals(coin, g.totalInitialFunds(), "the circulating supply");
  }

  // ---- the two supported layouts ---------------------------------------------------------------

  // (+) legacy top-level blocks, unchanged behaviour for every pre-injection genesis.
  @Test
  void readsTheLegacyTopLevelLayout() {
    assertFullyRead(ShelleyGenesisInjection.parse(legacy(900_000_000L)), 900_000_000L);
  }

  // (+) THE regressed shape: emptied top level, real data under extraConfig.<block>.data. The pool
  // carries "blsKey": null. cardano-ledger 9df9f98c StakePoolParams ToJSON writes that field
  // (StakePool.hs:594) and FromJSON reads it as SNothing (StakePool.hs:612).
  @Test
  void readsTheExtraConfigInjectionLayout() {
    assertFullyRead(ShelleyGenesisInjection.parse(injected(900_000_000L)), 900_000_000L);
  }

  // (+) resolution is PER BLOCK: extraConfig may carry one block while the others stay legacy.
  @Test
  void resolvesEachBlockIndependently() {
    String json =
        "{\"initialFunds\": {}, \"staking\": {\"pools\": {\""
            + POOL
            + "\": {\"vrf\": \""
            + VRF
            + "\"}}, \"stake\": {\""
            + CREDENTIAL
            + "\": \""
            + POOL
            + "\"}}, \"extraConfig\": {\"initialFunds\": {\"data\": {\""
            + ADDRESS
            + "\": 7}}}}";
    assertFullyRead(ShelleyGenesisInjection.parse(json), 7L);
  }

  // (+) an InjectionData object carrying NEITHER "data" nor "file" is NoInjection: the legacy block
  // remains the source (cardano-ledger's `NoInjection <- getExtra extraConfig` branch).
  @Test
  void noInjectionFallsBackToTheLegacyBlock() {
    String json =
        "{\"initialFunds\": {\""
            + ADDRESS
            + "\": 5}, \"staking\": {\"pools\": {\""
            + POOL
            + "\": {\"vrf\": \""
            + VRF
            + "\"}}, \"stake\": {\""
            + CREDENTIAL
            + "\": \""
            + POOL
            + "\"}},"
            // initialFunds: an InjectionData with no "data"/"file" key at all; stakePools: an
            // explicit null "data" (aeson's .:? reads both as NoInjection).
            + " \"extraConfig\": {\"initialFunds\": {}, \"stakePools\": {\"data\": null}}}";
    assertFullyRead(ShelleyGenesisInjection.parse(json), 5L);
  }

  // ---- what stays legal: a genuinely empty genesis ---------------------------------------------

  // (+) no blocks at all — a relay-ish/fund-less genesis is a real configuration, not a failure.
  @Test
  void absentBlocksAreAnEmptyGenesisNotAnError() {
    ShelleyGenesisInjection g = ShelleyGenesisInjection.parse("{\"networkMagic\": 164}");
    assertTrue(g.initialFunds().isEmpty(), "no initialFunds block ⇒ no funds");
    assertTrue(g.stakeCredentials().isEmpty(), "no staking block ⇒ no delegations");
    assertTrue(g.stakePoolVrfKeyHashes().isEmpty(), "no staking block ⇒ no pools");
    assertEquals(0L, g.totalInitialFunds());
  }

  // (+) explicitly emptied legacy blocks with NO extraConfig to contradict them: also legal. This
  // is the shape a create-testnet-data net with no pre-delegated stake writes.
  @Test
  void explicitlyEmptyLegacyBlocksAreAnEmptyGenesisNotAnError() {
    ShelleyGenesisInjection g =
        ShelleyGenesisInjection.parse(
            "{\"initialFunds\": {}, \"staking\": {\"pools\": {}, \"stake\": {}}}");
    assertTrue(g.initialFunds().isEmpty());
    assertTrue(g.stakeCredentials().isEmpty());
    assertTrue(g.stakePoolVrfKeyHashes().isEmpty());
  }

  // (+) an extraConfig block whose data is EXPLICITLY empty stays empty — it is a declared source,
  // not an unread one.
  @Test
  void explicitlyEmptyInjectedDataIsAnEmptyGenesisNotAnError() {
    ShelleyGenesisInjection g =
        ShelleyGenesisInjection.parse(
            "{\"initialFunds\": {}, \"extraConfig\": {\"initialFunds\": {\"data\": {}}}}");
    assertTrue(g.initialFunds().isEmpty());
  }

  // ---- the conflict rule -----------------------------------------------------------------------

  // (+) both sources populated for one block ⇒ the legacy block (X17). cardano-ledger a8202cd7f3
  // raises InjectionConflictingSources here; cardano-ledger-conway-1.22.1.0, which the relays run,
  // never reads extraConfig and registers the legacy block. The owner ruled that bean accepts what
  // either revision accepts, so it reads what the release reads.
  @Test
  void bothSourcesPopulatedForInitialFundsReadTheLegacyBlock() {
    String json =
        "{\"initialFunds\": {\""
            + ADDRESS
            + "\": 1}, \"extraConfig\": {\"initialFunds\": {\"data\": {\""
            + ADDRESS
            + "\": 2}}}}";
    assertEquals(Map.of(ADDRESS, 1L), ShelleyGenesisInjection.parse(json).initialFunds());
    String file =
        "{\"initialFunds\": {\""
            + ADDRESS
            + "\": 1}, \"extraConfig\": {\"initialFunds\": {\"file\": [\"f.json\"],"
            + " \"hash\": \"00\"}}}";
    assertEquals(Map.of(ADDRESS, 1L), ShelleyGenesisInjection.parse(file).initialFunds());
  }

  // (+) the same rule for the staking blocks, each against its own legacy path.
  @Test
  void bothSourcesPopulatedForStakePoolsReadTheLegacyBlock() {
    String json =
        "{\"staking\": {\"pools\": {\""
            + POOL
            + "\": {\"vrf\": \""
            + VRF
            + "\"}}}, \"extraConfig\": {\"stakePools\": {\"data\": {\""
            + CREDENTIAL
            + "\": {\"vrf\": \""
            + VRF
            + "\"}}}}}";
    assertEquals(Map.of(POOL, VRF), ShelleyGenesisInjection.parse(json).stakePoolVrfKeyHashes());
  }

  // ---- fail loudly instead of degrading --------------------------------------------------------

  // (-) a non-object document. Previously this produced an empty seed on the UTxO path.
  @Test
  void nonObjectRootThrows() {
    assertThrows(IllegalArgumentException.class, () -> ShelleyGenesisInjection.parse("[]"));
  }

  // (-) a block of the wrong JSON type is structurally unrecognised — never "no funds".
  @Test
  void nonObjectBlocksThrow() {
    for (String json :
        List.of(
            "{\"initialFunds\": []}",
            "{\"staking\": 3}",
            "{\"staking\": {\"pools\": \"none\"}}",
            "{\"extraConfig\": []}",
            "{\"extraConfig\": {\"initialFunds\": 7}}",
            "{\"extraConfig\": {\"initialFunds\": {\"data\": []}}}")) {
      IllegalArgumentException e =
          assertThrows(
              IllegalArgumentException.class,
              () -> ShelleyGenesisInjection.parse(json),
              "must not read as an empty genesis: " + json);
      assertTrue(
          e.getMessage().contains("must be a JSON object"), "explains why: " + e.getMessage());
    }
  }

  // (-) InjectionData's external-sidecar form. bean resolves no genesis-relative paths, so it must
  // say so — silently treating an unread sidecar as "no funds" is exactly this class's defect.
  @Test
  void externalFileInjectionIsRejectedNotSilentlyEmpty() {
    String json =
        "{\"extraConfig\": {\"initialFunds\": {\"file\": [\"funds.json\"], \"hash\": \"00\"}}}";
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> ShelleyGenesisInjection.parse(json));
    assertTrue(
        e.getMessage().contains("\"file\""), "names the unsupported form: " + e.getMessage());
  }

  // (-) upstream's own FromJSON rejects both forms at once; so do we.
  @Test
  void fileAndDataTogetherThrows() {
    String json =
        "{\"extraConfig\": {\"initialFunds\": {\"file\": [\"f.json\"], \"hash\": \"00\","
            + " \"data\": {}}}}";
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> ShelleyGenesisInjection.parse(json));
    assertTrue(e.getMessage().contains("cannot specify both"), e.getMessage());
  }

  // (-) a coin that is not an exact integer would round lovelace; reject it rather than truncate.
  @Test
  void nonIntegerCoinThrows() {
    for (String coin : List.of("\"900000000\"", "9.5", "null")) {
      String json = "{\"initialFunds\": {\"" + ADDRESS + "\": " + coin + "}}";
      IllegalArgumentException e =
          assertThrows(IllegalArgumentException.class, () -> ShelleyGenesisInjection.parse(json));
      assertTrue(e.getMessage().contains("exact integer coin"), e.getMessage());
    }
  }

  // (-) a delegation target that is not a pool-id string.
  @Test
  void nonStringDelegationTargetThrows() {
    String json = "{\"staking\": {\"stake\": {\"" + CREDENTIAL + "\": 3}}}";
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> ShelleyGenesisInjection.parse(json));
    assertTrue(e.getMessage().contains("must be a pool id hex"), e.getMessage());
  }

  // (-) a genesis pool with no readable VRF key hash cannot be leader-validated: it would be
  // dropped from the distribution and its σ lost without a word. Reject it instead.
  @Test
  void genesisPoolWithoutVrfThrows() {
    for (String params : List.of("{}", "{\"vrf\": null}", "{\"vrf\": 7}", "\"not-an-object\"")) {
      String json = "{\"staking\": {\"pools\": {\"" + POOL + "\": " + params + "}}}";
      IllegalArgumentException e =
          assertThrows(IllegalArgumentException.class, () -> ShelleyGenesisInjection.parse(json));
      assertTrue(e.getMessage().contains(POOL), "names the pool: " + e.getMessage());
    }
  }
}
