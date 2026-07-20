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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.era.Era;
import java.lang.foreign.MemorySegment;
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
    // fix this hand-rolled a *second*, wrong (midnight-truncated) genesis instant — the exact class
    // of drift #197's "reuse SlotTime, don't hand-roll a second Byron anchor" guards against; a
    // dropped 21h44m51s keeps `query tip` syncProgress from ever reading a clean 100.00 at tip
    // (see Regression_n2c_syncprogress_byron_prefix).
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
            + "d81e82030ad81e82031903e8d81e82020a820a001a0a21fe801910d6a0"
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

  // ----- #99: QueryIfCurrent accepts both Conway (6) and Dijkstra (7) era envelopes -----

  @Test
  void stakePoolsServedUnderDijkstraEraEnvelope() {
    // A from-genesis / snapshot follower's dispatcher defaults its currentEra to Conway, yet a
    // Dijkstra-aware cardano-cli wraps the SAME Conway-shaped staking query in the era-7 envelope.
    // The dispatcher must serve it (Dijkstra reuses the Conway query surface; the only wire
    // difference is the era index), NOT refuse it as a non-current-era query.
    // BlockQuery[0] → QueryIfCurrent[0] → encodeNS era 7 → GetStakePools [1,16] (no arg). The
    // unsynced node has no pools ⇒ the 258-tagged EMPTY set [1, 258([])] (matches
    // stakePoolsEmptyForUnsyncedNode — GetStakePools returns a Set, CBOR tag 258).
    assertArrayEquals(hex("81 d90102 80"), preview.answer(hex("82 00 82 00 82 07 81 10")));
  }

  @Test
  void stakePoolsStillServedUnderConwayEraEnvelope() {
    // Regression guard: accepting era 7 must not drop the era-6 path. era 6 → GetStakePools ⇒ the
    // same 258-tagged empty set as the Dijkstra envelope + stakePoolsEmptyForUnsyncedNode.
    assertArrayEquals(hex("81 d90102 80"), preview.answer(hex("82 00 82 00 82 06 81 10")));
  }

  @Test
  void outOfRangeEraIsRefused() {
    // An era index outside {Conway 6, Dijkstra 7} (here Babbage 5) is rejected — a clear failure
    // (the server turns this thrown exception into MsgFailure), never a wrong answer for a
    // not-yet-served era. era 5 → GetStakePools [1,16].
    assertThrows(
        UnsupportedOperationException.class, () -> preview.answer(hex("82 00 82 00 82 05 81 10")));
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
    // GetCBOR [9, [19, null]] → tag 19 GetPoolState; unsynced → bytestring .cbor [{},{},{},{}].
    // Outer envelope [1, <bytestring>]; the bytestring (0x45 = bstr len 5) holds 84 a0 a0 a0 a0.
    byte[] out = preview.answer(hex("82 00 82 00 82 06 82 09 82 13 f6"));
    assertArrayEquals(hex("81 45 84 a0 a0 a0 a0"), out);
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
    // bstr(5) = 0x45 holding 84 a0 00 00 00.
    assertArrayEquals(hex("81 45 84 a0 00 00 00"), out);
  }

  @Test
  void stakeDistributionEmptyForUnsyncedNode() {
    // era 6 → GetStakeDistribution2 [37]; unsynced → PoolDistr [{}, 0] → wrapped 81 82 a0 00.
    assertArrayEquals(hex("81 82 a0 00"), preview.answer(hex("82 00 82 00 82 06 81 18 25")));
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
}
