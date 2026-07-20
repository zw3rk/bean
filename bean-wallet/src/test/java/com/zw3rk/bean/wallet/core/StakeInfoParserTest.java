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
package com.zw3rk.bean.wallet.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression tests for parsing a {@code GetFilteredDelegationsAndRewardAccounts} (LSQ tag 10)
 * result into a {@code hex28 -> StakeInfo} lookup. The envelope/map shapes mirror node-app's {@code
 * StakingQueryCodec.encodeDelegationsAndRewards}: {@code [result]} where {@code result =
 * [delegations, rewards]}. {@link #matchesTheNodeAppSpecGolden()} reuses node-app's {@code
 * StakingQuerySpecGoldenTest} hand-derived fixture byte-for-byte, so this parser is proven against
 * the same wire bytes the node's encoder is proven to emit — not just a self-consistent round trip
 * through this module's own writer.
 */
final class StakeInfoParserTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] hash28(int fill) {
    byte[] hash = new byte[28];
    Arrays.fill(hash, (byte) fill);
    return hash;
  }

  /** {@code [credType, hash]} — credType 0 = key hash (the only shape the wallet ever sends). */
  private static void writeCred(CborWriter w, byte[] hash28) {
    w.writeArrayHeader(2).writeUInt(0).writeBytes(hash28);
  }

  @Test
  void emptyResultIsEmpty() {
    assertTrue(StakeInfoParser.parse(new byte[0]).isEmpty());
  }

  @Test
  void noRegisteredCredentialsYieldsEmptyMap() {
    byte[] result =
        new CborWriter()
            .writeArrayHeader(1) // [result]
            .writeArrayHeader(2) // [delegations, rewards]
            .writeMapHeader(0)
            .writeMapHeader(0)
            .toByteArray();
    assertTrue(StakeInfoParser.parse(result).isEmpty());
  }

  @Test
  void registeredAndDelegatedCredentialParsesRewardAndPool() {
    byte[] cred = hash28(0xaa);
    byte[] pool = hash28(0x07);
    CborWriter w = new CborWriter().writeArrayHeader(1).writeArrayHeader(2);
    w.writeMapHeader(1);
    writeCred(w, cred);
    w.writeBytes(pool);
    w.writeMapHeader(1);
    writeCred(w, cred);
    w.writeUInt(1_000_000);

    Map<String, StakeInfo> parsed = StakeInfoParser.parse(w.toByteArray());
    StakeInfo info = parsed.get(HEX.formatHex(cred));
    assertTrue(info.registered());
    assertEquals(1_000_000, info.rewardLovelace());
    assertEquals(HEX.formatHex(pool), info.delegatedPoolHex().orElseThrow());
  }

  @Test
  void registeredButUndelegatedCredentialHasNoPool() {
    byte[] cred = hash28(0xbb);
    CborWriter w = new CborWriter().writeArrayHeader(1).writeArrayHeader(2);
    w.writeMapHeader(0); // no delegations
    w.writeMapHeader(1);
    writeCred(w, cred);
    w.writeUInt(500_000);

    StakeInfo info = StakeInfoParser.parse(w.toByteArray()).get(HEX.formatHex(cred));
    assertTrue(info.registered());
    assertEquals(500_000, info.rewardLovelace());
    assertTrue(info.delegatedPoolHex().isEmpty());
  }

  @Test
  void queriedButAbsentCredentialIsNotInTheMap() {
    // A credential the node never returns (unregistered, undelegated) is simply absent from the
    // parsed map — BeanNodeSession.stakeInfo falls back to StakeInfo.UNREGISTERED for a miss, this
    // parser does not synthesize an entry.
    byte[] result =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeMapHeader(0)
            .writeMapHeader(0)
            .toByteArray();
    assertFalse(StakeInfoParser.parse(result).containsKey(HEX.formatHex(hash28(0xcc))));
  }

  @Test
  void matchesTheNodeAppSpecGolden() {
    // Byte-exact reuse of node-app's
    // StakingQuerySpecGoldenTest.delegationsAndRewardsForOneCredMatchesSpecGolden fixture: cred
    // keyHash(0xaa) delegated to pool 0x07, reward 1_000_000 (0x0f4240). Confirms this parser and
    // the node's encoder agree on the wire, not just on a self-consistent round trip through this
    // module's own writer.
    String cred = "8200" + "581c" + "aa".repeat(28);
    String pool = "581c" + "07".repeat(28);
    String hex = "81" + "82" + "a1" + cred + pool + "a1" + cred + "1a000f4240";
    byte[] result = HEX.parseHex(hex);

    StakeInfo info = StakeInfoParser.parse(result).get("aa".repeat(28));
    assertTrue(info.registered());
    assertEquals(1_000_000, info.rewardLovelace());
    assertEquals("07".repeat(28), info.delegatedPoolHex().orElseThrow());
  }
}
