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
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.era.Era;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Golden result bytes for the LocalStateQuery queries {@code cardano-cli query tip}/{@code utxo}
 * fire, pinning the dispatcher's encodings to the ouroboros-consensus wire format (and to the live
 * cardano-cli cross-check). Query envelopes: top-level {@code [1]}/{@code [2]}/{@code [3]} and
 * {@code [0, blockQuery]}; HardFork {@code [2, hfq]} QueryHardFork / {@code [0, ns]}
 * QueryIfCurrent.
 */
final class LocalStateQueryDispatcherTest {

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  private final LocalStateQueryDispatcher preview = new LocalStateQueryDispatcher(2);

  @Test
  void systemStartIsPreviewGenesisDate() {
    // GetSystemStart query [1]; result [year, dayOfYear, picos] = [2022, 298, 0] (2022-10-25 UTC).
    assertArrayEquals(hex("83 19 07 e6 19 01 2a 00"), preview.answer(hex("81 01")));
  }

  @Test
  void systemStartIsMainnetByronGenesisWithTimeOfDay() {
    // Mainnet's real Byron genesis is 2017-09-23T21:44:51Z (cardano-node
    // mainnet-byron-genesis.json startTime=1506203091) — matching SlotTime.forNetwork("mainnet"),
    // NOT midnight. [year, dayOfYear, picosOfDay] = [2017, 266, 78291 s in picoseconds]. Before the
    // fix this hand-rolled a *second*, wrong (midnight-truncated) genesis instant instead of
    // reusing SlotTime; a dropped 21h44m51s keeps `query tip` syncProgress from ever reading a
    // clean 100.00 at tip (see Regression_n2c_syncprogress_byron_prefix).
    LocalStateQueryDispatcher mainnet = new LocalStateQueryDispatcher(764_824_073L);
    assertArrayEquals(
        hex("83 19 07 e1 19 01 0a 1b 01 16 25 3f ec 1c 30 00"), mainnet.answer(hex("81 01")));
  }

  @Test
  void systemStartIsPreprodByronGenesisNotTheShelleyTransition() {
    // PreProd's real Byron genesis is 2022-06-01T00:00:00Z, matching SlotTime.forNetwork
    // ("preprod"). The old hard-coded literal used 2022-06-21T00:00:00Z instead — that is the
    // Byron→Shelley *transition* instant (absolute slot 86,400; see
    // Regression_preprod_byron_slot_offset), not genesis — 20 days / 1,728,000s too late.
    // [year, dayOfYear, picos] = [2022, 152, 0] (2022-06-01 UTC, midnight exactly).
    LocalStateQueryDispatcher preprod = new LocalStateQueryDispatcher(1L);
    assertArrayEquals(hex("83 19 07 e6 18 98 00"), preprod.answer(hex("81 01")));
  }

  @Test
  void systemStartUsesTheGenesisInstantWhenTheMagicTableDoesNotKnowTheNetwork() {
    // magic 164 (the Leios "musashi" testnet) is absent from SlotTime's magic table, so
    // EpochSchedule.networkName falls back to "preview" and this reply used to carry preview's
    // 2022-10-25 -- four years adrift from the instant the REST of the node runs on. The node's
    // own slot clock never used that table: FullNodeMain.networkSystemStart(164) is empty and
    // falls through to the loaded shelley-genesis. So N2C alone disagreed with the node, and a
    // cardano-cli computing syncProgress or slot->time against this reply got nonsense.
    //
    // The fix threads the SAME genesis-derived instant in. A literal would not do: musashi respins
    // roughly every two weeks (SlotTime's own "leios" constant is already 37 days stale), so only
    // the loaded genesis stays correct across a respin.
    // [year, dayOfYear, picosOfDay] = [2026, 219, 0] for 2026-08-07T00:00:00Z.
    LocalStateQueryDispatcher leios =
        new LocalStateQueryDispatcher(
            164L,
            NodeQueryState.GENESIS,
            () -> Era.CONWAY,
            java.time.Instant.parse("2026-08-07T00:00:00Z").toEpochMilli());
    assertArrayEquals(hex("83 19 07 ea 18 db 00"), leios.answer(hex("81 01")));
  }

  @Test
  void systemStartFallsBackToTheMagicTableWhenNoGenesisInstantIsGiven() {
    // Behaviour-preservation pin: every existing construction path (no explicit instant) must keep
    // answering exactly as before, so this change cannot move preview/preprod/mainnet.
    assertArrayEquals(hex("83 19 07 e6 19 01 2a 00"), preview.answer(hex("81 01")));
  }

  @Test
  void chainPointAndBlockNoAreOrigin() {
    assertArrayEquals(hex("80"), preview.answer(hex("81 03"))); // GetChainPoint = GenesisPoint []
    assertArrayEquals(hex("81 00"), preview.answer(hex("81 02"))); // GetChainBlockNo = Origin [0]
  }

  @Test
  void servesRealChainTipFromState() {
    // A node-query-state at a real tip (slot 100, hash 0xaabb, blockNo 5).
    byte[] hash = {(byte) 0xaa, (byte) 0xbb};
    NodeQueryState atTip =
        new NodeQueryState() {
          @Override
          public Optional<Tip> tip() {
            return Optional.of(new Tip(Point.at(100, hash), 5));
          }
        };
    LocalStateQueryDispatcher synced = new LocalStateQueryDispatcher(2, atTip);
    // GetChainPoint = BlockPoint [slot, hash]; GetChainBlockNo = At [1, blockNo].
    assertArrayEquals(hex("82 18 64 42 aa bb"), synced.answer(hex("81 03")));
    assertArrayEquals(hex("82 01 05"), synced.answer(hex("81 02")));
  }

  @Test
  void currentEraIsConwayBare() {
    // BlockQuery [0,…] → QueryHardFork [2,…] → GetCurrentEra [1] ⇒ bare era index 6.
    assertArrayEquals(hex("06"), preview.answer(hex("82 00 82 02 81 01")));
  }

  @Test
  void currentEraFollowsTheTipEraDijkstra() {
    // After the Conway→Dijkstra hard fork the tip era is Dijkstra: GetCurrentEra must return its
    // telescope index (7), so a Dijkstra-aware cardano-cli builds a Dijkstra-era tx. A Conway-era
    // tx submitted to a Dijkstra ledger is rejected as an era mismatch.
    LocalStateQueryDispatcher dijkstra =
        new LocalStateQueryDispatcher(2, NodeQueryState.GENESIS, () -> Era.DIJKSTRA);
    assertArrayEquals(hex("07"), dijkstra.answer(hex("82 00 82 02 81 01")));
  }

