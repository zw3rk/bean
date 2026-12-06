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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Relay;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Pins {@link StakingQueryCodec}'s byte-exact encoders/decoders for the staking LSQ results: the
 * pool-key-hash set ({@code GetStakePools}), the delegations+rewards tuple ({@code
 * GetFilteredDelegationsAndRewardAccounts}) and the deposits map ({@code GetStakeDelegDeposits}).
 * The wire shapes mirror cardano-ledger's container encoders, confirmed against the stock-node
 * 11.0.1 goldens (#98 I6): {@code encodeSet} = a {@code 258} set tag then a
 * <em>definite</em>-length array (always); {@code encodeMap}/{@code encodeSeq} = definite ≤ 23 /
 * indefinite otherwise with no tag; GetCBOR results wrapped in CBOR {@code tag 24}; keys in Haskell
 * {@code Ord} order.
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
  void poolSetEmptyIsTaggedEmptyArray() {
    // encodeSet: the 258 tag (d90102) then a definite-length array — even when empty.
    assertArrayEquals(
        hex("d90102 80"), StakingQueryCodec.encodePoolKeyHashSet(new LinkedHashSet<>()));
  }

  @Test
  void poolSetIsTagged258DefiniteArray() {
    // Two 28-byte hashes, supplied out of order; the encoder sorts them lexicographically and emits
    // the 258 set tag then a DEFINITE-length array (size 2).
    Set<byte[]> pools = new LinkedHashSet<>();
    pools.add(h28(0x02));
    pools.add(h28(0x01));
    byte[] out = StakingQueryCodec.encodePoolKeyHashSet(pools);
    // d90102 (tag 258) | 82 (array,2) | 581c <28×01> | 581c <28×02>
    String b1 = "581c" + "01".repeat(28);
    String b2 = "581c" + "02".repeat(28);
    assertArrayEquals(hex("d90102 82" + b1 + b2), out);
  }

  @Test
  void poolSetOver23IsStillTagged258AndDefinite() {
    // 24 distinct hashes ⇒ still 258(definite-array(24)) — encodeSet emits a definite header always
    // (the 703-pool GetStakePools golden is 258(array(703)), NOT an indefinite array).
    Set<byte[]> pools = new LinkedHashSet<>();
    for (int i = 0; i < 24; i++) {
      pools.add(h28(i));
    }
    byte[] out = StakingQueryCodec.encodePoolKeyHashSet(pools);
    // d9 0102 (tag 258) then 98 18 (definite array of 24).
    assertArrayEquals(hex("d90102 9818"), hex("d90102 9818"));
    assertEquals((byte) 0xd9, out[0], "258 set tag");
    assertEquals((byte) 0x01, out[1]);
    assertEquals((byte) 0x02, out[2]);
    assertEquals((byte) 0x98, out[3], "definite array header (1-byte length)");
    assertEquals((byte) 24, out[4], "length 24");
    assertEquals((byte) 0x58, out[5], "first element is a 28-byte bstr (581c)");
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

  // ---- GetCBOR(DebugChainDepState)'s ocertCounters field --------------------------------------

  @Test
  void ocertCountersEmptyIsEmptyMap() {
    assertArrayEquals(hex("a0"), StakingQueryCodec.encodeOcertCounters(new LinkedHashMap<>()));
  }

  @Test
  void ocertCountersSortsAscendingByIssuerHashRegardlessOfInsertionOrder() {
    // Two issuers, inserted out of order; cardano-ledger's Data.Map iterates ascending by KeyHash
    // (unsigned lexicographic byte order) — the encoder must sort, not preserve insertion order.
    Map<String, Long> counters = new LinkedHashMap<>();
    counters.put(java.util.HexFormat.of().formatHex(h28(0x02)), 5L); // inserted first
    counters.put(java.util.HexFormat.of().formatHex(h28(0x01)), 3L); // sorts first
    byte[] out = StakingQueryCodec.encodeOcertCounters(counters);
    String issuer01 = "581c" + "01".repeat(28);
    String issuer02 = "581c" + "02".repeat(28);
    // {issuer01: 3, issuer02: 5}
    assertArrayEquals(hex("a2" + issuer01 + "03" + issuer02 + "05"), out);
  }

  @Test
  void ocertCountersAt23EntriesUsesDefiniteMap() {
    Map<String, Long> counters = new LinkedHashMap<>();
    for (int i = 0; i < 23; i++) {
      counters.put(java.util.HexFormat.of().formatHex(h28(i)), (long) i);
    }
    byte[] out = StakingQueryCodec.encodeOcertCounters(counters);
    CborReader r = new CborReader(MemorySegment.ofArray(out));
    assertEquals(23, r.readMapHeader());
  }

  @Test
  void ocertCountersOver23EntriesUsesDefiniteMapForPraosVersionZero() {
    // Regression: PraosState is encoded under serialisation version 0. cardano-ledger's Map
    // decoder at that version accepts only a definite map, even though generic encodeMap switches
    // to an indefinite map above 23 entries at version >= 2. A real mainnet counter map crosses
    // this boundary; the old 0xbf encoding made cardano-cli fail with "expected map len".
    Map<String, Long> counters = new LinkedHashMap<>();
    for (int i = 0; i < 24; i++) {
      counters.put(java.util.HexFormat.of().formatHex(h28(i)), (long) i);
    }
    byte[] out = StakingQueryCodec.encodeOcertCounters(counters);
    assertEquals((byte) 0xb8, out[0], "two-byte definite map header");
    assertEquals((byte) 0x18, out[1], "24 map entries");
    CborReader r = new CborReader(MemorySegment.ofArray(out));
    assertEquals(24, r.readMapHeader());
    for (int entries = 0; entries < 24; entries++) {
      assertEquals(28, r.readByteString().byteSize());
      r.readUInt();
    }
  }

  // ---- I3: StakePoolParams (tag 17) + PoolState (tag 19)
  // -----------------------------------------

  /** A 32-byte hash whose every byte is {@code b} (a VRF key hash). */
  private static byte[] h32(int b) {
    byte[] out = new byte[32];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  @Test
  void stakePoolParamsIsNineElementArray() {
    // poolId 0x07, vrf 0x99, pledge 1_000_000, cost 340, margin 1/50, rewardAccount keyHash(0x55)
    // testnet, owners [keyHash(0xaa)], relays [], metadata null.
    PoolParameters pp =
        new PoolParameters(
            1_000_000L,
            340L,
            new Ratio(BigInteger.ONE, BigInteger.valueOf(50)),
            Credential.keyHash(h28(0x55)),
            List.of(Credential.keyHash(h28(0xaa))),
            List.of());
    var spp = new StakingQueryCodec.StakePoolParam(h28(0x07), h32(0x99), pp, 0);
    CborWriter w = new CborWriter();
    StakingQueryCodec.writeStakePool(w, spp);
    byte[] out = w.toByteArray();

    String poolId = "581c" + "07".repeat(28);
    String vrf = "5820" + "99".repeat(32);
    String pledge = "1a000f4240"; // 1_000_000
    String cost = "190154"; // 340
    String margin = "d81e82" + "01" + "1832"; // #6.30([1, 50])
    String reward = "581d" + "e0" + "55".repeat(28); // header 0xE0 (key, testnet) + 28-byte hash
    String owners = "d90102 81" + "581c" + "aa".repeat(28); // 258(set<b28> size 1)
    String relays = "80"; // []
    String metadata = "f6"; // null
    assertArrayEquals(
        hex("89" + poolId + vrf + pledge + cost + margin + reward + owners + relays + metadata),
        out);
  }

  @Test
  void stakePoolParamsReEmitsVerbatimRelaysAndMetadata() {
    // When the PoolParameters carry the raw relays + metadata sub-CBOR captured at registration,
    // the
    // 9-element StakePoolParams must re-emit those bytes verbatim (byte-exact vs cardano-node) —
    // NOT a re-encoding of the normalised relay model, and NOT a null metadata.
    byte[] rawRelays = hex("81 84 00 190bb9 4401020304 f6"); // [ [0, 3001, h'01020304', nil] ]
    byte[] rawMeta = hex("82 69 68747470733a2f2f78 5820" + "77".repeat(32)); // ["https://x", h32]
    PoolParameters pp =
        new PoolParameters(
                1_000_000L,
                340L,
                new Ratio(BigInteger.ONE, BigInteger.valueOf(50)),
                Credential.keyHash(h28(0x55)),
                List.of(Credential.keyHash(h28(0xaa))),
                // The normalised relay model deliberately DIFFERS from rawRelays (empty here) so
                // the
                // test proves the verbatim bytes win, not the re-encode path.
                List.of())
            .withRawWire(java.util.Optional.of(rawRelays), java.util.Optional.of(rawMeta));
    var spp = new StakingQueryCodec.StakePoolParam(h28(0x07), h32(0x99), pp, 0);
    CborWriter w = new CborWriter();
    StakingQueryCodec.writeStakePool(w, spp);
    byte[] out = w.toByteArray();

    String poolId = "581c" + "07".repeat(28);
    String vrf = "5820" + "99".repeat(32);
    String pledge = "1a000f4240";
    String cost = "190154";
    String margin = "d81e82" + "01" + "1832";
    String reward = "581d" + "e0" + "55".repeat(28);
    String owners = "d90102 81" + "581c" + "aa".repeat(28); // 258(set) of 1 owner
    String relays = "81 84 00 190bb9 4401020304 f6"; // verbatim raw relays
    String metadata = "82 69 68747470733a2f2f78 5820" + "77".repeat(32); // verbatim raw metadata
    assertArrayEquals(
        hex("89" + poolId + vrf + pledge + cost + margin + reward + owners + relays + metadata),
        out,
        "relays + metadata fields are byte-identical to the captured registration CBOR");
  }

  /**
   * The Leios {@code prototype-2026w30} ledger inserts an optional {@code leios_key} between {@code
   * vrf_keyhash} and {@code pledge} at protocol version ≥ 12, so {@code StakePoolParams} is a 10-
   * element group for a key-bearing pool. Upstream omits the slot entirely when there is no key —
   * hence 9-or-10, never a {@code nil} filler. See {@code lode/research/leios/w30-delta.md}.
   */
  @Test
  void stakePoolParamsCarriesTheLeiosKeyAsATenthElement() {
    byte[] rawLeiosKey = hex("82 5860" + "c1".repeat(96) + "5830" + "d2".repeat(48));
    PoolParameters pp =
        new PoolParameters(
                1_000_000L,
                340L,
                new Ratio(BigInteger.ONE, BigInteger.valueOf(50)),
                Credential.keyHash(h28(0x55)),
                List.of(Credential.keyHash(h28(0xaa))),
                List.of())
            .withLeiosKey(java.util.Optional.of(rawLeiosKey));
    var spp = new StakingQueryCodec.StakePoolParam(h28(0x07), h32(0x99), pp, 0);
    CborWriter w = new CborWriter();
    StakingQueryCodec.writeStakePool(w, spp);

    String poolId = "581c" + "07".repeat(28);
    String vrf = "5820" + "99".repeat(32);
    String leiosKey = "82 5860" + "c1".repeat(96) + "5830" + "d2".repeat(48);
    String pledge = "1a000f4240";
    String cost = "190154";
    String margin = "d81e82" + "01" + "1832";
    String reward = "581d" + "e0" + "55".repeat(28);
    String owners = "d90102 81" + "581c" + "aa".repeat(28);
    assertArrayEquals(
        hex(
            "8a" + poolId + vrf + leiosKey + pledge + cost + margin + reward + owners + "80"
                + "f6"),
        w.toByteArray(),
        "the leios_key sits between vrf_keyhash and pledge, and the group grows to 10");
  }

  @Test
  void stakePoolParamsOmitsAnAbsentLeiosKeySlot() {
    // No key ⇒ byte-identical to the pre-w30 9-element group: upstream omits the slot rather than
    // emitting a nil placeholder, so a Conway (pv-11) reply is unchanged.
    PoolParameters pp =
        new PoolParameters(
                1_000_000L,
                340L,
                new Ratio(BigInteger.ONE, BigInteger.valueOf(50)),
                Credential.keyHash(h28(0x55)),
                List.of(Credential.keyHash(h28(0xaa))),
                List.of())
            .withLeiosKey(java.util.Optional.empty());
    var spp = new StakingQueryCodec.StakePoolParam(h28(0x07), h32(0x99), pp, 0);
    CborWriter w = new CborWriter();
    StakingQueryCodec.writeStakePool(w, spp);

    String poolId = "581c" + "07".repeat(28);
    String vrf = "5820" + "99".repeat(32);
    assertArrayEquals(
        hex(
            "89"
                + poolId
                + vrf
                + "1a000f4240"
                + "190154"
                + "d81e82011832"
                + "581d"
                + "e0"
                + "55".repeat(28)
                + "d90102 81"
                + "581c"
                + "aa".repeat(28)
                + "80"
                + "f6"),
        w.toByteArray());
  }

  @Test
  void rewardAccountHeaderEncodesKindAndNetwork() {
    // key-hash, mainnet → 0xE0 | 1 = 0xE1; script-hash, testnet → 0xE0 | 0x10 = 0xF0.
    assertArrayEquals(
        hex("e1" + "55".repeat(28)),
        StakingQueryCodec.rewardAccountBytes(Credential.keyHash(h28(0x55)), 1));
    assertArrayEquals(
        hex("f0" + "66".repeat(28)),
        StakingQueryCodec.rewardAccountBytes(Credential.scriptHash(h28(0x66)), 0));
  }

  @Test
  void relaysEncodeEachSumArm() {
    // single_host_addr (ipv4) [0, port, ipv4, nil]; single_host_name [1, port, dns];
    // multi_host_name
    // [2, dns].
    byte[] ipv4 = {1, 2, 3, 4};
    CborWriter w = new CborWriter();
    StakingQueryCodec.writeRelays(
        w,
        List.of(
            new Relay.Address(ipv4, 3001),
            new Relay.Host("relay.example", 3002),
            new Relay.Srv("_svc.example")));
    byte[] out = w.toByteArray();
    String addr = "84 00 190bb9 4401020304 f6"; // [0, 3001, h'01020304', nil]
    String host = "83 01 190bba 6d72656c61792e6578616d706c65"; // [1, 3002, "relay.example"]
    String srv = "82 02 6c5f7376632e6578616d706c65"; // [2, "_svc.example"]
    assertArrayEquals(hex("83" + addr + host + srv), out);
  }

  @Test
  void relaysIpv6GoesInTheV6Slot() {
    // single_host_addr (ipv6) [0, port, nil, ipv6].
    byte[] ipv6 = new byte[16];
    java.util.Arrays.fill(ipv6, (byte) 0xab);
    CborWriter w = new CborWriter();
    StakingQueryCodec.writeRelays(w, List.of(new Relay.Address(ipv6, 4000)));
    // [ [0, 4000, nil, h'ab*16'] ]
    assertArrayEquals(hex("81 84 00 190fa0 f6 50" + "ab".repeat(16)), w.toByteArray());
  }

  @Test
  void poolParamsMapEmptyIsEmptyMap() {
    assertArrayEquals(hex("a0"), StakingQueryCodec.encodePoolParamsMap(List.of()));
  }

  @Test
  void poolStateIsFourElementArrayWrappable() {
    // One registered pool 0x07; retiring at epoch 200; deposit 500_000_000. future map empty.
    PoolParameters pp =
        new PoolParameters(0L, 0L, Ratio.ZERO, Credential.keyHash(h28(0x55)), List.of(), List.of());
    var spp = new StakingQueryCodec.StakePoolParam(h28(0x07), h32(0x99), pp, 0);
    Map<byte[], Long> retiring = new LinkedHashMap<>();
    retiring.put(h28(0x07), 200L);
    Map<byte[], Long> deposits = new LinkedHashMap<>();
    deposits.put(h28(0x07), 500_000_000L);
    byte[] inner = StakingQueryCodec.encodePoolState(List.of(spp), retiring, deposits);
    CborReader r = new CborReader(MemorySegment.ofArray(inner));
    assertEquals(4, r.readArrayHeader(), "QueryPoolStateResult is a 4-element array");
    assertEquals(1, r.readMapHeader()); // registered
    r.readByteString(); // poolId key
    assertEquals(9, r.readArrayHeader(), "value is a 9-element StakePoolParams");
    // skip the 9 fields
    for (int i = 0; i < 9; i++) {
      r.skipValue();
    }
    assertEquals(0, r.readMapHeader(), "future params empty");
    assertEquals(1, r.readMapHeader()); // retiring
    r.readByteString();
    assertEquals(200L, r.readUInt(), "retiring epoch");
    assertEquals(1, r.readMapHeader()); // deposits
    r.readByteString();
    assertEquals(500_000_000L, r.readUInt(), "pool deposit");
  }

  @Test
  void poolStateFourArgFormServesTheFutureMap() {
    // Same fixture as poolStateIsFourElementArrayWrappable, plus one staged re-registration (pool
    // 0x08) in the future map — the shape WS47 adds (field 1 of QueryPoolStateResult).
    PoolParameters pp =
        new PoolParameters(0L, 0L, Ratio.ZERO, Credential.keyHash(h28(0x55)), List.of(), List.of());
    var registered = new StakingQueryCodec.StakePoolParam(h28(0x07), h32(0x99), pp, 0);
    var future = new StakingQueryCodec.StakePoolParam(h28(0x08), h32(0xbb), pp, 0);
    byte[] inner =
        StakingQueryCodec.encodePoolState(
            List.of(registered), List.of(future), Map.of(), Map.of());
    CborReader r = new CborReader(MemorySegment.ofArray(inner));
    assertEquals(4, r.readArrayHeader(), "QueryPoolStateResult is a 4-element array");
    assertEquals(1, r.readMapHeader()); // registered
    r.readByteString();
    r.skipValue(); // the 9-field params
    assertEquals(1, r.readMapHeader(), "future carries the staged pool");
    assertArrayEquals(
        h28(0x08), r.readByteString().toArray(ValueLayout.JAVA_BYTE), "future map key = pool id");
    assertEquals(9, r.readArrayHeader(), "future value is a 9-element StakePoolParams too");
    assertArrayEquals(
        h28(0x08), r.readByteString().toArray(ValueLayout.JAVA_BYTE), "field 0 poolId");
    assertArrayEquals(h32(0xbb), r.readByteString().toArray(ValueLayout.JAVA_BYTE), "field 1 vrf");
  }

  @Test
  void wrapCborProducesTag24OverABytestring() {
    // mkSerialised = Serialised = #6.24(bstr .cbor inner): a CBOR tag 24 over the byte string.
    byte[] inner = hex("83 01 02 03");
    byte[] wrapped = StakingQueryCodec.wrapCbor(inner);
    // d818 (tag 24) then the byte string.
    assertEquals((byte) 0xd8, wrapped[0], "tag 24 high byte");
    assertEquals((byte) 0x18, wrapped[1], "tag 24 low byte");
    CborReader r = new CborReader(MemorySegment.ofArray(wrapped));
    assertEquals(24, r.readTag(), "outer is CBOR tag 24");
    assertEquals(2, r.peekMajorType(), "then a byte string");
    assertArrayEquals(inner, r.readByteString().toArray(ValueLayout.JAVA_BYTE));
  }

  @Test
  void poolParamsMapSortsByPoolIdAndOmitsMetadata() {
    // Two pools supplied out of order: 0x02 before 0x01. The encoder sorts the map keys
    // lexicographically (Haskell Ord).
    PoolParameters pp =
        new PoolParameters(0L, 0L, Ratio.ZERO, Credential.keyHash(h28(0x55)), List.of(), List.of());
    var p2 = new StakingQueryCodec.StakePoolParam(h28(0x02), h32(0x99), pp, 0);
    var p1 = new StakingQueryCodec.StakePoolParam(h28(0x01), h32(0x99), pp, 0);
    byte[] out = StakingQueryCodec.encodePoolParamsMap(List.of(p2, p1));
    CborReader r = new CborReader(MemorySegment.ofArray(out));
    assertEquals(2, r.readMapHeader());
    assertArrayEquals(
        h28(0x01), r.readByteString().toArray(ValueLayout.JAVA_BYTE), "0x01 sorts 1st");
    r.skipValue();
    assertArrayEquals(
        h28(0x02), r.readByteString().toArray(ValueLayout.JAVA_BYTE), "0x02 sorts 2nd");
  }

  // ---- I4: StakeSnapshots (tag 20) + StakeDistribution2 (tag 37)
  // ---------------------------------

  @Test
  void stakeSnapshotsIsPerPoolTripleAndTotals() {
    // Pool 0x07 with mark/set/go = 10/20/30; totals 10/20/30.
    Map<byte[], long[]> perPool = new LinkedHashMap<>();
    perPool.put(h28(0x07), new long[] {10, 20, 30});
    byte[] out = StakingQueryCodec.encodeStakeSnapshots(perPool, 10, 20, 30);
    String pool = "581c" + "07".repeat(28);
    // [ { pool: [10, 20, 30] }, 10, 20, 30 ]
    assertArrayEquals(hex("84 a1" + pool + "83 0a 14 181e" + " 0a 14 181e"), out);
  }

  @Test
  void stakeSnapshotsEmptyIsEmptyMapZeroTotals() {
    assertArrayEquals(
        hex("84 a0 00 00 00"),
        StakingQueryCodec.encodeStakeSnapshots(new LinkedHashMap<>(), 0, 0, 0));
  }

  @Test
  void poolDistrIsMapAndTotalActiveStake() {
    // One pool 0x07 with active stake 250, vrf 0x99; circulation 1000. The relative stake is the
    // Haskell Rational 250/1000 reduced to lowest terms = 1/4. The trailing pdTotalActiveStake is
    // the
    // sum of the pools' active stake (250 here). totalPoolStake field == the (unreduced) active
    // stake.
    var ips = new StakingQueryCodec.IndividualPoolStake(h28(0x07), 250, h32(0x99));
    byte[] out = StakingQueryCodec.encodePoolDistr(List.of(ips), 1000);
    String pool = "581c" + "07".repeat(28);
    String ratio = "d81e82 01 04"; // #6.30([1, 4]) — 250/1000 reduced
    String total = "18fa"; // 250 (individualTotalPoolStake)
    String vrf = "5820" + "99".repeat(32);
    String activeTotal = "18fa"; // pdTotalActiveStake = 250
    // [ { pool: [ratio, 250, vrf] }, 250 ]
    assertArrayEquals(hex("82 a1" + pool + "83" + ratio + total + vrf + activeTotal), out);
  }

  @Test
  void poolDistrZeroStakePoolEmitsZeroOverOne() {
    // A registered pool with zero active stake → the Haskell Rational normal form 0 % 1 and an
    // individual total of 0. The PoolDistr total is NonZero, so a zero sum is encoded as 1.
    var ips = new StakingQueryCodec.IndividualPoolStake(h28(0x07), 0, h32(0x99));
    byte[] out = StakingQueryCodec.encodePoolDistr(List.of(ips), 1000);
    String pool = "581c" + "07".repeat(28);
    String ratio = "d81e82 00 01"; // #6.30([0, 1])
    String total = "00"; // 0
    String vrf = "5820" + "99".repeat(32);
    // 9df9f98c: pdTotalActiveStake is NonZero. A zero sum is encoded as 1, the empty-distribution
    // normal form (knownNonZeroCoin @1), not as Coin 0.
    String activeTotal = "01";
    assertArrayEquals(hex("82 a1" + pool + "83" + ratio + total + vrf + activeTotal), out);
  }

  @Test
  void poolDistrEmptyIsTheNonZeroOneForm() {
    // 9df9f98c querySetSnapshotStakePoolDistr golden, first example (`def`): `82 a0 01`.
    assertArrayEquals(hex("82 a0 01"), StakingQueryCodec.encodePoolDistr(List.of(), 1000));
  }

  // ---- I3/I4 query-argument decoders ------------------------------------------------------------

  @Test
  void poolIdSetDecodes() {
    byte[] arg =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(h28(0x01))
            .writeBytes(h28(0x02))
            .toByteArray();
    Set<String> ids = StakingQueryCodec.decodePoolIdSet(arg);
    assertEquals(2, ids.size());
    assertTrue(ids.contains("01".repeat(28)));
    assertTrue(ids.contains("02".repeat(28)));
  }

  @Test
  void maybePoolIdSetNullMeansAll() {
    // null inner (Nothing) → null return = "all pools".
    byte[] arg = new CborWriter().writeNull().toByteArray();
    assertNull(StakingQueryCodec.decodeMaybePoolIdSet(arg));
    assertNull(StakingQueryCodec.decodeMaybePoolIdSet(null));
  }

  @Test
  void maybePoolIdSetBareSetIsTolerated() {
    // A bare 1-element pool-set [bytes28] (a cli sending a plain set, not the list-encoded Maybe)
    // is
    // tolerated — the outer array is the set itself.
    byte[] arg = new CborWriter().writeArrayHeader(1).writeBytes(h28(0x07)).toByteArray();
    Set<String> ids = StakingQueryCodec.decodeMaybePoolIdSet(arg);
    assertEquals(Set.of("07".repeat(28)), ids);
  }

  @Test
  void maybePoolIdSetListEncodedJustReturnsTheSet() {
    // The canonical node form: a list-encoded Maybe `Just s` = [s], where s is a 258-tagged set.
    //   81 (Just) | d90102 (258) | 81 (array 1) | 581c <28×07>
    byte[] arg =
        new CborWriter()
            .writeArrayHeader(1) // Just
            .writeTag(258)
            .writeArrayHeader(1) // the inner set
            .writeBytes(h28(0x07))
            .toByteArray();
    Set<String> ids = StakingQueryCodec.decodeMaybePoolIdSet(arg);
    assertEquals(Set.of("07".repeat(28)), ids);
  }

  @Test
  void maybePoolIdSetListEncodedNothingIsAll() {
    // list-encoded Maybe Nothing = [] (0x80) → null = "all pools".
    byte[] arg = new CborWriter().writeArrayHeader(0).toByteArray();
    assertNull(StakingQueryCodec.decodeMaybePoolIdSet(arg));
  }

  // ---- I5: GetFilteredVoteDelegatees (tag 28) + GetProposals (tag 31)
  // ----------------------------

  /** Encode a single DRep via the codec's writeDRep, returning its bytes. */
  private static byte[] drep(DRep d) {
    CborWriter w = new CborWriter();
    StakingQueryCodec.writeDRep(w, d);
    return w.toByteArray();
  }

  @Test
  void drepKeyHashEncodesAsTwoElementArray() {
    // DRepKeyHash → [0, keyhash_b28] = 82 00 581c<28×ab> (cardano-ledger Sum DRepKeyHash 0).
    byte[] out = drep(new DRep.Credentialed(Credential.keyHash(h28(0xab))));
    assertArrayEquals(hex("82 00 581c" + "ab".repeat(28)), out);
  }

  @Test
  void drepScriptHashEncodesAsTwoElementArray() {
    // DRepScriptHash → [1, scripthash_b28] = 82 01 581c<28×cd> (Sum DRepScriptHash 1).
    byte[] out = drep(new DRep.Credentialed(Credential.scriptHash(h28(0xcd))));
    assertArrayEquals(hex("82 01 581c" + "cd".repeat(28)), out);
  }

  @Test
  void drepAbstainEncodesAsSingleElementArray() {
    // DRepAlwaysAbstain → [2] = 81 02 (Sum DRepAlwaysAbstain 2, no fields).
    assertArrayEquals(hex("81 02"), drep(new DRep.Abstain()));
  }

  @Test
  void drepNoConfidenceEncodesAsSingleElementArray() {
    // DRepAlwaysNoConfidence → [3] = 81 03 (Sum DRepAlwaysNoConfidence 3, no fields).
    assertArrayEquals(hex("81 03"), drep(new DRep.NoConfidence()));
  }

  @Test
  void voteDelegateesEmptyIsEmptyMap() {
    assertArrayEquals(hex("a0"), StakingQueryCodec.encodeVoteDelegatees(new LinkedHashMap<>()));
  }

  @Test
  void voteDelegateesMapIsKeyedInCredentialOrderWithDRepValues() {
    // Two stake creds (a key-hash and a script-hash), in Ord order script-cred-first; values a
    // key-DRep and an abstain pseudo-DRep. Verifies the credential key shape + DRep value encoding.
    Map<Credential, DRep> delegatees = new LinkedHashMap<>();
    Credential keyCred = Credential.keyHash(h28(0xaa)); // key-hash → constructor 0
    Credential scriptCred =
        Credential.scriptHash(h28(0xbb)); // script-hash → constructor 1, sorts first
    delegatees.put(keyCred, new DRep.Credentialed(Credential.keyHash(h28(0x11))));
    delegatees.put(scriptCred, new DRep.Abstain());
    byte[] out = StakingQueryCodec.encodeVoteDelegatees(delegatees);
    // Credential Ord: ScriptHashObj (script) precedes KeyHashObj (key); the script cred is first.
    String scriptKey = "82 01 581c" + "bb".repeat(28); // credential [1, b28]
    String abstainVal = "81 02"; // DRep abstain [2]
    String keyKey = "82 00 581c" + "aa".repeat(28); // credential [0, b28]
    String keyDrepVal = "82 00 581c" + "11".repeat(28); // DRep [0, keyhash]
    assertArrayEquals(
        hex("a2" + scriptKey + abstainVal + keyKey + keyDrepVal),
        out,
        "map<cred,DRep> in Ord order");
  }

  @Test
  void proposalsEmptyIsEmptyDefiniteArray() {
    // An empty Seq encodes as a definite-length zero array (encodeSeq's variable-length ≤ 23
    // branch).
    assertArrayEquals(hex("80"), StakingQueryCodec.encodeProposalsEmpty());
  }

  @Test
  void proposalsSeqEmitsVerbatimGovActionStatesInOrder() {
    // GetProposals = Seq (GovActionState), each element re-emitted verbatim. Two stub
    // GovActionStates
    // → a definite 2-array (≤ 23) of their exact bytes, in the given (proposal) order.
    byte[] gasA = hex("87 01 02 03 04 05 06 07");
    byte[] gasB = hex("87 11 12 13 14 15 16 17");
    byte[] out = StakingQueryCodec.encodeProposals(List.of(gasA, gasB));
    assertArrayEquals(hex("82 87 01 02 03 04 05 06 07 87 11 12 13 14 15 16 17"), out);
  }

  @Test
  void govActionStateEncodesSevenFieldsByteExact() {
    // Build a GovActionState the way cardano-ledger does (EncCBOR GovActionState, released 7-field
    // form): [gasId, ccVotes, drepVotes, poolVotes, procedure(verbatim), proposedIn, expiresAfter].
    byte[] txId = h28(0xaa);
    byte[] procedure =
        hex(
            "84 1a 00 0f 42 40 41 00 81 06 82 68 68 74 74 70 73 3a 2f 2f 58 20"
                + " 22".repeat(32)); // a proposal_procedure in the stock form (WS80)
    // One CC-hot key vote (Yes), no DRep votes, one pool vote (No).
    byte[] ccHotKey = h28(0xc1);
    byte[] poolKey = h28(0xd2);
    var ccVotes = new java.util.LinkedHashMap<Credential, Governance.Vote>();
    ccVotes.put(Credential.keyHash(ccHotKey), Governance.Vote.YES);
    var drepVotes = new java.util.LinkedHashMap<Credential, Governance.Vote>();
    var poolVotes = new java.util.LinkedHashMap<byte[], Governance.Vote>();
    poolVotes.put(poolKey, Governance.Vote.NO);

    byte[] out =
        StakingQueryCodec.encodeGovActionState(
            new StakingQueryCodec.GovActionStateView(
                new Governance.GovActionId(txId, 0),
                ccVotes,
                drepVotes,
                poolVotes,
                procedure,
                300,
                330));

    // Hand-derived expected bytes (cardano-ledger EncCBOR GovActionState, 7-field released form):
    //   87 array(7)
    //     gasId [txId, 0] ; ccVotes {cred[0,kh]:1} ; drepVotes {} ; poolVotes {kh:0} ;
    //     procedure (verbatim) ; proposedIn 300 (0x19012c) ; expiresAfter 330 (0x19014a)
    com.zw3rk.bean.cbor.CborWriter exp =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeArrayHeader(7)
            .writeArrayHeader(2)
            .writeBytes(txId)
            .writeUInt(0) // gasId
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(ccHotKey)
            .writeUInt(1) // ccVotes
            .writeMapHeader(0) // drepVotes
            .writeMapHeader(1)
            .writeBytes(poolKey)
            .writeUInt(0); // poolVotes
    exp.writeEncoded(procedure).writeUInt(300).writeUInt(330);
    assertArrayEquals(exp.toByteArray(), out, "byte-exact 7-field GovActionState");
  }

  @Test
  void govActionStateSortsVoteMapKeysInOrd() {
    // Vote-map keys must be in cardano-ledger Map (Ord) order: pool key-hashes by unsigned bytes.
    byte[] txId = h28(0xee);
    byte[] procedure =
        hex(
            "84 1a 00 0f 42 40 41 00 81 06 82 68 68 74 74 70 73 3a 2f 2f 58 20"
                + " 22".repeat(32)); // a stock-form procedure; its shape is irrelevant to ordering
    byte[] poolHi = h28(0xff);
    byte[] poolLo = h28(0x01);
    var poolVotes = new java.util.LinkedHashMap<byte[], Governance.Vote>();
    poolVotes.put(poolHi, Governance.Vote.YES); // inserted out of order
    poolVotes.put(poolLo, Governance.Vote.NO);
    byte[] out =
        StakingQueryCodec.encodeGovActionState(
            new StakingQueryCodec.GovActionStateView(
                new Governance.GovActionId(txId, 0),
                new java.util.LinkedHashMap<>(),
                new java.util.LinkedHashMap<>(),
                poolVotes,
                procedure,
                1,
                2));
    CborReader r = new CborReader(MemorySegment.ofArray(out));
    assertEquals(7, r.readArrayHeader());
    r.readArrayHeader();
    r.readByteString();
    r.readUInt(); // gasId
    assertEquals(0, r.readMapHeader()); // ccVotes {}
    assertEquals(0, r.readMapHeader()); // drepVotes {}
    assertEquals(2, r.readMapHeader()); // poolVotes
    byte[] firstKey = r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    assertArrayEquals(poolLo, firstKey, "lowest key-hash first (unsigned Ord)");
  }

  @Test
  void proposalsSeqOver23IsIndefinite() {
    // > 23 elements ⇒ indefinite-length Seq (0x9f … 0xff), matching encodeSeq's variable-length
    // form.
    java.util.List<byte[]> many = new java.util.ArrayList<>();
    for (int i = 0; i < 24; i++) {
      many.add(hex("81 00")); // a trivial 1-element array element
    }
    byte[] out = StakingQueryCodec.encodeProposals(many);
    assertEquals((byte) 0x9f, out[0], "indefinite array header");
    assertEquals((byte) 0xff, out[out.length - 1], "break terminator");
  }

  // ---- CN22 / CN51: credential-set arguments ---------------------------------------------------

  /** {@code 9f 00 581c<h> ff}: an indefinite-length Credential tuple. */
  private static byte[] indefTuple(int credType, int fill) {
    return new CborWriter()
        .writeEncoded(hex("9f"))
        .writeUInt(credType)
        .writeBytes(h28(fill))
        .writeEncoded(hex("ff"))
        .toByteArray();
  }

  private static byte[] concat(byte[]... parts) {
    java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
    for (byte[] p : parts) {
      o.writeBytes(p);
    }
    return o.toByteArray();
  }

  /** CN51 (+): an indefinite tuple decodes, in a definite set and beside a definite tuple. */
  @Test
  void cn51IndefiniteCredentialTupleIsAccepted() {
    byte[] set = concat(hex("82"), indefTuple(0, 0x11), cred(1, 0x22));
    Set<Credential> out = StakingQueryCodec.decodeCredentialSet(set);
    assertEquals(2, out.size());
    assertTrue(out.contains(new Credential(false, h28(0x11))));
    assertTrue(out.contains(new Credential(true, h28(0x22))));
  }

  /** CN51 (-): a 3-element tuple and a tuple missing its break are still refused. */
  @Test
  void cn51MalformedTuplesAreRefused() {
    byte[] three =
        concat(
            hex("81 83 00"), new CborWriter().writeBytes(h28(1)).toByteArray(), hex("00"));
    assertThrows(IllegalArgumentException.class, () -> StakingQueryCodec.decodeCredentialSet(three));
    byte[] extra =
        concat(
            hex("81 9f 00"),
            new CborWriter().writeBytes(h28(1)).toByteArray(),
            hex("00 ff"));
    assertThrows(IllegalArgumentException.class, () -> StakingQueryCodec.decodeCredentialSet(extra));
  }

  /** CN22 (-): a repeated credential or pool id fails the whole query decode. */
  @Test
  void cn22DuplicateElementsAreRefused() {
    byte[] dupCreds = concat(hex("d90102 82"), cred(0, 0x33), cred(0, 0x33));
    assertThrows(
        IllegalArgumentException.class, () -> StakingQueryCodec.decodeCredentialSet(dupCreds));
    byte[] dupIndef = concat(hex("82"), indefTuple(1, 0x44), cred(1, 0x44));
    assertThrows(
        IllegalArgumentException.class, () -> StakingQueryCodec.decodeCredentialSet(dupIndef));
    byte[] dupPools =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(h28(0x05))
            .writeBytes(h28(0x05))
            .toByteArray();
    assertThrows(IllegalArgumentException.class, () -> StakingQueryCodec.decodePoolIdSet(dupPools));
  }

  /** CN22 (+): distinct elements and the same hash under the two constructors decode; so does {}. */
  @Test
  void cn22DistinctAndEmptySetsStillDecode() {
    byte[] distinct = concat(hex("d90102 82"), cred(0, 0x33), cred(1, 0x33));
    assertEquals(2, StakingQueryCodec.decodeCredentialSet(distinct).size());
    assertEquals(0, StakingQueryCodec.decodeCredentialSet(hex("80")).size());
    assertEquals(0, StakingQueryCodec.decodePoolIdSet(hex("d9010280")).size());
  }
}
