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
package com.zw3rk.bean.network.protocols.n2c;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

final class StakingLsqQueriesTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final int CONWAY = 6;

  @Test
  void emitsTheNineByteExactQueryShapes() {
    byte[] credentialSet =
        StakingLsqQueries.credentialSet(
            List.of(StakingLsqQueries.Credential.keyHash(bytes(28, 0xaa))));
    byte[] poolSet = StakingLsqQueries.poolIdSet(List.of(bytes(28, 0x07)));

    assertAll(
        () -> assertHex("8200820082068110", StakingLsqQueries.getStakePools(CONWAY), "stake pools"),
        () ->
            assertHex(
                "820082008206820ad90102818200581c" + "aa".repeat(28),
                StakingLsqQueries.getFilteredDelegationsAndRewards(CONWAY, credentialSet),
                "filtered delegations and rewards"),
        () ->
            assertHex(
                "8200820082068216d90102818200581c" + "aa".repeat(28),
                StakingLsqQueries.getStakeDelegDeposits(CONWAY, credentialSet),
                "stake delegation deposits"),
        () ->
            assertHex(
                "82008200820682181cd90102818200581c" + "aa".repeat(28),
                StakingLsqQueries.getFilteredVoteDelegatees(CONWAY, credentialSet),
                "filtered vote delegatees"),
        () ->
            assertHex(
                "8200820082068211d9010281581c" + "07".repeat(28),
                StakingLsqQueries.getStakePoolParams(CONWAY, poolSet),
                "stake pool parameters"),
        () ->
            assertHex(
                "8200820082068209821380",
                StakingLsqQueries.getPoolState(CONWAY, null),
                "all-pool state"),
        () ->
            assertHex(
                "8200820082068209821481d9010281581c" + "07".repeat(28),
                StakingLsqQueries.getStakeSnapshots(CONWAY, poolSet),
                "filtered stake snapshots"),
        () ->
            assertHex(
                "820082008206811825",
                StakingLsqQueries.getStakeDistribution2(CONWAY),
                "stake distribution"),
        () ->
            assertHex(
                "82008200820682181f80",
                StakingLsqQueries.getProposals(CONWAY, StakingLsqQueries.emptyGovActionIdSet()),
                "governance proposals"));
  }

  @Test
  void credentialSetUsesCanonicalCredentialOrderAndTaggedDefiniteEncoding() {
    var keyHigh = StakingLsqQueries.Credential.keyHash(bytes(28, 0xff));
    var keyLow = StakingLsqQueries.Credential.keyHash(bytes(28, 0x01));
    var script = StakingLsqQueries.Credential.scriptHash(bytes(28, 0x80));

    assertHex(
        "d9010283"
            + "8201581c"
            + "80".repeat(28)
            + "8200581c"
            + "01".repeat(28)
            + "8200581c"
            + "ff".repeat(28),
        StakingLsqQueries.credentialSet(List.of(keyHigh, keyLow, script)),
        "script credentials sort before key credentials, then unsigned by hash");
  }

  @Test
  void poolSetUsesUnsignedCanonicalOrderAndTaggedDefiniteEncoding() {
    assertHex(
        "d9010283" + "581c" + "00".repeat(28) + "581c" + "80".repeat(28) + "581c" + "ff".repeat(28),
        StakingLsqQueries.poolIdSet(List.of(bytes(28, 0xff), bytes(28, 0x80), bytes(28, 0x00))),
        "pool ids sort as unsigned byte strings");
  }

  @Test
  void credentialDefensivelyCopiesAtConstructionAndAccess() {
    byte[] source = bytes(28, 0x22);
    var credential = StakingLsqQueries.Credential.keyHash(source);
    source[0] = 0x33;
    byte[] exposed = credential.hash();
    exposed[1] = 0x44;

    assertArrayEquals(bytes(28, 0x22), credential.hash());
  }

  @Test
  void rejectsHashesThatCannotBeStakingCredentialsOrPoolIds() {
    assertAll(
        () ->
            assertThrows(
                IllegalArgumentException.class,
                () -> StakingLsqQueries.Credential.keyHash(new byte[27])),
        () ->
            assertThrows(
                IllegalArgumentException.class,
                () -> StakingLsqQueries.Credential.scriptHash(new byte[29])),
        () ->
            assertThrows(
                IllegalArgumentException.class,
                () -> StakingLsqQueries.poolIdSet(List.of(new byte[32]))));
  }

  private static byte[] bytes(int length, int value) {
    byte[] bytes = new byte[length];
    java.util.Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static void assertHex(String expected, byte[] actual, String message) {
    assertArrayEquals(HEX.parseHex(expected), actual, message);
  }
}