  @Test
  void servesDijkstraEraQueryIfCurrentPParams() {
    // Once GetCurrentEra says Dijkstra, the cli issues its protocol-params/utxo queries tagged with
    // era 7 (QueryIfCurrent). The dispatcher must serve those (same inner Shelley query), not
    // reject
    // them as "only Conway-era queries are served".
    NodeQueryState withPparams =
        new NodeQueryState() {
          @Override
          public byte[] protocolParametersCbor() {
            return hex("a0"); // a sentinel pparams blob (empty map) — we assert the envelope
          }
        };
    LocalStateQueryDispatcher dijkstra =
        new LocalStateQueryDispatcher(2, withPparams, () -> Era.DIJKSTRA);
    // BlockQuery[0] → QueryIfCurrent[0] → NS[era=7, [3] GetCurrentPParams] ⇒ success [1, pparams].
    assertArrayEquals(hex("81 a0"), dijkstra.answer(hex("82 00 82 00 82 07 81 03")));
  }

  @Test
  void interpreterIsAOneEraSummary() {
    // BlockQuery → QueryHardFork → GetInterpreter [0]; a one-era open-ended Summary.
    byte[] summary = preview.answer(hex("82 00 82 02 81 00"));
    // Summary(1 era) → EraSummary[start, end, params]; spot-check the structure prefix.
    assertArrayEquals(hex("81 83 83 00 00 00 f6"), java.util.Arrays.copyOf(summary, 7));
  }

  @Test
  void interpreterIsATwoEraSummaryWithByronPrefixForPreprod() {
    // PreProd (magic 1) has a Byron prefix, so the era history is two eras: Byron (21600-slot
    // epochs, slots 0..86400, epochs 0..4) then the Shelley-onward era (432000-slot epochs) from
    // the
    // boundary, open-ended. cardano-cli maps a (post-86400) tip slot into the Shelley era:
    // epoch = 4 + (slot − 86400) / 432000 — e.g. PreProd slot 125082980 → epoch 293 (not
    // 86400-based
    // 1448, the Preview hardcode bug). Decode + assert the bounds + epoch sizes that fix the
    // mapping.
    LocalStateQueryDispatcher preprod = new LocalStateQueryDispatcher(1);
    CborReader r = new CborReader(MemorySegment.ofArray(preprod.answer(hex("82 00 82 02 81 00"))));
    assertEquals(2, r.readArrayHeader(), "Summary has two eras (Byron + Shelley-onward)");

    // era 0 — Byron: start [t=0, slot=0, epoch=0]; end Bound at the Shelley boundary; epochSize
    // 21600.
    r.readArrayHeader(); // EraSummary [start, end, params]
    assertBound(r, 0, 0); // start: slot 0, epoch 0
    long[] byronEnd = readBoundOrNull(r); // EraEnd Bound
    assertEquals(86_400, byronEnd[1], "Byron→Shelley boundary slot");
    assertEquals(4, byronEnd[2], "Byron→Shelley boundary epoch");
    assertEquals(21_600, readEpochSize(r), "Byron epoch size");

    // era 1 — Shelley-onward: start at the boundary [_, 86400, 4]; open-ended; epochSize 432000.
    r.readArrayHeader();
    assertBound(r, 86_400, 4); // start: slot 86400, epoch 4
    assertNull(readBoundOrNull(r), "Shelley era is open-ended");
    assertEquals(432_000, readEpochSize(r), "Shelley-onward epoch size — fixes the slot→epoch map");
  }

  /** Read a Bound [time, slot, epoch] and assert its slot + epoch. */
  private static void assertBound(CborReader r, long slot, long epoch) {
    long[] b = readBoundOrNull(r);
    assertEquals(slot, b[1]);
    assertEquals(epoch, b[2]);
  }

  /** Read an {@code EraEnd}: {@code null} → unbounded, else a Bound {@code [time, slot, epoch]}. */
  private static long[] readBoundOrNull(CborReader r) {
    if (r.peekMajorType() == 7) {
      r.readNull();
      return null;
    }
    r.readArrayHeader();
    return new long[] {r.readUInt(), r.readUInt(), r.readUInt()};
  }

  /**
   * Read an {@code EraParams [epochSize, slotLength, safeZone, genesisWindow]}, return epochSize.
   */
  private static long readEpochSize(CborReader r) {
    r.readArrayHeader();
    long epochSize = r.readUInt();
    r.readUInt(); // slotLength
    r.skipValue(); // safeZone
    r.readUInt(); // genesisWindow
    return epochSize;
  }

  @Test
  void protocolParametersMatchLedgerReference() {
    // GetCurrentPParams: BlockQuery[0] → QueryIfCurrent[0] → encodeNS era 6 → Shelley [1,3].
    // Result = current-era envelope [1, <31-field Conway PParams>]. The exact bytes are verified
    // against a live cardano-cli 10.15.1 `query protocol-parameters` (it decoded + printed every
    // field) — the DEPLOYED Conway pparams has 31 fields: poolVotingThresholds = 5 (incl.
    // ppSecurityGroup) and a trailing minFeeRefScriptCostPerByte (a NonNegativeInterval, here
    // 15/1).
    // (The current cardano-ledger HEAD's ConwayPParams is a newer, divergent 30-field layout.)
    String pparams =
        "981f182c1a00025ef51a0001600019400019044c1a001e84801a1dcd6500121901f4"
            + "d81e82030ad81e82031903e8d81e820105820a001a0a21fe801910d6a0"
            + "82d81e82190241192710d81e821902d11a00989680"
            + "821a00d59f801b00000002540be400821a03b20b801b00000004a817c80019138818960385"
            + "d81e8218331864d81e8218331864d81e8218331864d81e8218331864d81e8218331864"
            + "8ad81e8218331864d81e8218331864d81e8218331864d81e8218331864d81e8218331864"
            + "d81e8218331864d81e8218331864d81e8218331864d81e8218331864d81e8218331864"
            + "001892061b000000174876e8001a1dcd650014d81e820f01";
    assertArrayEquals(hex("81" + pparams), preview.answer(hex("82 00 82 00 82 06 81 03")));
  }

  @Test
  void utxoByAddressIsEmptyWrappedInCurrentEraEnvelope() {
    // BlockQuery [0] → QueryIfCurrent [0] → encodeNS era 6 → GetUTxOByAddress [2,6,addrs(empty)].
    // Result = current-era envelope [1, <empty UTxO map>] = 81 a0.
    assertArrayEquals(hex("81 a0"), preview.answer(hex("82 00 82 00 82 06 82 06 80")));
  }

