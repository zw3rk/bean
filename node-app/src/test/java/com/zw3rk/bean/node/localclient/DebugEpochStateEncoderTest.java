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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.GenesisDelegations;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * DEBUG-EPOCHSTATE section tests: {@code ChainAccountState}, {@code DState}, {@code PState}
 * and {@code VState}. Every expectation is hand-derived from the pinned ledger sources for the
 * stock CLI's vintage (cardano-ledger {@code cardano-ledger-core-1.17.0.0}, with the newer
 * {@code a8202cd7f3} shape cited where it differs), never from a node's output — the
 * stock-node oracle then checks the same bytes at a real chain point.
 */
final class DebugEpochStateEncoderTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final Credential KEY = Credential.keyHash(new byte[28]);
  private static final Credential SCRIPT = Credential.scriptHash(filled(28, 0x01));

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  /**
   * (+) {@code ChainAccountState = [treasury, reserves]}. The two coins ride as bare uints.
   */
  @Test
  void chainAccountStateIsTwoCoins() {
    assertEquals(
        "82186418c8",
        HEX.formatHex(DebugEpochStateEncoder.encodeChainAccountState(100L, 200L)),
        "82 [2-list] 18 64 [100] 18 c8 [200]");
  }

  /**
   * (+) script credentials sort before key credentials (Haskell derived {@code Ord}:
   * {@code ScriptHashObj} is the first constructor), then hashes compare unsigned.
   * Catches reusing the checkpoint's key-first order on the wire.
   */
  @Test
  void scriptCredentialsSortFirst() {
    Credential keyLow = Credential.keyHash(filled(28, 0x00));
    Credential keyHigh = Credential.keyHash(filled(28, 0xff));
    Credential scriptHigh = Credential.scriptHash(filled(28, 0xff));

    assertTrue(
        DebugEpochStateEncoder.SCRIPT_FIRST.compare(SCRIPT, KEY) < 0, "script before key");
    assertTrue(
        DebugEpochStateEncoder.SCRIPT_FIRST.compare(KEY, SCRIPT) > 0, "key after script");
    assertTrue(
        DebugEpochStateEncoder.SCRIPT_FIRST.compare(keyLow, keyHigh) < 0,
        "same kind: unsigned byte order");
    assertTrue(
        DebugEpochStateEncoder.SCRIPT_FIRST.compare(scriptHigh, keyLow) < 0,
        "any script before any key");
  }

  /**
   * (+) credential and DRep targets encode with the upstream tags: {@code [0, kh]}, {@code [1,
   * sh]}, {@code [2]}, {@code [3]}.
   */
  @Test
  void credentialsAndDRepsCarryUpstreamTags() {
    CborWriter w = new CborWriter();
    DebugEpochStateEncoder.writeCredential(w, KEY);
    assertEquals(
        "8200581c" + "00".repeat(28), HEX.formatHex(w.toByteArray()), "[0, 28 zero bytes]");

    w = new CborWriter();
    DebugEpochStateEncoder.writeCredential(w, SCRIPT);
    assertEquals(
        "8201581c" + "01".repeat(28), HEX.formatHex(w.toByteArray()), "[1, 28 0x01 bytes]");

    w = new CborWriter();
    DebugEpochStateEncoder.writeDRep(w, new DelegationCerts.DRep.Abstain());
    assertEquals("8102", HEX.formatHex(w.toByteArray()), "[2]");

    w = new CborWriter();
    DebugEpochStateEncoder.writeDRep(w, new DelegationCerts.DRep.NoConfidence());
    assertEquals("8103", HEX.formatHex(w.toByteArray()), "[3]");

    w = new CborWriter();
    DebugEpochStateEncoder.writeDRep(w, new DelegationCerts.DRep.Credentialed(KEY));
    assertEquals(
        "8200581c" + "00".repeat(28), HEX.formatHex(w.toByteArray()), "credentialed DRep is a credential");
  }

  /**
   * (+) one {@code UMElem = [rdPair, ptrs, pool | [], drep | []]}: the reward pair rides as
   * {@code [[reward, deposit]]}, the pointer set is the empty tag-258 set, absent delegations
   * use the strict {@code []} form.
   */
  @Test
  void uMElemIsFourFieldsWithStrictMaybes() {
    CborWriter w = new CborWriter();
    DebugEpochStateEncoder.writeUMElem(
        w, 500L, 100L, filled(28, 0x61), new DelegationCerts.DRep.Abstain());
    assertEquals(
        "8481821901f41864d901028081581c" + "61".repeat(28) + "818102",
        HEX.formatHex(w.toByteArray()),
        "84 [4] 81 82 [pair] 1901f4 [500] 1864 [100] d90102 80 [no ptrs]"
            + " 81 581c [pool] 81 8102 [abstain]");

    w = new CborWriter();
    DebugEpochStateEncoder.writeUMElem(w, 0L, 0L, null, null);
    assertEquals(
        "8481820000d90102808080",
        HEX.formatHex(w.toByteArray()),
        "zero pair still rides; both delegations absent");
  }

  /** (+) the empty {@code InstantaneousRewards} is {@code [{}, {}, 0, 0]}. */
  @Test
  void emptyInstantaneousRewardsIsFourFields() {
    CborWriter w = new CborWriter();
    DebugEpochStateEncoder.writeEmptyInstantaneousRewards(w);
    assertEquals("84a0a00000", HEX.formatHex(w.toByteArray()));
  }

  /**
   * (-) {@code DState = [unified, futureGenDelegs, genDelegs, iRewards]} with {@code unified ::
   * UMap = [elems, ptrs]}: the elems map is script-first on the wire even though the input map
   * iterates key-first, and the pointer map is empty on Conway. Fails on an encoder that emits
   * the later account-map shape or reuses the checkpoint order.
   */
  @Test
  void dStateSortsAccountsScriptFirst() {
    // Deliberately key-first iteration order: the encoder must still emit script-first.
    Map<Credential, DebugEpochStateEncoder.AccountView> accounts = new LinkedHashMap<>();
    accounts.put(KEY, new DebugEpochStateEncoder.AccountView(9L, 2L, null, null));
    accounts.put(SCRIPT, new DebugEpochStateEncoder.AccountView(7L, 2L, null, null));
    Map<String, GenesisDelegations.Delegate> genDelegs =
        Map.of(
            "aa".repeat(28),
            new GenesisDelegations.Delegate("bb".repeat(28), "cc".repeat(32)));

    byte[] encoded = DebugEpochStateEncoder.encodeDState(accounts, genDelegs);

    CborReader r = new CborReader(MemorySegment.ofArray(encoded));
    assertEquals(4, r.readArrayHeader(), "DState is 4 fields");
    assertEquals(2, r.readArrayHeader(), "unified map is [elems, ptrs]");
    assertEquals(2, r.readMapHeader(), "two credential rows");
    // First key on the wire must be the script credential.
    assertEquals(2, r.readArrayHeader());
    assertEquals(1, r.readUInt(), "script tag first");
    r.skipValue();
    r.skipValue(); // the script UMElem
    assertEquals(2, r.readArrayHeader());
    assertEquals(0, r.readUInt(), "key tag second");
    r.skipValue();
    r.skipValue(); // the key UMElem
    assertEquals(0, r.readMapHeader(), "no pointer rows on Conway");
    // futureGenDelegs: empty map at every Conway point.
    assertEquals(0, r.readMapHeader(), "no future genesis delegations");
    // genDelegs: the bare map, one entry.
    assertEquals(1, r.readMapHeader(), "one genesis delegation");
    r.skipValue(); // genesis key hash
    r.skipValue(); // [delegate, vrf]
    // iRewards: [{}, {}, 0, 0].
    assertEquals(4, r.readArrayHeader());
    assertEquals(0, r.readMapHeader());
    assertEquals(0, r.readMapHeader());
    assertEquals(0, r.readUInt());
    assertEquals(0, r.readUInt());
  }

  /**
   * (+) the genesis-delegation pair is {@code [delegateKeyHash28, vrfKeyHash32]} under its
   * genesis-key hash, keys unsigned-ascending.
   */
  @Test
  void genDelegsPairsCarryDelegateAndVrf() {
    Map<String, GenesisDelegations.Delegate> genDelegs =
        Map.of(
            "ff".repeat(28),
            new GenesisDelegations.Delegate("bb".repeat(28), "cc".repeat(32)),
            "00".repeat(28),
            new GenesisDelegations.Delegate("dd".repeat(28), "ee".repeat(32)));
    CborWriter w = new CborWriter();
    DebugEpochStateEncoder.writeGenDelegs(w, genDelegs);

    CborReader r = new CborReader(MemorySegment.ofArray(w.toByteArray()));
    assertEquals(2, r.readMapHeader());
    // Unsigned-ascending: the 0x00 key first.
    assertArrayEquals(filled(28, 0x00), readBytes(r, 28), "genesis key ascending");
    assertEquals(2, r.readArrayHeader());
    assertArrayEquals(filled(28, 0xdd), readBytes(r, 28), "delegate key hash");
    assertArrayEquals(filled(32, 0xee), readBytes(r, 32), "vrf key hash");
    assertArrayEquals(filled(28, 0xff), readBytes(r, 28), "second genesis key");
    r.skipValue(); // second pair
  }

  private static byte[] readBytes(CborReader r, int n) {
    byte[] out = com.zw3rk.bean.cbor.CborSegments.bytes(r.readByteString());
    assertEquals(n, out.length, "expected byte-string length");
    return out;
  }

  // ---- PState -------------------------------------------------------------------------

  private static final byte[] VRF = filled(32, 0x11);
  private static final byte[] POOL = filled(28, 0x22);
  private static final Credential REWARD = Credential.keyHash(POOL);
  private static final byte[] RELAYS =
      HEX.parseHex("8301f66d72656c61792e6578616d706c65"); // [1, null, "relay.example"]
  private static final byte[] METADATA =
      new CborWriter()
          .writeArrayHeader(2)
          .writeText("https://a.b")
          .writeBytes(filled(32, 0xaa))
          .toByteArray();

  /**
   * (+) {@code StakePoolState} is the fixed 11-field record with the {@code AccountId} (bare
   * credential) at field 6 — unlike the {@code AccountAddress} in the registration params. The
   * BLS and metadata slots use the default {@code StrictMaybe} instance (absent = {@code 80},
   * present = {@code 81} + the item), not the flat form's bare-or-omitted slots.
   */
  @Test
  void stakePoolStateIsElevenFieldsWithAccountId() {
    CborWriter w = new CborWriter();
    DebugEpochStateEncoder.writeStakePoolState(
        w,
        VRF,
        null, // no BLS key
        1000L,
        340_000_000L,
        1L,
        50L,
        REWARD,
        List.of(Credential.keyHash(filled(28, 0x33))),
        RELAYS,
        METADATA,
        500_000_000L,
        List.of(Credential.scriptHash(filled(28, 0x44))));

    assertEquals(
        "8b"
            + "5820" + "11".repeat(32)
            + "80" // no BLS key: SNothing
            + "1903e8"
            + "1a1443fd00"
            + "d81e82011832"
            + "8200581c" + "22".repeat(28)
            + "d90102" + "81581c" + "33".repeat(28)
            + "8301f66d72656c61792e6578616d706c65"
            + "81" + "826b68747470733a2f2f612e625820" + "aa".repeat(32)
            + "1a1dcd6500"
            + "d90102" + "818201581c" + "44".repeat(28),
        HEX.formatHex(w.toByteArray()));
  }

  /** (+) a present BLS key in the record form rides as {@code 81} + the item. */
  @Test
  void stakePoolStateBlsPresentIsWrapped() {
    byte[] bls =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(filled(48, 0x55))
            .writeBytes(filled(96, 0x66))
            .toByteArray();
    CborWriter w = new CborWriter();
    DebugEpochStateEncoder.writeStakePoolState(
        w, VRF, bls, 1000L, 340_000_000L, 1L, 50L, REWARD, List.of(), RELAYS, null, 0L,
        List.of());

    CborReader r = new CborReader(MemorySegment.ofArray(w.toByteArray()));
    assertEquals(11, r.readArrayHeader(), "StakePoolState is 11 fields");
    r.skipValue(); // vrf
    assertEquals(1, r.readArrayHeader(), "BLS slot is a 1-list");
    assertArrayEquals(bls, com.zw3rk.bean.cbor.CborSegments.bytes(r.readRawItem()));
  }

  /**
   * (+) {@code StakePoolParams}: 9 fields Conway, 10 with the BLS item at index 2 on Dijkstra
   * when a BLS key is present — and still 9 on Dijkstra without one (no null placeholder).
   */
  @Test
  void stakePoolParamsGrowsByOneForBlsOnDijkstra() {
    byte[] bls =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(filled(48, 0x55))
            .writeBytes(filled(96, 0x66))
            .toByteArray();

    CborWriter conway = new CborWriter();
    DebugEpochStateEncoder.writeStakePoolParams(
        conway, POOL, VRF, null, false, 1000L, 340_000_000L, 1L, 50L, REWARD, 1,
        List.of(Credential.keyHash(filled(28, 0x33))), RELAYS, METADATA);
    CborReader r = new CborReader(MemorySegment.ofArray(conway.toByteArray()));
    assertEquals(9, r.readArrayHeader(), "Conway: 9 fields");
    assertArrayEquals(POOL, readBytes(r, 28), "field 0 is the pool id");
    assertArrayEquals(VRF, readBytes(r, 32), "field 1 is the VRF hash");
    assertEquals(1000L, r.readUInt(), "field 2 is the pledge (no BLS slot)");
    for (int i = 0; i < 5; i++) {
      r.skipValue(); // cost, margin, account address, owners, relays
    }
    assertArrayEquals(
        METADATA,
        com.zw3rk.bean.cbor.CborSegments.bytes(r.readRawItem()),
        "flat-form metadata rides bare (encodeNullStrictMaybe), unlike the record form's 81");

    CborWriter dijkstra = new CborWriter();
    DebugEpochStateEncoder.writeStakePoolParams(
        dijkstra, POOL, VRF, bls, true, 1000L, 340_000_000L, 1L, 50L, REWARD, 1,
        List.of(Credential.keyHash(filled(28, 0x33))), RELAYS, null);
    r = new CborReader(MemorySegment.ofArray(dijkstra.toByteArray()));
    assertEquals(10, r.readArrayHeader(), "Dijkstra with BLS: 10 fields");
    r.skipValue(); // pool id
    r.skipValue(); // vrf
    assertEquals(2, r.readArrayHeader(), "field 2 is the BLS item");
    r.skipValue(); // pubkey
    r.skipValue(); // proof
    assertEquals(1000L, r.readUInt(), "field 3 is the pledge");

    CborWriter dijkstraNoBls = new CborWriter();
    DebugEpochStateEncoder.writeStakePoolParams(
        dijkstraNoBls, POOL, VRF, null, true, 1000L, 340_000_000L, 1L, 50L, REWARD, 1,
        List.of(Credential.keyHash(filled(28, 0x33))), RELAYS, null);
    r = new CborReader(MemorySegment.ofArray(dijkstraNoBls.toByteArray()));
    assertEquals(9, r.readArrayHeader(), "Dijkstra without BLS: still 9 fields");
  }

  /**
   * R6/F6: the flat-row BLS slot is the BARE {@code BlsKey} item — {@code [pubkey96, pop48]} at
   * index 2 — per the prototype (cardano-ledger {@code 9df9f98} {@code State/StakePool.hs}
   * {@code withStakePoolParamsFlatEncoding}: v12+ writes {@code encCBOR lk} bare at index 2, and
   * omits the slot when the key is absent). It is NOT the record-row {@code BlsKeyState}
   * {@code [BlsKey, EpochNo]} pair: that pair lives only in the {@code StakePoolState} rows
   * (pinned by {@code blsStateItemIsKeyPlusEpoch}). In particular the master pin {@code
   * a8202cd7f3} (state row {@code spsBlsKey :: StrictMaybe BlsKey}) is NOT followed — the served
   * state rows keep the prototype's pair, which is what the w47 oracle serves.
   */
  @Test
  void flatRowBlsSlotIsTheBareKeyPerPrototype() {
    byte[] vk = filled(96, 0x66);
    byte[] pop = filled(48, 0x55);
    byte[] bls =
        new CborWriter().writeArrayHeader(2).writeBytes(vk).writeBytes(pop).toByteArray();

    CborWriter dijkstra = new CborWriter();
    DebugEpochStateEncoder.writeStakePoolParams(
        dijkstra, POOL, VRF, bls, true, 1000L, 340_000_000L, 1L, 50L, REWARD, 1,
        List.of(Credential.keyHash(filled(28, 0x33))), RELAYS, null);
    CborReader r = new CborReader(MemorySegment.ofArray(dijkstra.toByteArray()));
    assertEquals(10, r.readArrayHeader(), "Dijkstra with BLS: 10 fields");
    r.skipValue(); // pool id
    r.skipValue(); // vrf
    assertArrayEquals(
        bls,
        com.zw3rk.bean.cbor.CborSegments.bytes(r.readRawItem()),
        "field 2 is the verbatim bare BlsKey item, not a state pair");
  }

  /**
   * (-) a registration without captured relay bytes refuses instead of re-encoding the
   * lossy normalised model. Fails on an encoder that fabricates relays from the model.
   */
  @Test
  void missingRelayBytesRefuse() {
    CborWriter w = new CborWriter();
    try {
      DebugEpochStateEncoder.writeStakePoolState(
          w, VRF, null, 1000L, 340_000_000L, 1L, 50L, REWARD, List.of(), null, null, 0L,
          List.of());
      throw new AssertionError("expected refusal without relay bytes");
    } catch (UnsupportedOperationException expected) {
      // Fail-closed: no fabricated relays.
    }
  }

  // ---- VState ----

  /**
   * (+) {@code DRepState = [expiry, anchor, deposit, delegs]}: the anchor rides verbatim, the
   * delegators sort script-first even when supplied key-first.
   */
  @Test
  void drepStateIsFourFieldsWithVerbatimAnchor() {
    byte[] anchor =
        new CborWriter()
            .writeArrayHeader(2)
            .writeText("https://x.com/a")
            .writeBytes(filled(32, 0x02))
            .toByteArray();
    Credential keyDelegator = Credential.keyHash(filled(28, 0x00));
    Credential scriptDelegator = Credential.scriptHash(filled(28, 0x03));

    CborWriter w = new CborWriter();
    DebugEpochStateEncoder.writeDRepState(
        w,
        new DebugEpochStateEncoder.DRepStateView(
            500L, anchor, 500_000_000L, List.of(keyDelegator, scriptDelegator)));
    assertEquals(
        "84" // [4]
            + "1901f4" // 500
            + "81" + "82" + "6f" + "68747470733a2f2f782e636f6d2f61" + "5820" + "02".repeat(32)
            + "1a1dcd6500" // 500000000
            + "d90102" + "82" // tag-258 set of 2, script first
            + "8201" + "581c" + "03".repeat(28)
            + "8200" + "581c" + "00".repeat(28),
        HEX.formatHex(w.toByteArray()));
  }

  /**
   * (+) an absent item under the default {@code Maybe}/{@code StrictMaybe} instances is {@code
   * 80}, present is {@code 81} + the item (never {@code f6} — that is only the explicit {@code
   * encodeNull*Maybe} family). Catches using the null wire value here.
   */
  @Test
  void maybeItemIsEmptyOrSingletonList() {
    CborWriter absent = new CborWriter();
    DebugEpochStateEncoder.writeMaybeItem(absent, null);
    assertEquals("80", HEX.formatHex(absent.toByteArray()));

    CborWriter present = new CborWriter();
    DebugEpochStateEncoder.writeMaybeItem(present, HEX.parseHex("182a"));
    assertEquals("81182a", HEX.formatHex(present.toByteArray()));
  }

  /** (+) a DRep without anchor encodes {@code SNothing} ({@code 80}), not {@code f6}. */
  @Test
  void drepStateWithoutAnchorIsNull() {
    CborWriter w = new CborWriter();
    DebugEpochStateEncoder.writeDRepState(
        w, new DebugEpochStateEncoder.DRepStateView(10L, null, 0L, List.of()));
    assertEquals("840a8000d9010280", HEX.formatHex(w.toByteArray()), "[10, [], 0, []]");
  }

  /**
   * (+) the sparse-map rule ({@code GovCert.hs:273-277}): resign wins over a lingering hot
   * credential; a member that never authorized has no entry.
   */
  @Test
  void committeeAuthFusionMatchesGovCert() {
    Credential hot = Credential.keyHash(filled(28, 0x09));

    assertEquals(
        Optional.of(new DebugEpochStateEncoder.CommitteeAuth.Hot(hot)),
        DebugEpochStateEncoder.toCommitteeAuth(false, Optional.of(hot), null),
        "authorized member keeps its hot credential");
    assertEquals(
        Optional.of(new DebugEpochStateEncoder.CommitteeAuth.Resigned(null)),
        DebugEpochStateEncoder.toCommitteeAuth(true, Optional.of(hot), null),
        "resign overwrites the hot credential in place, anchor SNothing");
    assertEquals(
        Optional.empty(),
        DebugEpochStateEncoder.toCommitteeAuth(false, Optional.empty(), null),
        "a seated member that never authorized has no csCommitteeCreds entry");
  }

  /**
   * (+) {@code VState = [drepMap, committeeMap, dormant]}: both maps script-first, the
   * committee map carries only authorized/resigned members.
   */
  @Test
  void vStateIsThreeFieldsWithSparseCommittee() {
    Credential drepKey = Credential.keyHash(filled(28, 0x00));
    Credential drepScript = Credential.scriptHash(filled(28, 0x01));
    Credential coldScript = Credential.scriptHash(filled(28, 0x02));
    Credential coldKey = Credential.keyHash(filled(28, 0x04));
    Credential hot = Credential.keyHash(filled(28, 0x09));

    Map<Credential, DebugEpochStateEncoder.DRepStateView> dreps = new LinkedHashMap<>();
    dreps.put(drepKey, new DebugEpochStateEncoder.DRepStateView(20L, null, 2000L, List.of()));
    dreps.put(drepScript, new DebugEpochStateEncoder.DRepStateView(10L, null, 1000L, List.of()));
    Map<Credential, DebugEpochStateEncoder.CommitteeAuth> committee = new LinkedHashMap<>();
    committee.put(coldKey, new DebugEpochStateEncoder.CommitteeAuth.Hot(hot));
    committee.put(coldScript, new DebugEpochStateEncoder.CommitteeAuth.Resigned(null));

    assertEquals(
        "83" // [3]
            + "a2" // {2 dreps, script first}
            + "8201" + "581c" + "01".repeat(28) + "840a801903e8" + "d9010280"
            + "8200" + "581c" + "00".repeat(28) + "8414801907d0" + "d9010280"
            + "a2" // {2 authorizations, script first}
            + "8201" + "581c" + "02".repeat(28) + "820180"
            + "8200" + "581c" + "04".repeat(28)
            + "8200" + "8200" + "581c" + "09".repeat(28)
            + "07", // dormant epochs
        HEX.formatHex(DebugEpochStateEncoder.encodeVState(dreps, committee, 7L)));
  }

  /** (+) a resigned member with anchor encodes {@code [1, [anchorItem]]}. */
  @Test
  void resignedWithAnchorIsWrapped() {
    byte[] anchor = HEX.parseHex("826b68747470733a2f2f612e625820" + "aa".repeat(32));
    CborWriter w = new CborWriter();
    DebugEpochStateEncoder.writeCommitteeAuthorization(
        w, new DebugEpochStateEncoder.CommitteeAuth.Resigned(anchor));
    assertEquals(
        "8201" + "81" + HEX.formatHex(anchor), HEX.formatHex(w.toByteArray()));
  }

  // ---- SnapShots ----

  /**
   * (+) {@code SnapShot = [ActiveStake, StakePoolsSnapShot]}: the stake entry is {@code [stake,
   * poolId]}, the pool entry the 11-field record with the ratio as tag 30 and the BLS slot as
   * {@code SNothing} ({@code 80}).
   */
  @Test
  void snapShotIsTwoFieldsWithElevenFieldPools() {
    Credential staker = Credential.keyHash(filled(28, 0x00));
    byte[] pool = filled(28, 0x22);
    Map<Credential, DebugEpochStateEncoder.StakeWithDelegationView> active =
        Map.of(staker, new DebugEpochStateEncoder.StakeWithDelegationView(100L, pool));
    Map<byte[], DebugEpochStateEncoder.StakePoolSnapShotView> pools =
        Map.of(
            pool,
            new DebugEpochStateEncoder.StakePoolSnapShotView(
                5000L,
                1L,
                3L,
                List.of(filled(28, 0x33)),
                500L,
                filled(32, 0x11),
                null, // no BLS key: SNothing
                1000L,
                340_000_000L,
                1L,
                50L,
                2L,
                Credential.keyHash(pool),
                List.of(),
                null,
                null));

    assertEquals(
        "82" // [2]
            + "a1" // {1 active entry}
            + "8200" + "581c" + "00".repeat(28)
            + "82" + "1864" + "581c" + "22".repeat(28)
            + "a1" // {1 pool snapshot}
            + "581c" + "22".repeat(28)
            + "8b" // [11]
            + "191388" // 5000
            + "d81e820103" // 1/3
            + "d90102" + "81581c" + "33".repeat(28)
            + "1901f4" // 500
            + "5820" + "11".repeat(32)
            + "80" // no BLS key
            + "1903e8" // 1000
            + "1a1443fd00" // 340000000
            + "d81e82011832" // 1/50
            + "02" // 2 delegators
            + "8200" + "581c" + "22".repeat(28),
        HEX.formatHex(
            DebugEpochStateEncoder.encodeSnapShot(active, pools)));
  }

  /**
   * (+) the ledger-core 1.17 {@code SnapShot} served to cardano-cli 10.11: the 3-list {@code
   * [stake, delegations, poolParams]}. Stake values are bare coins (not the Dijkstra {@code
   * [stake, poolId]} pair — that pair breaks the 10.11 decode with {@code expected word}),
   * delegations ride whole, and pool rows are the flat 9-field {@code StakePoolParams}. Shapes
   * hand-derived from {@code State/SnapShots.hs} + {@code State/StakePool.hs} at ledger-core
   * 1.17 (Oct-2025): {@code encCBOR SnapShot} is {@code encodeListLen 3}, {@code Stake} values
   * are {@code CompactForm Coin} (a bare word), pool rows derive {@code EncCBOR via CBORGroup}
   * ({@code id, vrf, pledge, cost, margin, account, owners, relays, metadata}).
   */
  @Test
  void snapShotConwayIsThreeFieldsWithCoinStakeAndNineFieldPools() {
    Credential staker = Credential.keyHash(filled(28, 0x00));
    byte[] pool = filled(28, 0x22);
    Map<Credential, DebugEpochStateEncoder.StakeWithDelegationView> active =
        Map.of(staker, new DebugEpochStateEncoder.StakeWithDelegationView(100L, pool));
    Map<Credential, byte[]> delegations = Map.of(staker, pool);
    Map<byte[], DebugEpochStateEncoder.StakePoolSnapShotView> pools =
        Map.of(
            pool,
            new DebugEpochStateEncoder.StakePoolSnapShotView(
                5000L,
                1L,
                3L,
                List.of(filled(28, 0x33)),
                500L,
                filled(32, 0x11),
                null, // BLS slot absent on the 1.17 row
                1000L,
                340_000_000L,
                1L,
                50L,
                2L,
                Credential.keyHash(pool),
                List.of(Credential.keyHash(filled(28, 0x33))),
                HEX.parseHex("80"), // no relays
                null)); // no metadata

    assertEquals(
        "83" // [3]
            + "a1" // {1 stake entry}
            + "8200" + "581c" + "00".repeat(28)
            + "1864" // the bare 100-coin stake
            + "a1" // {1 delegation}
            + "8200" + "581c" + "00".repeat(28)
            + "581c" + "22".repeat(28)
            + "a1" // {1 pool snapshot}
            + "581c" + "22".repeat(28)
            + "89" // [9]
            + "581c" + "22".repeat(28)
            + "5820" + "11".repeat(32)
            + "1903e8" // 1000
            + "1a1443fd00" // 340000000
            + "d81e82011832" // 1/50
            + "581d" + "e0" + "22".repeat(28)
            + "d90102" + "81" + "581c" + "33".repeat(28)
            + "80" // relays
            + "f6", // no metadata
        HEX.formatHex(
            DebugEpochStateEncoder.encodeSnapShotConway(active, delegations, pools, 0)));
  }

  /** (+) {@code SnapShots = [mark, set, go, fee]}: the mark pool distr is not serialised. */
  @Test
  void snapShotsIsFourFields() {
    byte[] empty = HEX.parseHex("82a0a0");
    assertEquals(
        "84" + "82a0a0" + "82a0a0" + "82a0a0" + "182c",
        HEX.formatHex(DebugEpochStateEncoder.encodeSnapShots(empty, empty, empty, 44L)));
  }

  /** (-) a zero active stake refuses: upstream holds {@code NonZero} stake per entry. */
  @Test
  void zeroActiveStakeRefuses() {
    try {
      DebugEpochStateEncoder.encodeSnapShot(
          Map.of(
              Credential.keyHash(filled(28, 0x00)),
              new DebugEpochStateEncoder.StakeWithDelegationView(0L, filled(28, 0x22))),
          Map.of());
      throw new AssertionError("expected refusal of a zero active stake");
    } catch (IllegalArgumentException expected) {
      // Fail-closed: a zero entry would be fabricated.
    }
  }

  // ---- GovState: EnactState ----

  /**
   * (+) {@code Committee = [members, threshold]}: seated cold credentials to expiry epochs,
   * script-first, threshold as tag 30.
   */
  @Test
  void committeeIsMembersPlusThreshold() {
    Map<Credential, Long> members = new LinkedHashMap<>();
    members.put(Credential.keyHash(filled(28, 0x00)), 200L);
    members.put(Credential.scriptHash(filled(28, 0x01)), 100L);

    CborWriter w = new CborWriter();
    DebugEpochStateEncoder.writeCommittee(
        w, new DebugEpochStateEncoder.CommitteeStateView(members, 2L, 3L));
    assertEquals(
        "81" // StrictMaybe Just
            + "82" // [2]
            + "a2" // {2 members, script first}
            + "8201" + "581c" + "01".repeat(28) + "1864" // script cold, expiry 100
            + "8200" + "581c" + "00".repeat(28) + "18c8" // key cold, expiry 200
            + "d81e820203", // 2/3
        HEX.formatHex(w.toByteArray()));
  }

  /** (+) no committee encodes as {@code SNothing} ({@code 80}). */
  @Test
  void noCommitteeIsEmptyList() {
    CborWriter w = new CborWriter();
    DebugEpochStateEncoder.writeCommittee(w, null);
    assertEquals("80", HEX.formatHex(w.toByteArray()));
  }

  /**
   * (+) {@code Constitution = [anchor, guardrails]}: the anchor rides verbatim, no guardrails is
   * {@code f6} ({@code encodeNullStrictMaybe}) — the opposite null family from the committee
   * slot. Present guardrails ride as bare bytes.
   */
  @Test
  void constitutionGuardrailsUseNullEncoding() {
    CborWriter absent = new CborWriter();
    DebugEpochStateEncoder.writeConstitution(
        absent, new DebugEpochStateEncoder.ConstitutionView(METADATA, null));
    assertEquals(
        "82" + HEX.formatHex(METADATA) + "f6", HEX.formatHex(absent.toByteArray()));

    CborWriter present = new CborWriter();
    DebugEpochStateEncoder.writeConstitution(
        present, new DebugEpochStateEncoder.ConstitutionView(METADATA, filled(28, 0x05)));
    assertEquals(
        "82" + HEX.formatHex(METADATA) + "581c" + "05".repeat(28),
        HEX.formatHex(present.toByteArray()));
  }

  /**
   * (+) the {@code GovRelation} wire order is {@code [pparams, hardFork, committee,
   * constitution]} even though bean's record lists committee first. Each slot is {@code 80} or
   * {@code 81} + the id item.
   */
  @Test
  void govRelationWireOrderDiffersFromBeanOrder() {
    DebugEpochStateEncoder.GovActionIdView pparams =
        new DebugEpochStateEncoder.GovActionIdView(filled(32, 0x11), 0L);
    DebugEpochStateEncoder.GovActionIdView committee =
        new DebugEpochStateEncoder.GovActionIdView(filled(32, 0x22), 1L);
    CborWriter w = new CborWriter();
    DebugEpochStateEncoder.writeGovRelation(
        w,
        new DebugEpochStateEncoder.GovRelationView(
            Optional.of(pparams), Optional.empty(), Optional.of(committee), Optional.empty()));
    assertEquals(
        "84" // [4]
            + "81" + "825820" + "11".repeat(32) + "00" // pparams first
            + "80" // no hard fork
            + "81" + "825820" + "22".repeat(32) + "01" // then committee
            + "80", // no constitution
        HEX.formatHex(w.toByteArray()));
  }

  /**
   * (+) {@code EnactState} is the 7-field record: {@code 80} committee, verbatim constitution,
   * verbatim pparams blobs, treasury, empty withdrawals, root relation.
   */
  @Test
  void enactStateIsSevenFields() {
    byte[] emptyMap = HEX.parseHex("a0");
    byte[] encoded =
        DebugEpochStateEncoder.encodeEnactState(
            null,
            new DebugEpochStateEncoder.ConstitutionView(METADATA, null),
            emptyMap,
            emptyMap,
            1000L,
            Map.of(),
            new DebugEpochStateEncoder.GovRelationView(
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()));
    assertEquals(
        "87" // [7]
            + "80" // no committee
            + "82" + HEX.formatHex(METADATA) + "f6" // constitution, no guardrails
            + "a0" + "a0" // cur + prev pparams blobs
            + "1903e8" // treasury 1000
            + "a0" // no withdrawals
            + "8480808080", // root relation
        HEX.formatHex(encoded));
  }

  /**
   * (+) the encoder's script-first order agrees with {@code Credential#LEDGER_ORDER} (the order
   * the GetProposals path sorts by). Catches the two orders diverging.
   */
  @Test
  void scriptFirstAgreesWithLedgerOrder() {
    List<Credential> sample =
        List.of(
            Credential.keyHash(filled(28, 0xff)),
            Credential.scriptHash(filled(28, 0x00)),
            Credential.keyHash(filled(28, 0x00)),
            Credential.scriptHash(filled(28, 0xff)));
    List<Credential> byScriptFirst = new java.util.ArrayList<>(sample);
    byScriptFirst.sort(DebugEpochStateEncoder.SCRIPT_FIRST);
    List<Credential> byLedgerOrder = new java.util.ArrayList<>(sample);
    byLedgerOrder.sort(Credential.LEDGER_ORDER);
    assertEquals(byLedgerOrder, byScriptFirst);
  }

  // ---- NonMyopic ----

  /**
   * (+) {@code NonMyopic = [likelihoods, rewardPot]}: one pool with two log-weights as {@code
   * 0xFA} float32 (0.5 and -1.25), pool ids unsigned-ascending.
   */
  @Test
  void nonMyopicIsLikelihoodsPlusRewardPot() {
    Map<byte[], List<Float>> likelihoods = new LinkedHashMap<>();
    likelihoods.put(filled(28, 0x22), List.of(0.5f, -1.25f));
    likelihoods.put(filled(28, 0x11), List.of());

    assertEquals(
        "82" // [2]
            + "a2" // {2 pools, unsigned-ascending}
            + "581c" + "11".repeat(28) + "80" // empty history
            + "581c" + "22".repeat(28) + "82" + "fa3f000000" + "fabfa00000"
            + "1a000f4240", // 1000000
        HEX.formatHex(
            DebugEpochStateEncoder.encodeNonMyopic(likelihoods, 1_000_000L)));
  }

  /** (+) an empty NonMyopic is the genesis shape: no likelihoods and a zero pot. */
  @Test
  void emptyNonMyopicIsGenesisShape() {
    assertEquals(
        "82a000",
        HEX.formatHex(DebugEpochStateEncoder.encodeNonMyopic(Map.of(), 0L)));
  }

  // ---- GovState: proposals, pulser, ratify ----

  /** (+) {@code FuturePParams} is {@code [0]}, {@code [1, pp]} or {@code [2, maybe-pp]}. */
  @Test
  void futurePParamsThreeShapes() {
    CborWriter none = new CborWriter();
    DebugEpochStateEncoder.writeFuturePParams(none, new DebugEpochStateEncoder.FuturePParamsView.NoUpdate());
    assertEquals("8100", HEX.formatHex(none.toByteArray()));

    CborWriter definite = new CborWriter();
    DebugEpochStateEncoder.writeFuturePParams(
        definite, new DebugEpochStateEncoder.FuturePParamsView.Definite(HEX.parseHex("a0")));
    assertEquals("8201a0", HEX.formatHex(definite.toByteArray()));

    CborWriter potentialEmpty = new CborWriter();
    DebugEpochStateEncoder.writeFuturePParams(
        potentialEmpty, new DebugEpochStateEncoder.FuturePParamsView.Potential(null));
    assertEquals("820280", HEX.formatHex(potentialEmpty.toByteArray()));

    CborWriter potentialFull = new CborWriter();
    DebugEpochStateEncoder.writeFuturePParams(
        potentialFull,
        new DebugEpochStateEncoder.FuturePParamsView.Potential(HEX.parseHex("a0")));
    assertEquals("820281a0", HEX.formatHex(potentialFull.toByteArray()));
  }

  /**
   * (+) {@code DRep} order is key-hash, script-hash, abstain, no-confidence — credentialed
   * key-hashes first, unlike bare credentials.
   */
  @Test
  void drepOrderIsKeyFirst() {
    DelegationCerts.DRep key = new DelegationCerts.DRep.Credentialed(Credential.keyHash(filled(28, 0xff)));
    DelegationCerts.DRep script =
        new DelegationCerts.DRep.Credentialed(Credential.scriptHash(filled(28, 0x00)));
    DelegationCerts.DRep abstain = new DelegationCerts.DRep.Abstain();
    DelegationCerts.DRep noConf = new DelegationCerts.DRep.NoConfidence();
    List<DelegationCerts.DRep> sample = new java.util.ArrayList<>(List.of(abstain, noConf, script, key));
    sample.sort(DebugEpochStateEncoder.DREP_ORDER);
    assertEquals(List.of(key, script, abstain, noConf), sample);
  }

  /** (+) the pulsing snapshot keys its DRep distribution in {@code DRep} order. */
  @Test
  void pulsingSnapshotOrdersDrepKeys() {
    DelegationCerts.DRep key = new DelegationCerts.DRep.Credentialed(Credential.keyHash(filled(28, 0xff)));
    DelegationCerts.DRep abstain = new DelegationCerts.DRep.Abstain();
    Map<DelegationCerts.DRep, Long> distr = new LinkedHashMap<>();
    distr.put(abstain, 1L);
    distr.put(key, 2L);

    byte[] snap =
        DebugEpochStateEncoder.encodePulsingSnapshot(
            List.of(HEX.parseHex("4100")), distr, Map.of(), Map.of(filled(28, 0x22), 9L));
    assertEquals(
        "84" // [4]
            + "814100" // [verbatim proposal item]
            + "a2" // DRep distr, key-hash first
            + "8200" + "581c" + "ff".repeat(28) + "02"
            + "8102" + "01"
            + "a0" // no DRep states
            + "a1" + "581c" + "22".repeat(28) + "09", // pool distr
        HEX.formatHex(snap));
  }

  /** (+) expired ids sort by {@code (txId, index)} under the tag-258 set. */
  @Test
  void ratifyStateExpiresAsTaggedSet() {
    DebugEpochStateEncoder.GovActionIdView idHigh =
        new DebugEpochStateEncoder.GovActionIdView(filled(32, 0x33), 5L);
    DebugEpochStateEncoder.GovActionIdView idLow =
        new DebugEpochStateEncoder.GovActionIdView(filled(32, 0x11), 9L);

    byte[] ratify =
        DebugEpochStateEncoder.encodeRatifyState(
            HEX.parseHex("a0"), List.of(HEX.parseHex("4101")), List.of(idHigh, idLow), true);
    assertEquals(
        "84" // [4]
            + "a0" // enact state blob
            + "814101" // [enacted item]
            + "d90102" + "82" // tag-258 set of 2
            + "825820" + "11".repeat(32) + "09"
            + "825820" + "33".repeat(32) + "05"
            + "f5", // delayed
        HEX.formatHex(ratify));
  }

  /** (+) the Conway gov state assembles the 7 fields with the finished pulser pair. */
  @Test
  void govStateAssemblySevenFields() {
    DebugEpochStateEncoder.GovRelationView root =
        new DebugEpochStateEncoder.GovRelationView(
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());
    byte[] snap = DebugEpochStateEncoder.encodePulsingSnapshot(List.of(), Map.of(), Map.of(), Map.of());
    byte[] ratify =
        DebugEpochStateEncoder.encodeRatifyState(HEX.parseHex("a0"), List.of(), List.of(), false);

    byte[] gov =
        DebugEpochStateEncoder.encodeConwayGovState(
            root,
            List.of(),
            null,
            new DebugEpochStateEncoder.ConstitutionView(METADATA, null),
            HEX.parseHex("a0"),
            HEX.parseHex("a0"),
            new DebugEpochStateEncoder.FuturePParamsView.NoUpdate(),
            DebugEpochStateEncoder.encodeDRepPulsingState(snap, ratify));
    assertEquals(
        "87" // [7]
            + "82" + "8480808080" + "80" // proposals: root relation, empty seq
            + "80" // no committee
            + "82" + HEX.formatHex(METADATA) + "f6" // constitution
            + "a0a0" // cur + prev pparams
            + "8100" // no future update
            + "82" // pulser pair
            + "8480a0a0a0" // empty snapshot
            + "84a080d9010280f4", // ratify: a0, [], empty set, not delayed
        HEX.formatHex(gov));
  }

  // ---- UTxOState, LedgerState, EpochState ----

  /** (+) a TxIn packs as the 32-byte id plus the big-endian index; out-of-range refuses. */
  @Test
  void packTxInAppendsBigEndianIndex() {
    byte[] packed =
        DebugEpochStateEncoder.packTxIn(
            new DebugEpochStateEncoder.TxInView(filled(32, 0x09), 0x1234));
    assertEquals("09".repeat(32) + "1234", HEX.formatHex(packed));

    try {
      DebugEpochStateEncoder.packTxIn(
          new DebugEpochStateEncoder.TxInView(filled(32, 0x09), 0x10000));
      throw new AssertionError("expected refusal of a non-Word16 index");
    } catch (IllegalArgumentException expected) {
      // Fail-closed: a truncated index would corrupt the map key.
    }
  }

  /** (+) TxIn order is the transaction id, then the index. */
  @Test
  void txInOrderIsTxIdThenIndex() {
    DebugEpochStateEncoder.TxInView lo =
        new DebugEpochStateEncoder.TxInView(filled(32, 0x00), 5);
    DebugEpochStateEncoder.TxInView loLow =
        new DebugEpochStateEncoder.TxInView(filled(32, 0x00), 3);
    DebugEpochStateEncoder.TxInView hi =
        new DebugEpochStateEncoder.TxInView(filled(32, 0xff), 0);
    List<DebugEpochStateEncoder.TxInView> sample =
        new java.util.ArrayList<>(List.of(hi, lo, loLow));
    sample.sort(DebugEpochStateEncoder.TXIN_ORDER);
    assertEquals(List.of(loLow, lo, hi), sample);
  }

  /** (+) a one-entry UTxO state assembles the 6 fields around the MemPack entry. */
  @Test
  void utxoStateAssemblesSixFields() {
    byte[] key =
        DebugEpochStateEncoder.packTxIn(
            new DebugEpochStateEncoder.TxInView(filled(32, 0x09), 1));
    CborWriter w = new CborWriter();
    DebugEpochStateEncoder.beginUtxoState(w, 1L);
    DebugEpochStateEncoder.writeUtxoEntry(w, key, HEX.parseHex("4100"));
    DebugEpochStateEncoder.finishUtxoState(
        w, 1L, 7L, 8L, HEX.parseHex("a0"),
        Map.of(Credential.keyHash(filled(28, 0x00)), 9L), 10L);
    assertEquals(
        "86" // [6]
            + "a1" // {1 entry}
            + "5822" + "09".repeat(32) + "0001" // packed TxIn as bytes
            + "424100" // packed TxOut as bytes
            + "07" + "08" // deposited, fees
            + "a0" // gov state blob
            + "a1" + "8200" + "581c" + "00".repeat(28) + "09" // instant stake
            + "0a", // donation
        HEX.formatHex(w.toByteArray()));
  }

  /** (+) the map header follows the variable-length convention at the 23-entry boundary. */
  @Test
  void utxoMapHeaderFollowsVariableLengthConvention() {
    CborWriter definite = new CborWriter();
    DebugEpochStateEncoder.beginUtxoMap(definite, 23L);
    DebugEpochStateEncoder.finishUtxoMap(definite, 23L);
    assertEquals("b7", HEX.formatHex(definite.toByteArray()));

    CborWriter indefinite = new CborWriter();
    DebugEpochStateEncoder.beginUtxoMap(indefinite, 24L);
    DebugEpochStateEncoder.finishUtxoMap(indefinite, 24L);
    assertEquals("bfff", HEX.formatHex(indefinite.toByteArray()));
  }

  /** (+) ledger and epoch states nest the section blobs in wire order. */
  @Test
  void ledgerAndEpochAssemblyNestsBlobs() {
    byte[] ledger =
        DebugEpochStateEncoder.encodeLedgerState(
            HEX.parseHex("4100"), HEX.parseHex("4101"), HEX.parseHex("4102"),
            HEX.parseHex("4103"));
    assertEquals("82834100410141024103", HEX.formatHex(ledger));

    byte[] epoch =
        DebugEpochStateEncoder.encodeEpochState(
            HEX.parseHex("4104"), ledger, HEX.parseHex("4105"), HEX.parseHex("4106"));
    assertEquals("8441048283410041014102410341054106", HEX.formatHex(epoch));
  }

  /** (+) an empty VState is the Conway-genesis shape: two empty maps and zero dormant epochs. */
  @Test
  void emptyVStateIsTwoEmptyMaps() {
    assertEquals(
        "83a0a000",
        HEX.formatHex(DebugEpochStateEncoder.encodeVState(Map.of(), Map.of(), 0L)));
  }

  /**
   * (+) the DRep join keys on the expiry map: a missing deposit fails closed, a missing
   * delegator set means nobody delegates, a missing anchor means {@code SNothing}.
   */
  @Test
  void drepJoinKeysOnExpiriesAndFailsClosedOnDeposit() {
    Credential drep = Credential.keyHash(filled(28, 0x07));
    Map<Credential, DebugEpochStateEncoder.DRepStateView> views =
        DebugEpochStateEncoder.drepViews(
            Map.of(drep, 42L), Map.of(), Map.of(drep, 500_000_000L), k -> null);
    assertEquals(
        new DebugEpochStateEncoder.DRepStateView(42L, null, 500_000_000L, List.of()),
        views.get(drep));

    try {
      DebugEpochStateEncoder.drepViews(Map.of(drep, 42L), Map.of(), Map.of(), k -> null);
      throw new AssertionError("expected refusal without a held deposit");
    } catch (UnsupportedOperationException expected) {
      // Fail-closed: a zero deposit would be fabricated.
    }
  }
}
