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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Pins {@link StakingQueryCodec}'s byte-exact encoders/decoders for the staking LSQ results: the
 * pool-key-hash set ({@code GetStakePools}), the delegations+rewards tuple ({@code
 * GetFilteredDelegationsAndRewardAccounts}) and the deposits map ({@code GetStakeDelegDeposits}).
 * The wire shapes mirror cardano-ledger's modern (serialisation version ≥ 2) {@code
 * encodeSet}/{@code encodeMap}: no {@code 258} tag, definite ≤ 23 / indefinite otherwise, keys in
 * Haskell {@code Ord} order.
 */
final class StakingQueryCodecTest {

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  /** A 28-byte hash whose every byte is {@code b}. */
  private static byte[] h28(int b) {
    byte[] out = new byte[28];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  private static byte[] cred(int credType, int fill) {
    // [credType, b28] encoded directly for decode tests.
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(credType)
        .writeBytes(h28(fill))
        .toByteArray();
  }

  @Test
  void poolSetEmptyIsEmptyArray() {
    assertArrayEquals(hex("80"), StakingQueryCodec.encodePoolKeyHashSet(new LinkedHashSet<>()));
  }

  @Test
  void poolSetIsSortedDefiniteArrayUnder24() {
    // Two 28-byte hashes, supplied out of order; the encoder sorts them lexicographically and emits
    // a definite-length array (size 2) with NO 258 set tag.
    Set<byte[]> pools = new LinkedHashSet<>();
    pools.add(h28(0x02));
    pools.add(h28(0x01));
    byte[] out = StakingQueryCodec.encodePoolKeyHashSet(pools);
    // 82 (array,2) | 581c <28×01> | 581c <28×02>
    String b1 = "581c" + "01".repeat(28);
    String b2 = "581c" + "02".repeat(28);
    assertArrayEquals(hex("82" + b1 + b2), out);
  }

  @Test
  void poolSetOver23IsIndefiniteArray() {
    // 24 distinct hashes ⇒ indefinite-length array (0x9f … 0xff), matching encodeSet's > 23 branch.
    Set<byte[]> pools = new LinkedHashSet<>();
    for (int i = 0; i < 24; i++) {
      pools.add(h28(i));
    }
    byte[] out = StakingQueryCodec.encodePoolKeyHashSet(pools);
    assertEquals((byte) 0x9f, out[0], "indefinite array header");
    assertEquals((byte) 0xff, out[out.length - 1], "break terminator");
  }

  @Test
  void credentialSetRoundTripsKeyAndScript() {
    // A set arg with a key-hash cred [0,…] and a script-hash cred [1,…]; decode recovers both.
    byte[] arg =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(h28(0xaa))
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeBytes(h28(0xbb))
            .toByteArray();
    Set<Credential> creds = StakingQueryCodec.decodeCredentialSet(arg);
    assertEquals(2, creds.size());
    assertTrue(creds.contains(Credential.keyHash(h28(0xaa))));
    assertTrue(creds.contains(Credential.scriptHash(h28(0xbb))));
  }

  @Test
  void credentialSetToleratesSetTag258() {
    // 0xd9 0x0102 = tag 258, then a 1-element array of one credential.
    byte[] arg =
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(h28(0xaa))
            .toByteArray();
    Set<Credential> creds = StakingQueryCodec.decodeCredentialSet(arg);
    assertEquals(Set.of(Credential.keyHash(h28(0xaa))), creds);
  }

  @Test
  void credentialSetNullIsEmpty() {
    assertTrue(StakingQueryCodec.decodeCredentialSet(null).isEmpty());
  }

  @Test
  void delegationsAndRewardsEmptyIsTwoEmptyMaps() {
    assertArrayEquals(
        hex("82 a0 a0"),
        StakingQueryCodec.encodeDelegationsAndRewards(
            new LinkedHashMap<>(), new LinkedHashMap<>()));
  }

  @Test
  void delegationsAndRewardsEncodesBothMaps() {
    // delegations: keyHash(0xaa) → pool h28(0x07); rewards: keyHash(0xaa) → 1_000_000.
    Map<Credential, byte[]> dels = new LinkedHashMap<>();
    dels.put(Credential.keyHash(h28(0xaa)), h28(0x07));
    Map<Credential, Long> rews = new LinkedHashMap<>();
    rews.put(Credential.keyHash(h28(0xaa)), 1_000_000L);
    byte[] out = StakingQueryCodec.encodeDelegationsAndRewards(dels, rews);
    String credAa = "82 00 581c" + "aa".repeat(28); // [0, b28]
    String poolHash = "581c" + "07".repeat(28);
    String coin = "1a000f4240"; // 1_000_000
    // [ {credAa: poolHash}, {credAa: 1_000_000} ]
    assertArrayEquals(hex("82 a1" + credAa + poolHash + " a1" + credAa + coin), out);
  }

  @Test
  void credentialMapOrdersScriptBeforeKey() {
    // Haskell Ord: ScriptHashObj < KeyHashObj. A map with a key-hash and a script-hash cred must
    // emit the script-hash entry first regardless of insertion order.
    Map<Credential, Long> deposits = new LinkedHashMap<>();
    deposits.put(Credential.keyHash(h28(0x01)), 2_000_000L); // inserted first
    deposits.put(Credential.scriptHash(h28(0xff)), 2_000_000L); // sorts first (script)
    byte[] out = StakingQueryCodec.encodeDeposits(deposits);
    String script = "82 01 581c" + "ff".repeat(28);
    String key = "82 00 581c" + "01".repeat(28);
    String dep = "1a001e8480"; // 2_000_000
    assertArrayEquals(hex("a2" + script + dep + key + dep), out);
  }

  @Test
  void depositsEmptyIsEmptyMap() {
    assertArrayEquals(hex("a0"), StakingQueryCodec.encodeDeposits(new LinkedHashMap<>()));
  }
}