  @Test
  void delegationsAndRewardsAreEmptyForUnregisteredCreds() {
    // … era 6 → GetFilteredDelegationsAndRewardAccounts [2,10,creds(empty)]. With no delegation
    // state the result is [delegations, rewardAccounts] = [{}, {}], wrapped → 81 82 a0 a0. This is
    // what `transaction build` needs to learn the stake credentials are unregistered (size
    // deposit).
    assertArrayEquals(hex("81 82 a0 a0"), preview.answer(hex("82 00 82 00 82 06 82 0a 80")));
  }

  // ----- I1: GetStakePools (tag 16) -----

  /** A 28-byte hash whose bytes are all {@code b}. */
  private static byte[] h28(int b) {
    byte[] out = new byte[28];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  @Test
  void stakePoolsEmptyForUnsyncedNode() {
    // BlockQuery[0] → QueryIfCurrent[0] → encodeNS era 6 → GetStakePools [1,16] (no arg).
    // Unsynced state (GENESIS) → empty set. encodeSet emits the 258 tag + a definite empty array,
    // so
    // the reply is [258([])] = 81 d90102 80 (NOT a bare empty array).
    assertArrayEquals(hex("81 d90102 80"), preview.answer(hex("82 00 82 00 82 06 81 10")));
  }

  @Test
  void stakePoolsReturnsRegisteredPoolSet() {
    // A query-state that reports two registered pools; the dispatcher must wrap the sorted set in
    // the current-era envelope. encodeSet = 258 tag + a sorted definite-length array.
    java.util.Set<byte[]> pools = new java.util.LinkedHashSet<>();
    pools.add(h28(0x02));
    pools.add(h28(0x01));
    byte[] encodedSet = StakingQueryCodec.encodePoolKeyHashSet(pools);
    NodeQueryState synced =
        new NodeQueryState() {
          @Override
          public byte[] stakePoolsCbor() {
            return encodedSet;
          }
        };
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2, synced);
    String b1 = "581c" + "01".repeat(28);
    String b2 = "581c" + "02".repeat(28);
    // [1, 258([b1, b2])] = 81 d90102 82 …
    assertArrayEquals(hex("81 d90102 82" + b1 + b2), d.answer(hex("82 00 82 00 82 06 81 10")));
  }

  // ----- #99: the Dijkstra (7) envelope carries the Conway query surface -----

  @Test
  void stakePoolsServedUnderDijkstraEraEnvelope() {
    // Dijkstra reuses the Conway query surface; the only wire difference is the era index.
    // BlockQuery[0] → QueryIfCurrent[0] → encodeNS era 7 → GetStakePools [1,16] (no arg). The
    // unsynced node has no pools ⇒ the 258-tagged EMPTY set [1, 258([])] (matches
    // stakePoolsEmptyForUnsyncedNode — GetStakePools returns a Set, CBOR tag 258).
    // HC4b (OWNER 2026-11-16): the era-7 envelope is served on a Dijkstra ledger. On a Conway
    // ledger (this dispatcher's default era) it now gets upstream's era mismatch
    // [[7, "Dijkstra"], [6, "Conway"]] unless -Dcardano.bean.n2c.strictEraMatch=false; before
    // HC4b that cross-serve was the default, which is what this test asserted.
    byte[] era7StakePools = hex("82 00 82 00 82 07 81 10");
    LocalStateQueryDispatcher dijkstra =
        new LocalStateQueryDispatcher(2, NodeQueryState.GENESIS, () -> Era.DIJKSTRA);
    assertArrayEquals(hex("81 d90102 80"), dijkstra.answer(era7StakePools));
    assertArrayEquals(
        hex("82 82 07 68 44696a6b73747261 82 06 66 436f6e776179"), preview.answer(era7StakePools));
    LocalStateQueryDispatcher.strictEraMatch(false);
    try {
      assertArrayEquals(hex("81 d90102 80"), preview.answer(era7StakePools));
    } finally {
      LocalStateQueryDispatcher.strictEraMatch(true);
    }
  }

  @Test
  void stakePoolsStillServedUnderConwayEraEnvelope() {
    // Regression guard: accepting era 7 must not drop the era-6 path. era 6 → GetStakePools ⇒ the
    // same 258-tagged empty set as the Dijkstra envelope + stakePoolsEmptyForUnsyncedNode.
    assertArrayEquals(hex("81 d90102 80"), preview.answer(hex("82 00 82 00 82 06 81 10")));
  }

  @Test
  void outOfRangeEraIsRefused() {
    // An era index outside {Conway 6, Dijkstra 7} (here Babbage 5) on a Conway ledger is never
    // answered from Conway state. HC4: it is refused in band with the upstream era-mismatch reply
    // [[5, "Babbage"], [6, "Conway"]] (encodeEitherMismatch), not by ending the connection.
    // era 5 → GetStakePools [1,16].
    assertArrayEquals(
        hex("82 82 05 67 42616262616765 82 06 66 436f6e776179"),
        preview.answer(hex("82 00 82 00 82 05 81 10")));
  }

  // ----- I2: Delegations+Rewards (tag 10, real) + StakeDelegDeposits (tag 22) -----

