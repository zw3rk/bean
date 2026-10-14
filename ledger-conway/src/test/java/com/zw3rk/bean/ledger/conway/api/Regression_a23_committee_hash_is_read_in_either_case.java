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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.Credential;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A23: a constitutional-committee credential of the Conway genesis whose 28-byte hash is written
 * with upper-case hexadecimal digits is the credential of those bytes. The seed refused any hash
 * that was not all lower case, so such a genesis did not seed at all.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: the committee's members are a {@code Map} keyed
 * by {@code Credential} ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:648-654}), whose JSON key is
 * read by {@code parseCredential}: {@code keyHash-} or {@code scriptHash-} and {@code
 * hashFromTextAsHex} of the rest ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:170-188}). That is {@code
 * Base16.decode} (cardano-crypto-class 2.4/2.5 {@code Cardano/Crypto/Hash/Class.hs:304-307}), whose
 * table maps both {@code A-F} and {@code a-f} to ten to fifteen (base16-bytestring 1.0.2.0 {@code
 * Data/ByteString/Base16/Internal.hs:72-74}). cardano-ledger-conway-1.22.1.0 reads it the same way
 * ({@code Procedures.hs:582-588}; {@code Credential.hs:164-182}).
 */
final class Regression_a23_committee_hash_is_read_in_either_case {

  private static final LedgerAccountingProvider.EpochSchedule SCHEDULE =
      new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L);

  private static final String FIXTURE_MEMBER =
      "keyHash-73737373737373737373737373737373737373737373737373737373";

  // ---- fails before the fix ------------------------------------------------------------------

  /** An upper-case and a mixed-case hash are the credentials of their bytes, and seed a fold. */
  @Test
  void anUpperCaseCommitteeHashIsTheCredentialOfItsBytes() {
    String conway =
        withMembers(
            "\"keyHash-" + "AB".repeat(28) + "\": 20, \"scriptHash-" + "cD".repeat(28) + "\": 30");
    LedgerAccountingGenesisSeed.ConwayGovernance governance =
        LedgerAccountingGenesisSeed.conwayGovernance(conway);
    assertEquals(
        Map.of(
            new Credential(false, filled(0xab)), 20L,
            new Credential(true, filled(0xcd)), 30L),
        governance.committeeMembers());

    LedgerAccountingProvider.GenesisInputs base =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    LedgerAccountingProvider.GenesisInputs inputs =
        new LedgerAccountingProvider.GenesisInputs(
            base.byronJson(), base.shelleyJson(), base.alonzoJson(), conway, SCHEDULE);
    assertEquals(
        "BYRON",
        LedgerAccountingProvider.fromGenesis(
                LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs),
                LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7),
                inputs)
            .state()
            .era());
  }

  /** The same hash in either case is the same committee. */
  @Test
  void eitherCaseOfOneHashIsTheSameCommittee() {
    assertEquals(
        LedgerAccountingGenesisSeed.conwayGovernance(
            withMembers("\"scriptHash-" + "ef01".repeat(14) + "\": 7")),
        LedgerAccountingGenesisSeed.conwayGovernance(
            withMembers("\"scriptHash-" + "EF01".repeat(14) + "\": 7")));
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /**
   * A lower-case hash reads as before; a hash that is not 56 hexadecimal digits, an unknown prefix
   * and one hash in two cases (the same credential twice) are still refused.
   */
  @Test
  void aLowerCaseHashReadsAsBeforeAndAMalformedOneIsRefused() {
    LedgerAccountingGenesisSeed.ConwayGovernance fixture =
        LedgerAccountingGenesisSeed.conwayGovernance(
            LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE).conwayJson());
    assertEquals(Map.of(new Credential(false, filled(0x73)), 20L), fixture.committeeMembers());

    for (String members :
        List.of(
            "\"keyHash-" + "AB".repeat(27) + "A\": 20",
            "\"keyHash-" + "AB".repeat(28) + "0\": 20",
            "\"keyHash-" + "AG".repeat(28) + "\": 20",
            "\"drepHash-" + "AB".repeat(28) + "\": 20",
            "\"keyHash-" + "AB".repeat(28) + "\": 20, \"keyHash-" + "ab".repeat(28) + "\": 21")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> LedgerAccountingGenesisSeed.conwayGovernance(withMembers(members)),
          members);
    }
  }

  private static String withMembers(String members) {
    String conway =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE).conwayJson();
    String fixture = "\"" + FIXTURE_MEMBER + "\": 20";
    String replaced = conway.replace(fixture, members);
    assertNotEquals(conway, replaced, "the fixture's committee member was replaced");
    return replaced;
  }

  private static byte[] filled(int value) {
    byte[] bytes = new byte[28];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