  @Test
  void delegationsAndRewardsReturnsRealMapsForRegisteredCred() {
    // keyHash(0xaa) delegates to pool h28(0x07) with reward balance 1_000_000.
    java.util.Map<com.zw3rk.bean.ledger.conway.Credential, byte[]> dels =
        new java.util.LinkedHashMap<>();
    dels.put(com.zw3rk.bean.ledger.conway.Credential.keyHash(h28(0xaa)), h28(0x07));
    java.util.Map<com.zw3rk.bean.ledger.conway.Credential, Long> rews =
        new java.util.LinkedHashMap<>();
    rews.put(com.zw3rk.bean.ledger.conway.Credential.keyHash(h28(0xaa)), 1_000_000L);
    byte[] dr = StakingQueryCodec.encodeDelegationsAndRewards(dels, rews);
    NodeQueryState synced =
        new NodeQueryState() {
          @Override
          public byte[] delegationsAndRewardsCbor(byte[] arg) {
            return dr;
          }
        };
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2, synced);
    String credAa = "82 00 581c" + "aa".repeat(28);
    String poolHash = "581c" + "07".repeat(28);
    String coin = "1a000f4240";
    // [1, [ {credAa: poolHash}, {credAa: 1_000_000} ]]
    assertArrayEquals(
        hex("81 82 a1" + credAa + poolHash + " a1" + credAa + coin),
        d.answer(hex("82 00 82 00 82 06 82 0a 80")));
  }

  @Test
  void stakeDelegDepositsEmptyForUnsyncedNode() {
    // era 6 → GetStakeDelegDeposits [2,22,creds]. Unsynced → empty map, wrapped → 81 a0.
    assertArrayEquals(hex("81 a0"), preview.answer(hex("82 00 82 00 82 06 82 16 80")));
  }

  @Test
  void stakeDelegDepositsReturnsDepositPerRegisteredCred() {
    // keyHash(0xaa) registered → deposit 2_000_000; the dispatcher wraps the map in the envelope.
    java.util.Map<com.zw3rk.bean.ledger.conway.Credential, Long> deposits =
        new java.util.LinkedHashMap<>();
    deposits.put(com.zw3rk.bean.ledger.conway.Credential.keyHash(h28(0xaa)), 2_000_000L);
    byte[] enc = StakingQueryCodec.encodeDeposits(deposits);
    NodeQueryState synced =
        new NodeQueryState() {
          @Override
          public byte[] stakeDelegDepositsCbor(byte[] arg) {
            return enc;
          }
        };
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2, synced);
    String credAa = "82 00 581c" + "aa".repeat(28);
    String dep = "1a001e8480"; // 2_000_000
    assertArrayEquals(hex("81 a1" + credAa + dep), d.answer(hex("82 00 82 00 82 06 82 16 80")));
  }

  // ----- I3: GetStakePoolParams (tag 17) + GetPoolState (tag 19, GetCBOR) -----

  @Test
  void stakePoolParamsEmptyForUnsyncedNode() {
    // era 6 → GetStakePoolParams [17, poolIds(empty)]. Unsynced → empty map, wrapped → 81 a0.
    assertArrayEquals(hex("81 a0"), preview.answer(hex("82 00 82 00 82 06 82 11 80")));
  }

  @Test
  void stakePoolParamsReturnsTheStateMap() {
    // The dispatcher wraps the state's pool-params map verbatim in the current-era envelope.
    byte[] mapCbor = hex("a1 581c" + "07".repeat(28) + "00"); // {pool 0x07: 0} — opaque to the test
    NodeQueryState synced =
        new NodeQueryState() {
          @Override
          public byte[] poolParamsCbor(byte[] arg) {
            return mapCbor;
          }
        };
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2, synced);
    assertArrayEquals(
        hex("81 a1 581c" + "07".repeat(28) + "00"), d.answer(hex("82 00 82 00 82 06 82 11 80")));
  }

  @Test
  void poolStateEmptyForUnsyncedNodeIsWrappedFourEmptyMaps() {
    // GetCBOR [9, [19, null]] → tag 19 GetPoolState; unsynced → #6.24(bstr .cbor [{},{},{},{}]),
    // the same Serialised framing as a populated reply (ZD19). Outer envelope [1, <tag 24>];
    // the bytestring (0x45 = bstr len 5) holds 84 a0 a0 a0 a0.
    byte[] out = preview.answer(hex("82 00 82 00 82 06 82 09 82 13 f6"));
    assertArrayEquals(hex("81 d8 18 45 84 a0 a0 a0 a0"), out);
  }

  @Test
  void poolStateReturnsTheStateBytesWrapped() {
    // The state already returns the GetCBOR-wrapped bytestring; the dispatcher just envelopes it.
    byte[] wrapped = hex("43 83 00 00"); // bstr(3) holding [0,0] — opaque
    NodeQueryState synced =
        new NodeQueryState() {
          @Override
          public byte[] poolStateCbor(byte[] arg) {
            return wrapped;
          }
        };
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2, synced);
    assertArrayEquals(hex("81 43 83 00 00"), d.answer(hex("82 00 82 00 82 06 82 09 82 13 f6")));
  }

  // ----- I4: GetStakeSnapshots (tag 20, GetCBOR) + GetStakeDistribution2 (tag 37) -----

  @Test
  void stakeSnapshotsEmptyForUnsyncedNodeIsWrappedEmpty() {
    // GetCBOR [9, [20, null]] → tag 20 GetStakeSnapshots; unsynced → bstr .cbor [{},0,0,0].
    byte[] out = preview.answer(hex("82 00 82 00 82 06 82 09 82 14 f6"));
    // #6.24(bstr(5)) = d8 18 45 holding 84 a0 00 00 00 (ZD19: same framing as a populated reply).
    assertArrayEquals(hex("81 d8 18 45 84 a0 00 00 00"), out);
  }

  @Test
  void stakeDistributionEmptyForUnsyncedNode() {
    // era 6 → GetStakeDistribution2 [37]; unsynced → PoolDistr [{}, 1] (NonZero) → 81 82 a0 01.
    assertArrayEquals(hex("81 82 a0 01"), preview.answer(hex("82 00 82 00 82 06 81 18 25")));
  }

  @Test
  void stakeDistributionReturnsTheStateBytes() {
    byte[] distr = hex("82 a0 1903e8"); // [{}, 1000] — opaque
    NodeQueryState synced =
        new NodeQueryState() {
          @Override
          public byte[] stakeDistributionCbor() {
            return distr;
          }
        };
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2, synced);
    assertArrayEquals(hex("81 82 a0 1903e8"), d.answer(hex("82 00 82 00 82 06 81 18 25")));
  }

  // ----- I5: GetFilteredVoteDelegatees (tag 28) + GetProposals (tag 31) -----

  @Test
  void voteDelegateesEmptyForUnsyncedNode() {
    // era 6 → GetFilteredVoteDelegatees [2, 28, creds(empty)]; tag 28 = 0x18 0x1c. Unsynced (and
    // bean's query source, which does not track per-cred vote delegation) → empty map, wrapped → 81
    // a0. This is the 3rd of the 4 queries `query stake-address-info` fires.
    assertArrayEquals(hex("81 a0"), preview.answer(hex("82 00 82 00 82 06 82 18 1c 80")));
  }

  @Test
  void voteDelegateesReturnsTheStateMap() {
    // A query-state that reports a vote-delegatees map; the dispatcher wraps it in the era
    // envelope.
    byte[] mapCbor = hex("a1 82 00 581c" + "aa".repeat(28) + "81 02"); // {keyCred(aa): abstain}
    NodeQueryState synced =
        new NodeQueryState() {
          @Override
          public byte[] voteDelegateesCbor(byte[] arg) {
            return mapCbor;
          }
        };
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2, synced);
    assertArrayEquals(
        hex("81 a1 82 00 581c" + "aa".repeat(28) + "81 02"),
        d.answer(hex("82 00 82 00 82 06 82 18 1c 80")));
  }

  @Test
  void proposalsEmptyForUnsyncedNode() {
    // era 6 → GetProposals [2, 31, gids(empty)]; tag 31 = 0x18 0x1f. bean does not expose the full
    // GovActionState, so the result is the empty Seq [] (a definite-length zero array), wrapped →
    // 81
    // 80. This is the 4th query `query stake-address-info` fires; the empty reply lets it complete.
    assertArrayEquals(hex("81 80"), preview.answer(hex("82 00 82 00 82 06 82 18 1f 80")));
  }

  @Test
  void proposalsReturnsTheStateSeq() {
    // A query-state that reports a non-empty proposals Seq (opaque); the dispatcher just envelopes
    // it.
    byte[] seqCbor = hex("81 00"); // [0] — opaque one-element seq
    NodeQueryState synced =
        new NodeQueryState() {
          @Override
          public byte[] proposalsCbor(byte[] arg) {
            return seqCbor;
          }
        };
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2, synced);
    assertArrayEquals(hex("81 81 00"), d.answer(hex("82 00 82 00 82 06 82 18 1f 80")));
  }

  // ----- DebugEpochState (tag 8, GetCBOR): `query leadership-schedule --next`'s epoch-state
  // read. Fail-closed: the splice serves bound state and refuses — naming the first missing
  // input — instead of fabricating a partial epoch state.

  @Test
  void debugEpochStateRefusesWithoutLiveAssembly() {
    // GetCBOR [9, [8]] (DebugEpochState, arity 1, no arg).
    DebugEpochStateSplice.Unservable failure =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> preview.answer(hex("82 00 82 00 82 06 82 09 81 08")));
    assertTrue(
        failure.getMessage().contains("DebugEpochState not servable: "),
        "names the missing input, was: " + failure.getMessage());
  }

  // ----- kes-period-info fix: GetEpochNo (tag 1), GetUTxOWhole (tag 7), GetGenesisConfig (tag 11),
  // GetCBOR(DebugChainDepState) (tag 9→13) — the queries `query kes-period-info` /
  // `query leadership-schedule` need that a previous unsupported-query fallback (MsgFailure, wire-
  // invalid mid-session — see LocalStateQueryServer's class javadoc) was masking as "supported".

  @Test
  void epochNoIsZeroAtGenesis() {
    // era 6 → GetEpochNo [1,1] (no arg). At genesis (no tip) the epoch is 0.
    assertArrayEquals(hex("81 00"), preview.answer(hex("82 00 82 00 82 06 81 01")));
  }

  @Test
  void epochNoFollowsTheChainTip() {
    // Preview: 86400-slot epochs from genesis, so slot 86500 falls in epoch 1.
    NodeQueryState atTip =
        new NodeQueryState() {
          @Override
          public Optional<Tip> tip() {
            return Optional.of(new Tip(Point.at(86_500, new byte[] {1}), 1));
          }
        };
    LocalStateQueryDispatcher synced = new LocalStateQueryDispatcher(2, atTip);
    assertArrayEquals(hex("81 01"), synced.answer(hex("82 00 82 00 82 06 81 01")));
  }

  @Test
  void utxoWholeIsEmptyWrappedInCurrentEraEnvelope() {
    // GetUTxOWhole [1,7] (no arg) — bare `cardano-cli query utxo` with no --address/--tx-in filter.
    assertArrayEquals(hex("81 a0"), preview.answer(hex("82 00 82 00 82 06 81 07")));
  }

  @Test
  void utxoWholeReturnsTheStateMap() {
    byte[] mapCbor = hex("a1 581c" + "07".repeat(28) + "00"); // opaque {someKey: 0} to the dispatcher
    NodeQueryState synced =
        new NodeQueryState() {
          @Override
          public byte[] utxoWholeCbor() {
            return mapCbor;
          }
        };
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2, synced);
    assertArrayEquals(
        hex("81 a1 581c" + "07".repeat(28) + "00"), d.answer(hex("82 00 82 00 82 06 81 07")));
  }

  @Test
  void protocolStateIsTheEmptyOpCertCounterPraosStateForAnUnsyncedNode() {
    // GetCBOR [9, [13]] (DebugChainDepState, arity 1, no arg) — `query kes-period-info` /
    // `query leadership-schedule`'s queryProtocolState. The GetCBOR wrapper's result is a real
    // `Codec.Serialise (Serialised a)` value — CBOR-in-CBOR, tag 24 — unlike GetPoolState/
    // GetStakeSnapshots' bare-bytestring wrapping (both already live-verified without the tag);
    // live-verified with a real cardano-cli 10.15.1 (a first attempt without the tag got "expected
    // tag" at the wrapper). PraosState's Util.Versioned wire form: [0, [lastSlot, ocertCounters,
    // evolvingNonce, candidateNonce, epochNonce, labNonce, lastEpochBlockNonce]] — the
    // pre-previousEpochNonce 7-field form (ouroboros-consensus-protocol 0.10.0.0
    // Protocol/Praos.hs:246-260; cardano-cli 10.x rejects the 8-field form with "Size mismatch
    // ... Expected 7, but found 8"). `preview` here is the default (GENESIS) NodeQueryState, which
    // has no op-cert-counter or nonce source bound, so ocertCounters is correctly the empty map
    // ("no blocks minted so far" IS true for a fresh/unsynced node) — see
    // ocertCountersReturnsTheStateMap below for populated counters and
    // protocolStateServesBoundChainNonces for populated nonces on a chain-following node.
    // lastSlot/nonces are similarly unused Origin/NeutralNonce placeholders here (see
    // LocalStateQueryDispatcher#protocolState).
    byte[] out = preview.answer(hex("82 00 82 00 82 06 82 09 81 0d"));
    CborReader r = new CborReader(MemorySegment.ofArray(out));
    assertEquals(1, r.readArrayHeader()); // current-era success envelope
    CborReader inner = new CborReader(r.readCborInCbor()); // GetCBOR's Serialised wrapping, tag 24
    assertEquals(2, inner.readArrayHeader()); // Util.Versioned [version, payload]
    assertEquals(0, inner.readUInt());
    assertEquals(7, inner.readArrayHeader()); // PraosState's 7 fields
    assertEquals(1, inner.readArrayHeader()); // praosStateLastSlot = WithOrigin Origin
    assertEquals(0, inner.readUInt());
    assertEquals(0, inner.readMapHeader()); // praosStateOCertCounters = {}
    for (int i = 0; i < 5; i++) {
      assertEquals(1, inner.readArrayHeader()); // the 5 Nonce fields = NeutralNonce
      assertEquals(0, inner.readUInt());
    }
  }

  /** CN60: the direct DebugChainDepState query [2, era, [13]] is served, bare, not closed. */
  @Test
  void cn60DirectDebugChainDepStateIsServedBareAndGetCborFormIsUnchanged() {
    byte[] direct = preview.answer(hex("82 00 82 00 82 06 81 0d"));
    byte[] wrapped = preview.answer(hex("82 00 82 00 82 06 82 09 81 0d"));
    CborReader dr = new CborReader(MemorySegment.ofArray(direct));
    assertEquals(1, dr.readArrayHeader()); // current-era success envelope
    assertEquals(2, dr.readArrayHeader()); // Versioned [0, PraosState]: no GetCBOR bstr wrap
    assertEquals(0, dr.readUInt());
    assertEquals(7, dr.readArrayHeader());
    // - the GetCBOR form is unchanged (envelope, then tag 24 over the very same bytes).
    CborReader wr = new CborReader(MemorySegment.ofArray(wrapped));
    assertEquals(1, wr.readArrayHeader());
    byte[] inner = wr.readCborInCbor().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    byte[] directBody = java.util.Arrays.copyOfRange(direct, 1, direct.length);
    assertArrayEquals(directBody, inner, "the direct reply is the GetCBOR payload, unwrapped");
  }

  @Test
  void cn60DirectDebugChainDepStateWithAnArgumentIsRefused() {
    assertThrows(
        RuntimeException.class, () -> preview.answer(hex("82 00 82 00 82 06 82 0d 80")));
  }

  @Test
  void ocertCountersReturnsTheStateMap() {
    // Regression_n2c_ocert_counters_exposure_gap: a chain-following node's real, tracked op-cert
    // counters (PeerHeaderValidator/SettledNonceCheckpointer, seeded from the snapshot's own
    // PraosState.ocertCounters) MUST reach this reply — the prior code always emitted the empty map
    // here regardless of what NodeQueryState reported, which is exactly what made `query
    // kes-period-info` read "No blocks minted so far" for a pool that had, in fact, minted.
    byte[] mapCbor = hex("a1 581c" + "07".repeat(28) + "05"); // {issuer 0x07: counter 5} — opaque
    NodeQueryState synced =
        new NodeQueryState() {
          @Override
          public byte[] ocertCountersCbor() {
            return mapCbor;
          }
        };
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2, synced);
    byte[] out = d.answer(hex("82 00 82 00 82 06 82 09 81 0d"));
    CborReader r = new CborReader(MemorySegment.ofArray(out));
    assertEquals(1, r.readArrayHeader()); // current-era success envelope
    CborReader inner = new CborReader(r.readCborInCbor()); // GetCBOR's Serialised wrapping, tag 24
    assertEquals(2, inner.readArrayHeader()); // Util.Versioned [version, payload]
    assertEquals(0, inner.readUInt());
    assertEquals(7, inner.readArrayHeader()); // PraosState's 7 fields
    assertEquals(1, inner.readArrayHeader()); // praosStateLastSlot = WithOrigin Origin
    assertEquals(0, inner.readUInt());
    // praosStateOCertCounters = the state's map, verbatim (not the empty default).
    assertArrayEquals(mapCbor, inner.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    for (int i = 0; i < 5; i++) {
      assertEquals(1, inner.readArrayHeader()); // the 5 Nonce fields = NeutralNonce
      assertEquals(0, inner.readUInt());
    }
  }

  @Test
  void protocolStateServesBoundChainNonces() {
    // A chain-following node binds its settled PraosNonces: each field is [1, bstr32] in the
    // 0.10.0.0 order (evolving, candidate, epoch, lab, lastEpochBlock) — this is what `query
    // leadership-schedule --current` decodes the epoch nonce from. Red before the wiring: all
    // NeutralNonce placeholders even with a bound source.
    byte[] evolving = new byte[32];
    byte[] candidate = new byte[32];
    byte[] epoch = new byte[32];
    byte[] lab = new byte[32];
    byte[] lastEpochBlock = new byte[32];
    Arrays.fill(evolving, (byte) 0x11);
    Arrays.fill(candidate, (byte) 0x22);
    Arrays.fill(epoch, (byte) 0x33);
    Arrays.fill(lab, (byte) 0x44);
    Arrays.fill(lastEpochBlock, (byte) 0x55);
    com.zw3rk.bean.ledger.conway.PraosNonces nonces =
        new com.zw3rk.bean.ledger.conway.PraosNonces(
            new com.zw3rk.bean.ledger.conway.Nonce(epoch),
            new com.zw3rk.bean.ledger.conway.Nonce(evolving),
            new com.zw3rk.bean.ledger.conway.Nonce(candidate),
            new com.zw3rk.bean.ledger.conway.Nonce(lab),
            new com.zw3rk.bean.ledger.conway.Nonce(lastEpochBlock));
    NodeQueryState synced =
        new NodeQueryState() {
          @Override
          public com.zw3rk.bean.ledger.conway.PraosNonces chainNonces() {
            return nonces;
          }
        };
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2, synced);
    byte[] out = d.answer(hex("82 00 82 00 82 06 82 09 81 0d"));
    CborReader r = new CborReader(MemorySegment.ofArray(out));
    assertEquals(1, r.readArrayHeader()); // current-era success envelope
    CborReader inner = new CborReader(r.readCborInCbor()); // GetCBOR's Serialised wrapping, tag 24
    assertEquals(2, inner.readArrayHeader()); // Util.Versioned [version, payload]
    assertEquals(0, inner.readUInt());
    assertEquals(7, inner.readArrayHeader()); // PraosState's 7 fields
    assertEquals(1, inner.readArrayHeader()); // praosStateLastSlot = WithOrigin Origin
    assertEquals(0, inner.readUInt());
    assertEquals(0, inner.readMapHeader()); // praosStateOCertCounters = {} (unbound here)
    assertNonce(inner, evolving);
    assertNonce(inner, candidate);
    assertNonce(inner, epoch);
    assertNonce(inner, lab);
    assertNonce(inner, lastEpochBlock);
  }

  private static void assertNonce(CborReader r, byte[] expected) {
    assertEquals(2, r.readArrayHeader(), "a valued Nonce is [1, bstr32]");
    assertEquals(1, r.readUInt());
    assertArrayEquals(
        expected, r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
  }

  @Test
  void protocolStateServesMonitorBoundChainNonces() {
    // The snapshot/single-peer follow has no SettledNonceCheckpointer, so the boot binds the
    // header monitor's live PraosState onto the REAL chain query state (LocalServicesStage).
    // Before that wiring the state stayed unbound and every nonce answered NeutralNonce, which
    // makes `leadership-schedule --next` refuse with "Candidate nonce is still evolving".
    // This pins the receiving end: a bound ChainNodeQueryState (not a stub) serves [1, bstr32].
    byte[] evolving = new byte[32];
    byte[] candidate = new byte[32];
    Arrays.fill(evolving, (byte) 0x11);
    Arrays.fill(candidate, (byte) 0x22);
    com.zw3rk.bean.ledger.conway.PraosNonces nonces =
        new com.zw3rk.bean.ledger.conway.PraosNonces(
            new com.zw3rk.bean.ledger.conway.Nonce(new byte[32]),
            new com.zw3rk.bean.ledger.conway.Nonce(evolving),
            new com.zw3rk.bean.ledger.conway.Nonce(candidate),
            new com.zw3rk.bean.ledger.conway.Nonce(new byte[32]),
            new com.zw3rk.bean.ledger.conway.Nonce(new byte[32]));
    ChainNodeQueryState chain =
        new ChainNodeQueryState(
            new ChainReader() {
              @Override
              public Tip tip() {
                return new Tip(Point.ORIGIN, 0);
              }

              @Override
              public Optional<Point> findIntersect(java.util.List<Point> points) {
                return Optional.empty();
              }

              @Override
              public Optional<
                      ChainReader.ServedHeader>
                  nextHeader(Point cursor) {
                return Optional.empty();
              }

              @Override
              public Optional<byte[]> block(Point point) {
                return Optional.empty();
              }
            });
    chain.bindPraosNonces(() -> nonces);
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2, chain);
    byte[] out = d.answer(hex("82 00 82 00 82 06 82 09 81 0d"));
    CborReader r = new CborReader(MemorySegment.ofArray(out));
    assertEquals(1, r.readArrayHeader()); // current-era success envelope
    CborReader inner = new CborReader(r.readCborInCbor()); // GetCBOR's Serialised wrapping, tag 24
    assertEquals(2, inner.readArrayHeader()); // Util.Versioned [version, payload]
    assertEquals(0, inner.readUInt());
    assertEquals(7, inner.readArrayHeader()); // PraosState's 7 fields
    assertEquals(1, inner.readArrayHeader()); // praosStateLastSlot = WithOrigin Origin
    assertEquals(0, inner.readUInt());
    assertEquals(0, inner.readMapHeader()); // ocert counters stay empty here
    assertNonce(inner, evolving);
    assertNonce(inner, candidate);
  }

  @Test
  void protocolStateServesMonitorBoundSnapshotNonces() {
    // The snapshot boot (N2cWiring) serves N2C from the SnapshotNodeQueryState, NOT the chain
    // state — the chain state is null there, so a bind aimed only at the chain state never
    // executes and --next keeps refusing. This pins the serving end: the snapshot state must
    // carry the monitor bind too (LocalServicesStage binds whichever state is non-null).
    byte[] evolving = new byte[32];
    byte[] candidate = new byte[32];
    Arrays.fill(evolving, (byte) 0x33);
    Arrays.fill(candidate, (byte) 0x44);
    com.zw3rk.bean.ledger.conway.PraosNonces nonces =
        new com.zw3rk.bean.ledger.conway.PraosNonces(
            new com.zw3rk.bean.ledger.conway.Nonce(new byte[32]),
            new com.zw3rk.bean.ledger.conway.Nonce(evolving),
            new com.zw3rk.bean.ledger.conway.Nonce(candidate),
            new com.zw3rk.bean.ledger.conway.Nonce(new byte[32]),
            new com.zw3rk.bean.ledger.conway.Nonce(new byte[32]));
    SnapshotNodeQueryState snap =
        new SnapshotNodeQueryState(
            (byte[]) null,
            new ChainReader() {
              @Override
              public Tip tip() {
                return new Tip(Point.ORIGIN, 0);
              }

              @Override
              public Optional<Point> findIntersect(java.util.List<Point> points) {
                return Optional.empty();
              }

              @Override
              public Optional<ChainReader.ServedHeader> nextHeader(Point cursor) {
                return Optional.empty();
              }

              @Override
              public Optional<byte[]> block(Point point) {
                return Optional.empty();
              }
            });
    snap.bindPraosNonces(() -> nonces);
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2, snap);
    byte[] out = d.answer(hex("82 00 82 00 82 06 82 09 81 0d"));
    CborReader r = new CborReader(MemorySegment.ofArray(out));
    assertEquals(1, r.readArrayHeader()); // current-era success envelope
    CborReader inner = new CborReader(r.readCborInCbor()); // GetCBOR's Serialised wrapping, tag 24
    assertEquals(2, inner.readArrayHeader()); // Util.Versioned [version, payload]
    assertEquals(0, inner.readUInt());
    assertEquals(7, inner.readArrayHeader()); // PraosState's 7 fields
    assertEquals(1, inner.readArrayHeader()); // praosStateLastSlot = WithOrigin Origin
    assertEquals(0, inner.readUInt());
    assertEquals(0, inner.readMapHeader()); // ocert counters stay empty here
    assertNonce(inner, evolving);
    assertNonce(inner, candidate);
  }

  @Test
  void genesisConfigMainnetMatchesRealShelleyGenesis() {
    // GetGenesisConfig [1,11] (no arg) — `query kes-period-info` fires this (queryGenesisParameters)
    // for slotsPerKESPeriod/maxKESEvolutions/systemStart, the genesis-only constants it needs to
    // compute the operational certificate's KES interval/expiry. Verified against mainnet's real,
    // public shelley-genesis.json (cardano-node's bundled configuration/cardano copy).
    LocalStateQueryDispatcher mainnet = new LocalStateQueryDispatcher(764_824_073L);
    byte[] out = mainnet.answer(hex("82 00 82 00 82 06 81 0b"));
    CborReader r = new CborReader(MemorySegment.ofArray(out));
    assertEquals(1, r.readArrayHeader()); // current-era success envelope [1, …]
    // 15 fields: at every N2C version this node negotiates (V16..V23) upstream serves the
    // 15-field codec — LegacyShelleyGenesis below Shelley V13, encodeShelleyGenesisNoExtraConfig
    // at V13..V15; the 16-field ledger ToCBOR (with sgExtraConfig) starts at Shelley V16
    // (N2C V24+), beyond this node's handshake ceiling.
    assertEquals(15, r.readArrayHeader());

    // sgSystemStart: the exact bytes GetSystemStart answers for mainnet — real Byron genesis
    // 2017-09-23T21:44:51Z (see systemStartIsMainnetByronGenesisWithTimeOfDay).
    assertArrayEquals(
        hex("83 19 07 e1 19 01 0a 1b 01 16 25 3f ec 1c 30 00"),
        r.readRawItem().toArray(ValueLayout.JAVA_BYTE));

    assertEquals(764_824_073L, r.readUInt()); // sgNetworkMagic
    assertEquals(1, r.readUInt()); // sgNetworkId = Mainnet
    assertEquals(2, r.readArrayHeader()); // sgActiveSlotsCoeff = 1/20, legacy no-tag rational
    assertEquals(1, r.readUInt());
    assertEquals(20, r.readUInt());
    assertEquals(2160, r.readUInt()); // sgSecurityParam (k)
    assertEquals(432_000, r.readUInt()); // sgEpochLength
    assertEquals(129_600, r.readUInt()); // sgSlotsPerKESPeriod
    assertEquals(62, r.readUInt()); // sgMaxKESEvolutions
    assertEquals(1_000_000, r.readUInt()); // sgSlotLength, microseconds (NominalDiffTimeMicro)
    assertEquals(5, r.readUInt()); // sgUpdateQuorum
    assertEquals(45_000_000_000_000_000L, r.readUInt()); // sgMaxLovelaceSupply

    // sgProtocolParams: genesis-frozen, ALWAYS Shelley-shaped (17 fields) regardless of the
    // chain's current era — NOT bean's live Conway pparams (a real bug caught live against a
    // real cardano-cli: embedding the Conway blob decodes fine standalone but throws "Expected
    // tag" nested here, since a0/rho/tau/d must be tag-30 unconditionally here — a distinct rule
    // from the version-gated generic Rational encoder Conway's pparams use elsewhere). Verified
    // against mainnet's real genesis-time Shelley pparams (identical to preprod/preview save
    // protocolVersion.major).
    assertEquals(17, r.readArrayHeader());
    assertEquals(44, r.readUInt()); // minFeeA
    assertEquals(155_381, r.readUInt()); // minFeeB
    assertEquals(65_536, r.readUInt()); // maxBBSize
    assertEquals(16_384, r.readUInt()); // maxTxSize
    assertEquals(1_100, r.readUInt()); // maxBHSize
    assertEquals(2_000_000, r.readUInt()); // keyDeposit
    assertEquals(500_000_000, r.readUInt()); // poolDeposit
    assertEquals(18, r.readUInt()); // eMax
    assertEquals(150, r.readUInt()); // nOpt
    assertEquals(30, r.readTag()); // a0 = 3/10 — BoundedRatio's EncCBOR is ALWAYS tag 30
    assertEquals(2, r.readArrayHeader());
    assertEquals(3, r.readUInt());
    assertEquals(10, r.readUInt());
    assertEquals(30, r.readTag()); // rho = 3/1000
    assertEquals(2, r.readArrayHeader());
    assertEquals(3, r.readUInt());
    assertEquals(1_000, r.readUInt());
    assertEquals(30, r.readTag()); // tau = 2/10
    assertEquals(2, r.readArrayHeader());
    assertEquals(2, r.readUInt());
    assertEquals(10, r.readUInt());
    assertEquals(30, r.readTag()); // d (decentralisation) = 1/1
    assertEquals(2, r.readArrayHeader());
    assertEquals(1, r.readUInt());
    assertEquals(1, r.readUInt());
    assertEquals(1, r.readArrayHeader()); // extraEntropy = NeutralNonce
    assertEquals(0, r.readUInt());
    assertEquals(2, r.readArrayHeader()); // protocolVersion [major, minor] — ONE nested field
    assertEquals(2, r.readUInt()); // pvMajor — mainnet declares Shelley (2)
    assertEquals(0, r.readUInt()); // pvMinor
    assertEquals(1_000_000, r.readUInt()); // minUTxOValue
    assertEquals(340_000_000, r.readUInt()); // minPoolCost

    long genDelegCount = r.readMapHeader();
    assertEquals(7, genDelegCount, "mainnet's 7 real federated genesis delegates");
    byte[] previousKeyHash = null;
    for (int i = 0; i < genDelegCount; i++) {
      byte[] keyHash = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
      assertEquals(28, keyHash.length);
      if (previousKeyHash != null) {
        assertTrue(
            java.util.Arrays.compareUnsigned(previousKeyHash, keyHash) < 0,
            "sgGenDelegs is ordered ascending by key hash (Data.Map's canonical iteration)");
      }
      previousKeyHash = keyHash;
      assertEquals(2, r.readArrayHeader()); // GenDelegPair [delegateKeyHash, vrfKeyHash]
      assertEquals(28, r.readByteString().byteSize());
      assertEquals(32, r.readByteString().byteSize());
    }

    assertEquals(0, r.readMapHeader()); // sgInitialFunds = {} (verified empty on real mainnet)
    assertEquals(2, r.readArrayHeader()); // sgStaking = [pools, stake]
    assertEquals(0, r.readMapHeader());
    assertEquals(0, r.readMapHeader());
  }

  @Test
  void genesisConfigVariesByNetwork() {
    // Preview (magic 2): securityParam 432, networkId Testnet(0), systemStart 2022-10-25 (matching
    // systemStartIsPreviewGenesisDate). PreProd (magic 1): securityParam 2160, networkId Testnet(0),
    // systemStart 2022-06-01 (matching systemStartIsPreprodByronGenesisNotTheShelleyTransition).
    byte[] previewOut = preview.answer(hex("82 00 82 00 82 06 81 0b"));
    CborReader pr = new CborReader(MemorySegment.ofArray(previewOut));
    pr.readArrayHeader();
    pr.readArrayHeader();
    assertArrayEquals(hex("83 19 07 e6 19 01 2a 00"), pr.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    pr.readUInt(); // networkMagic
    assertEquals(0, pr.readUInt(), "preview networkId = Testnet");
    pr.readArrayHeader();
    pr.readUInt();
    pr.readUInt(); // activeSlotsCoeff
    assertEquals(432, pr.readUInt(), "preview securityParam");

    LocalStateQueryDispatcher preprod = new LocalStateQueryDispatcher(1L);
    byte[] preprodOut = preprod.answer(hex("82 00 82 00 82 06 81 0b"));
    CborReader pp = new CborReader(MemorySegment.ofArray(preprodOut));
    pp.readArrayHeader();
    pp.readArrayHeader();
    assertArrayEquals(hex("83 19 07 e6 18 98 00"), pp.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    pp.readUInt(); // networkMagic
    assertEquals(0, pp.readUInt(), "preprod networkId = Testnet");
    pp.readArrayHeader();
    pp.readUInt();
    pp.readUInt(); // activeSlotsCoeff
    assertEquals(2160, pp.readUInt(), "preprod securityParam");
  }
}
