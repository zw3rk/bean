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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.GenesisDelegations;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * DEBUG-EPOCHSTATE (`query leadership-schedule --next`): the {@code EpochState} CBOR as the
 * stock cardano-node serves it for N2C tag 8 (ouroboros-consensus {@code 0ce94ef21} {@code
 * Shelley/Ledger/Query.hs:840, :1016}: query {@code [8]}, result the era's bare {@code toCBOR}).
 *
 * <p>Every section is a pure function of explicitly passed values — never of a live fold position
 * — so each has a byte-exact test against source-derived fixtures (hand-built from the pinned
 * ledger sources, never copied from a node's output). The dispatcher calls these inside a {@link
 * LedgerReadGate#read} (the A-MED-24 contract), so the whole tree observes one fold position.
 *
 * <p><b>Ordering.</b> Haskell {@code Map} encodes keys in {@code Ord} order. Upstream {@code
 * Credential = ScriptHashObj | KeyHashObj deriving Ord} (cardano-ledger {@code a8202cd7f3}
 * {@code Credential.hs:98-101}): <em>script first</em>, then the hash bytes unsigned. That is
 * {@link #SCRIPT_FIRST} — deliberately <em>not</em> the checkpoint's key-first order, which is
 * bean-internal only. Every map below sorts by it; {@link DebugEpochStateEncoderTest} pins it.
 *
 * <p><b>Failure.</b> A section whose value the node does not hold exactly is not encoded: the
 * section method throws {@link UnsupportedOperationException} naming the missing value (the
 * dispatcher turns it into a query failure), never a fabricated zero. See the per-section notes.
 */
final class DebugEpochStateEncoder {

  private static final HexFormat HEX = HexFormat.of();

  private DebugEpochStateEncoder() {}

  /**
   * Haskell {@code Ord} for {@link Credential}: script credentials sort before key credentials
   * (constructor order), then the 28-byte hashes compare unsigned (ByteString order).
   */
  static final Comparator<Credential> SCRIPT_FIRST =
      Comparator.comparing(Credential::isScript)
          .reversed()
          .thenComparing(Credential::hash, DebugEpochStateEncoder::compareUnsigned);

  private static int compareUnsigned(byte[] a, byte[] b) {
    for (int i = 0; i < Math.min(a.length, b.length); i++) {
      int d = Byte.compareUnsigned(a[i], b[i]);
      if (d != 0) {
        return d;
      }
    }
    return Integer.compare(a.length, b.length);
  }

  /**
   * Upstream credential: {@code [0, keyHash]} for a key credential, {@code [1, scriptHash]} for
   * a script credential (cardano-ledger {@code a8202cd7f3} {@code Conway/TxCert.hs:728-...} tag
   * arms 0/1, mirroring {@link DelegationCerts#decodeDRep}'s tags).
   */
  static void writeCredential(CborWriter w, Credential credential) {
    w.writeArrayHeader(2).writeUInt(credential.isScript() ? 1 : 0).writeBytes(credential.hash());
  }

  /**
   * {@code ChainAccountState = [treasury, reserves]} (cardano-ledger {@code a8202cd7f3} {@code
   * State/ChainAccount.hs:46-48}).
   */
  static byte[] encodeChainAccountState(long treasury, long reserves) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(treasury)
        .writeUInt(reserves)
        .toByteArray();
  }

  /**
   * Upstream vote-delegation target ({@code Conway/State/Account.hs} via {@code DelegationCerts}):
   * {@code [0, keyHash]} / {@code [1, scriptHash]} / {@code [2]} (always-abstain) / {@code [3]}
   * (always-no-confidence).
   */
  static void writeDRep(CborWriter w, DelegationCerts.DRep drep) {
    if (drep instanceof DelegationCerts.DRep.Credentialed credentialed) {
      writeCredential(w, credentialed.credential());
    } else if (drep instanceof DelegationCerts.DRep.Abstain) {
      w.writeArrayHeader(1).writeUInt(2);
    } else if (drep instanceof DelegationCerts.DRep.NoConfidence) {
      w.writeArrayHeader(1).writeUInt(3);
    } else {
      throw new IllegalArgumentException("unknown DRep target: " + drep);
    }
  }

  /**
   * One stake-credential row for the 2025 {@code DState} unified map: the balance, the deposit,
   * the pool delegation (or null), and the vote delegation (or null).
   */
  record AccountView(long balance, long deposit, byte[] poolIdOrNull, DelegationCerts.DRep drepOrNull) {}

  /**
   * One {@code UMElem = [rdPair | (), ptrs, stakePool | (), drep | ()]} (cardano-ledger {@code
   * cardano-ledger-core-1.17.0.0} {@code UMap.hs}: {@code encCBOR (UMElem rd ptrSet sPool dRep)
   * = encodeListLen 4 <> ...}). The reward/deposit pair rides as {@code [reward, deposit]}
   * for every row (bean materialises zero pairs); the pointer set is empty on Conway (a later
   * decoder drops the field, so any valid item would do, but the empty tag-258 set is exact);
   * absent delegations use the strict {@code []} form.
   */
  static void writeUMElem(
      CborWriter w, long balance, long deposit, byte[] poolId, DelegationCerts.DRep drep) {
    w.writeArrayHeader(4);
    w.writeArrayHeader(1);
    w.writeArrayHeader(2).writeUInt(balance).writeUInt(deposit);
    w.writeTag(258).writeArrayHeader(0);
    if (poolId == null) {
      w.writeArrayHeader(0);
    } else {
      w.writeArrayHeader(1).writeBytes(poolId);
    }
    if (drep == null) {
      w.writeArrayHeader(0);
    } else {
      w.writeArrayHeader(1);
      writeDRep(w, drep);
    }
  }

  /**
   * {@code InstantaneousRewards} when empty — the only value a Conway point carries (MIR is
   * expunged in Conway, and the MIR rule resets it every boundary): {@code [{} , {}, 0, 0]}
   * (cardano-ledger {@code a8202cd7f3} {@code State/CertState.hs:403-405}).
   */
  static void writeEmptyInstantaneousRewards(CborWriter w) {
    w.writeArrayHeader(4).writeMapHeader(0).writeMapHeader(0).writeUInt(0).writeUInt(0);
  }

  /**
   * {@code GenDelegs} as the bare map ({@code GenDelegs} is a newtype over {@code Map (KeyHash
   * GenesisRole) GenDelegPair}): {@code {genesisKeyHash28 => [delegateKeyHash28, vrfKeyHash32]}}
   * (cardano-ledger {@code a8202cd7f3} {@code Hashes.hs:242-244, :262-266}).
   *
   * @param current genesis-key-hash hex → delegate, in any order (sorted here by key bytes)
   */
  static void writeGenDelegs(
      CborWriter w, Map<String, GenesisDelegations.Delegate> current) {
    Map<byte[], GenesisDelegations.Delegate> sorted =
        new TreeMap<>(DebugEpochStateEncoder::compareUnsigned);
    for (Map.Entry<String, GenesisDelegations.Delegate> e : current.entrySet()) {
      sorted.put(HEX.parseHex(e.getKey()), e.getValue());
    }
    writeMapHeader(w, sorted.size());
    for (Map.Entry<byte[], GenesisDelegations.Delegate> e : sorted.entrySet()) {
      w.writeBytes(e.getKey());
      w.writeArrayHeader(2)
          .writeBytes(HEX.parseHex(e.getValue().keyHash()))
          .writeBytes(HEX.parseHex(e.getValue().vrfHash()));
    }
    finishMap(w, sorted.size());
  }

  /**
   * {@code dsFutureGenDelegs} — empty at every Conway point (adopted or never-created; gate 5).
   * The non-empty shape is {@code {FutureGenDeleg => GenDelegPair}} with {@code FutureGenDeleg =
   * [slot, genesisKeyHash]} (cardano-ledger {@code a8202cd7f3} {@code State/CertState.hs:100-113}).
   */
  static void writeEmptyFutureGenDelegs(CborWriter w) {
    w.writeMapHeader(0);
  }

  /**
   * {@code DState = [unified, futureGenDelegs, genDelegs, iRewards]} with {@code unified :: UMap
   * = [elems, ptrs]} (cardano-ledger {@code cardano-ledger-core-1.17.0.0} {@code UMap.hs} and
   * {@code CertState.hs}: {@code decSharePlusCBOR = decodeRecordNamed "UMap" (const 2)}). The
   * elems map carries one {@link #writeUMElem} per stake credential; the pointer map is empty
   * on Conway.
   *
   * @param accounts account rows keyed by credential, in any order (sorted here script-first)
   * @param genDelegs the shell genesis delegations ({@link #writeGenDelegs})
   */
  static byte[] encodeDState(
      Map<Credential, AccountView> accounts, Map<String, GenesisDelegations.Delegate> genDelegs) {
    List<Credential> keys = new ArrayList<>(accounts.keySet());
    keys.sort(SCRIPT_FIRST);
    CborWriter w = new CborWriter().writeArrayHeader(4);
    w.writeArrayHeader(2);
    writeMapHeader(w, keys.size());
    for (Credential key : keys) {
      writeCredential(w, key);
      AccountView v = accounts.get(key);
      writeUMElem(w, v.balance(), v.deposit(), v.poolIdOrNull(), v.drepOrNull());
    }
    finishMap(w, keys.size());
    w.writeMapHeader(0);
    writeEmptyFutureGenDelegs(w);
    writeGenDelegs(w, genDelegs);
    writeEmptyInstantaneousRewards(w);
    return w.toByteArray();
  }

  /** Hex for test fixtures. */
  static byte[] hexBytes(String hex) {
    return HEX.parseHex(hex);
  }

  /** Unsigned bytewise comparison for test fixtures. */
  static int compareBytes(byte[] a, byte[] b) {
    return compareUnsigned(a, b);
  }

  // ---- PState -------------------------------------------------------------------------

  /**
   * A pool's reward account as the upstream {@code AccountAddress}: the 29-byte address {@code
   * [0xE0 | scriptBit | networkId, hash28]} as a byte string (cardano-ledger {@code a8202cd7f3}
   * {@code Address.hs:383-385} via {@code putAccountAddress}; bean builds the same bytes in
   * {@code PoolRegistrationCert}).
   *
   * @param networkId 1 on mainnet, 0 on testnets
   */
  static void writeAccountAddress(CborWriter w, Credential rewardAccount, int networkId) {
    byte[] address = new byte[29];
    address[0] = (byte) (0xE0 | (rewardAccount.isScript() ? 0x10 : 0x00) | (networkId & 0x0F));
    System.arraycopy(rewardAccount.hash(), 0, address, 1, 28);
    w.writeBytes(address);
  }

  /**
   * An absent-or-present item under the DEFAULT {@code EncCBOR (Maybe _)} / {@code EncCBOR
   * (StrictMaybe _)} instances (cardano-ledger {@code a8202cd7f3} {@code
   * Binary/Encoding/EncCBOR.hs:310-314} via {@code encodeMaybe}/{@code encodeStrictMaybe} in
   * {@code Binary/Encoding/Encoder.hs:319-335}): absent = {@code 80} (empty list), present =
   * {@code 81} + the verbatim item. This is NOT {@code f6} — that is only the explicit {@code
   * encodeNullMaybe}/{@code encodeNullStrictMaybe} family, used e.g. by {@code
   * ConwayAccountState} delegations, pool relays and {@code StakePoolParams} metadata.
   *
   * @param itemCbor the verbatim item bytes, or null for absent
   */
  static void writeMaybeItem(CborWriter w, byte[] itemCbor) {
    if (itemCbor == null) {
      w.writeArrayHeader(0);
    } else {
      w.writeArrayHeader(1).writeEncoded(itemCbor);
    }
  }

  /**
   * A bounded ratio (pool margin) as tag 30 {@code [num, den]} (cardano-ledger {@code a8202cd7f3}
   * {@code BaseTypes.hs:380-384}: {@code encodeRatioWithTag}, asserted by {@code
   * decodeIntegralRational} at every version).
   */
  static void writeUnitInterval(CborWriter w, long numerator, long denominator) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(numerator).writeUInt(denominator);
  }

  /** {@code [pledge, cost, margin]} — the head both pool shapes share. */
  static void writePoolPledgeCostMargin(
      CborWriter w, long pledge, long cost, long marginNum, long marginDen) {
    w.writeUInt(pledge).writeUInt(cost);
    writeUnitInterval(w, marginNum, marginDen);
  }

  /**
   * {@code [owners, relays]} — the head of the tail both pool shapes share. Owners are {@code
   * KeyHash Staking} (bare 28-byte hashes, no constructor tag), ordered unsigned.
   *
   * @param relaysVerbatim the {@code [* relay]} array bytes as registered (never re-encoded:
   *     bean's normalised relay model drops undialable entries)
   */
  static void writePoolOwnersRelays(
      CborWriter w, List<Credential> owners, byte[] relaysVerbatim) {
    if (relaysVerbatim == null) {
      // A registration without its relay bytes cannot be re-emitted exactly (the normalised
      // model is lossy): refuse instead of fabricating relays.
      throw new UnsupportedOperationException("pool registration without captured relay bytes");
    }
    List<byte[]> sortedOwners = new ArrayList<>();
    for (Credential owner : owners) {
      sortedOwners.add(owner.hash());
    }
    sortedOwners.sort(DebugEpochStateEncoder::compareUnsigned);
    // Owners ride the tag-258 set instance (like every CBOR Set on the wire).
    List<byte[]> ownerItems = new ArrayList<>(sortedOwners.size());
    for (byte[] owner : sortedOwners) {
      ownerItems.add(new CborWriter().writeBytes(owner).toByteArray());
    }
    writeSet258(w, ownerItems);
    w.writeEncoded(relaysVerbatim);
  }

  /**
   * The flat-form tail ({@code StakePoolParams}, cardano-ledger {@code a8202cd7f3} {@code
   * State/StakePool.hs:664-680}): metadata rides bare, absent = {@code f6} ({@code
   * encodeNullStrictMaybe}).
   *
   * @param metadataVerbatim the {@code [url, hash]} array bytes, or null for no metadata
   */
  static void writePoolOwnersRelaysMetadataFlat(
      CborWriter w,
      List<Credential> owners,
      byte[] relaysVerbatim,
      byte[] metadataVerbatim) {
    writePoolOwnersRelays(w, owners, relaysVerbatim);
    if (metadataVerbatim == null) {
      w.writeNull();
    } else {
      w.writeEncoded(metadataVerbatim);
    }
  }

  /**
   * The record-form tail ({@code StakePoolState}, cardano-ledger {@code a8202cd7f3} {@code
   * State/StakePool.hs:217-227} {@code To (spsMetadata sps)}): metadata under the default {@code
   * StrictMaybe} instance — absent = {@code 80}, present = {@code 81} + the item.
   *
   * @param metadataVerbatim the {@code [url, hash]} array bytes, or null for no metadata
   */
  static void writePoolOwnersRelaysMetadataStrict(
      CborWriter w,
      List<Credential> owners,
      byte[] relaysVerbatim,
      byte[] metadataVerbatim) {
    writePoolOwnersRelays(w, owners, relaysVerbatim);
    writeMaybeItem(w, metadataVerbatim);
  }

  /**
   * {@code StakePoolState} — the fixed 11-field {@code Rec} (cardano-ledger {@code a8202cd7f3}
   * {@code State/StakePool.hs:215-225}): {@code [vrf, bls | null, pledge, cost, margin,
   * accountId, owners, relays, metadata | null, deposit, delegators]}. No version gate (unlike
   * {@code StakePoolParams} below). Field 6 is the {@code AccountId} — the bare credential,
   * unlike the {@code AccountAddress} in the registration params.
   *
   * @param blsVerbatim the {@code BlsKey} item bytes as registered, or null for no BLS key
   *     (record form: absent = {@code 80}, present = {@code 81} + the item — unlike the flat
   *     form's bare-or-omitted slot)
   * @param delegators the pool's delegators in any order (sorted here script-first)
   */
  static void writeStakePoolState(
      CborWriter w,
      byte[] vrfKeyHash,
      byte[] blsVerbatim,
      long pledge,
      long cost,
      long marginNum,
      long marginDen,
      Credential rewardAccount,
      List<Credential> owners,
      byte[] relaysVerbatim,
      byte[] metadataVerbatim,
      long deposit,
      List<Credential> delegators) {
    w.writeArrayHeader(11);
    w.writeBytes(vrfKeyHash);
    writeMaybeItem(w, blsVerbatim);
    writePoolPledgeCostMargin(w, pledge, cost, marginNum, marginDen);
    writeCredential(w, rewardAccount);
    writePoolOwnersRelaysMetadataStrict(w, owners, relaysVerbatim, metadataVerbatim);
    w.writeUInt(deposit);
    List<Credential> sortedDelegators = new ArrayList<>(delegators);
    sortedDelegators.sort(SCRIPT_FIRST);
    // Delegators ride the tag-258 set instance (like every CBOR Set on the wire).
    List<byte[]> delegatorItems = new ArrayList<>(sortedDelegators.size());
    for (Credential delegator : sortedDelegators) {
      CborWriter one = new CborWriter();
      writeCredential(one, delegator);
      delegatorItems.add(one.toByteArray());
    }
    writeSet258(w, delegatorItems);
  }

  /**
   * {@code StakePoolParams} flat form: 9 fields at v9, 10 with the BLS item at index 2 at v12+
   * when present (cardano-ledger {@code a8202cd7f3} {@code State/StakePool.hs:649-653,
   * :664-680}): {@code [id, vrf, (bls?), pledge, cost, margin, accountAddress, owners, relays,
   * metadata | null]}.
   */
  static void writeStakePoolParams(
      CborWriter w,
      byte[] poolId,
      byte[] vrfKeyHash,
      byte[] blsVerbatim,
      boolean dijkstra,
      long pledge,
      long cost,
      long marginNum,
      long marginDen,
      Credential rewardAccount,
      int networkId,
      List<Credential> owners,
      byte[] relaysVerbatim,
      byte[] metadataVerbatim) {
    boolean withBls = dijkstra && blsVerbatim != null;
    w.writeArrayHeader(withBls ? 10 : 9);
    w.writeBytes(poolId);
    w.writeBytes(vrfKeyHash);
    if (withBls) {
      w.writeEncoded(blsVerbatim);
    }
    writePoolPledgeCostMargin(w, pledge, cost, marginNum, marginDen);
    writeAccountAddress(w, rewardAccount, networkId);
    writePoolOwnersRelaysMetadataFlat(w, owners, relaysVerbatim, metadataVerbatim);
  }

  /**
   * One {@code StakePoolState} row's inputs, sans the map key: the 11-field record (cardano-ledger
   * {@code a8202cd7f3} {@code State/StakePool.hs:215-227}). Pool ids ride as the map keys, sorted
   * unsigned.
   */
  record PoolRowView(
      byte[] vrf,
      byte[] blsOrNull,
      long pledge,
      long cost,
      long marginNum,
      long marginDen,
      Credential rewardAccount,
      List<Credential> owners,
      byte[] relaysVerbatim,
      byte[] metadataVerbatim,
      long deposit,
      List<Credential> delegators) {
    PoolRowView {
      owners = List.copyOf(owners);
      delegators = List.copyOf(delegators);
    }
  }

  /**
   * One {@code psFutureStakePoolParams} entry's inputs, sans the map key: the flat {@code
   * StakePoolParams} form (cardano-ledger {@code a8202cd7f3} {@code State/StakePool.hs:649-653,
   * :664-680}).
   */
  record FuturePoolRowView(
      byte[] vrf,
      byte[] blsOrNull,
      long pledge,
      long cost,
      long marginNum,
      long marginDen,
      Credential rewardAccount,
      List<Credential> owners,
      byte[] relaysVerbatim,
      byte[] metadataVerbatim) {
    FuturePoolRowView {
      owners = List.copyOf(owners);
    }
  }

  /**
   * {@code PState = [stakePools, futureStakePoolParams, retiring, deposits]} as served to a
   * stock {@code cardano-cli-10.11} (cardano-ledger {@code cardano-ledger-core-1.17.0.0} {@code
   * CertState.hs}: {@code psStakePoolParams, psFutureStakePoolParams, psRetiring, psDeposits}):
   * the registered pools as flat 9-field params, the flat future params, the pool-id →
   * retirement-epoch map, and the pool-id → deposit map — all keyed unsigned. There is no VRF
   * map here (a later ledger shape carries {@code psVRFKeyHashes} first) and no state rows:
   * the values are params, not {@code StakePoolState}.
   *
   * @param dijkstra the negotiated era's flat-params width (9 fields Conway, 10 with BLS at v12+)
   */
  static byte[] encodePState(
      Map<byte[], PoolRowView> pools,
      Map<byte[], FuturePoolRowView> future,
      Map<byte[], Long> retiring,
      Map<byte[], Long> deposits,
      int networkId,
      boolean dijkstra) {
    CborWriter w = new CborWriter().writeArrayHeader(4);
    List<byte[]> poolIds = new ArrayList<>(pools.keySet());
    poolIds.sort(DebugEpochStateEncoder::compareUnsigned);
    writeMapHeader(w, poolIds.size());
    for (byte[] poolId : poolIds) {
      PoolRowView v = pools.get(poolId);
      w.writeBytes(poolId);
      writeStakePoolParams(
          w,
          poolId,
          v.vrf(),
          v.blsOrNull(),
          dijkstra,
          v.pledge(),
          v.cost(),
          v.marginNum(),
          v.marginDen(),
          v.rewardAccount(),
          networkId,
          v.owners(),
          v.relaysVerbatim(),
          v.metadataVerbatim());
    }
    finishMap(w, poolIds.size());
    List<byte[]> futureIds = new ArrayList<>(future.keySet());
    futureIds.sort(DebugEpochStateEncoder::compareUnsigned);
    writeMapHeader(w, futureIds.size());
    for (byte[] poolId : futureIds) {
      FuturePoolRowView v = future.get(poolId);
      w.writeBytes(poolId);
      writeStakePoolParams(
          w,
          poolId,
          v.vrf(),
          v.blsOrNull(),
          dijkstra,
          v.pledge(),
          v.cost(),
          v.marginNum(),
          v.marginDen(),
          v.rewardAccount(),
          networkId,
          v.owners(),
          v.relaysVerbatim(),
          v.metadataVerbatim());
    }
    finishMap(w, futureIds.size());
    List<byte[]> retiringIds = new ArrayList<>(retiring.keySet());
    retiringIds.sort(DebugEpochStateEncoder::compareUnsigned);
    writeMapHeader(w, retiringIds.size());
    for (byte[] poolId : retiringIds) {
      w.writeBytes(poolId);
      w.writeUInt(retiring.get(poolId));
    }
    finishMap(w, retiringIds.size());
    List<byte[]> depositIds = new ArrayList<>(deposits.keySet());
    depositIds.sort(DebugEpochStateEncoder::compareUnsigned);
    writeMapHeader(w, depositIds.size());
    for (byte[] poolId : depositIds) {
      w.writeBytes(poolId);
      w.writeUInt(deposits.get(poolId));
    }
    finishMap(w, depositIds.size());
    return w.toByteArray();
  }

  // ---- VState -------------------------------------------------------------------------

  /**
   * One {@code DRepState = [drepExpiry, drepAnchor, drepDeposit, drepDelegs]} (cardano-ledger
   * {@code a8202cd7f3} {@code DRep.hs:166-171, :193-199}): the expiry epoch, the verbatim anchor
   * item bytes (null = {@code SNothing}), the deposit in lovelace, and the delegator stake
   * credentials in Haskell order.
   *
   * @param anchorCbor the verbatim {@code [url, dataHash]} anchor item, or null for no anchor
   * @param delegators the DRep's delegators in any order (sorted here script-first)
   */
  record DRepStateView(long expiry, byte[] anchorCbor, long deposit, List<Credential> delegators) {
    DRepStateView {
      delegators = List.copyOf(delegators);
    }
  }

  /** One {@code CommitteeAuthorization} (cardano-ledger {@code a8202cd7f3} {@code CertState.hs}
   * {@code CommitteeAuthorization}: {@code CommitteeHotCredential → Sum 0}, {@code
   * CommitteeMemberResigned anchor → Sum 1}). */
  sealed interface CommitteeAuth permits CommitteeAuth.Hot, CommitteeAuth.Resigned {
    /** An authorized member's hot credential. */
    record Hot(Credential hot) implements CommitteeAuth {}

    /**
     * A resigned member's verbatim anchor item bytes, or null for a resignation without anchor
     * ({@code CommitteeMemberResigned SNothing}).
     */
    record Resigned(byte[] anchorCbor) implements CommitteeAuth {}
  }

  /**
   * The upstream authorization of one seated member (cardano-ledger {@code a8202cd7f3} {@code
   * Conway/Rules/GovCert.hs:273-277}): resign overwrites in place and is terminal (an authorize
   * after a resign fails), so a resigned member encodes {@code CommitteeMemberResigned} even when
   * it still carries a hot credential; a member that never authorized and never resigned has no
   * entry in {@code csCommitteeCreds} (the map is sparse — genesis seats it with no entry until
   * the first authorize/resign for that cold credential).
   *
   * @param resigned bean's terminal resignation flag for the seated member
   * @param hot the member's hot credential, if authorized and not resigned
   * @param anchorCbor the verbatim resignation-anchor item bytes, or null for none
   * @return empty for a seated member with no authorization entry (no map entry upstream)
   */
  static Optional<CommitteeAuth> toCommitteeAuth(
      boolean resigned, Optional<Credential> hot, byte[] anchorCbor) {
    if (resigned) {
      return Optional.of(new CommitteeAuth.Resigned(anchorCbor));
    }
    return hot.map(CommitteeAuth.Hot::new);
  }

  /**
   * Joins the four held DRep maps into {@code vsDReps} views, keyed by the registered set. The
   * registered set IS the expiry map's key set ({@code DRepActivity.expiryOf} is empty exactly
   * for unregistered DReps): a registered DRep always carries all four upstream fields, so a
   * missing deposit fails closed (a zero would be fabricated); a missing delegator set means
   * nobody delegates ({@code mempty} at registration); a missing anchor means {@code SNothing}.
   *
   * @throws UnsupportedOperationException for a registered DRep with no held deposit
   */
  static Map<Credential, DRepStateView> drepViews(
      Map<Credential, Long> expiries,
      Map<Credential, byte[]> anchors,
      Map<Credential, Long> deposits,
      java.util.function.Function<Credential, Set<Credential>> delegatorsOf) {
    Map<Credential, DRepStateView> views = new java.util.LinkedHashMap<>();
    for (Map.Entry<Credential, Long> e : expiries.entrySet()) {
      Long deposit = deposits.get(e.getKey());
      if (deposit == null) {
        throw new UnsupportedOperationException(
            "registered DRep without a held deposit: " + HEX.formatHex(e.getKey().hash()));
      }
      Set<Credential> delegators = delegatorsOf.apply(e.getKey());
      views.put(
          e.getKey(),
          new DRepStateView(
              e.getValue(),
              anchors.get(e.getKey()),
              deposit,
              delegators == null ? List.of() : List.copyOf(delegators)));
    }
    return views;
  }

  /**
   * {@code DRepState} as {@code [expiry, anchor, deposit, [delegators]]}, the anchor under the
   * default {@code StrictMaybe} instance (absent = {@code 80}, present = {@code 81} + the item).
   */
  static void writeDRepState(CborWriter w, DRepStateView view) {
    w.writeArrayHeader(4).writeUInt(view.expiry());
    writeMaybeItem(w, view.anchorCbor());
    w.writeUInt(view.deposit());
    List<Credential> sorted = new ArrayList<>(view.delegators());
    sorted.sort(SCRIPT_FIRST);
    // Delegators ride the tag-258 set instance (like every CBOR Set on the wire).
    List<byte[]> delegatorItems = new ArrayList<>(sorted.size());
    for (Credential delegator : sorted) {
      CborWriter one = new CborWriter();
      writeCredential(one, delegator);
      delegatorItems.add(one.toByteArray());
    }
    writeSet258(w, delegatorItems);
  }

  /**
   * {@code CommitteeAuthorization}: {@code [0, hotCredential]} or {@code [1, anchor]}, the
   * anchor under the default {@code StrictMaybe} instance (absent = {@code 80}, present = {@code
   * 81} + the item).
   */
  static void writeCommitteeAuthorization(CborWriter w, CommitteeAuth auth) {
    if (auth instanceof CommitteeAuth.Hot hot) {
      w.writeArrayHeader(2).writeUInt(0);
      writeCredential(w, hot.hot());
    } else if (auth instanceof CommitteeAuth.Resigned resigned) {
      w.writeArrayHeader(2).writeUInt(1);
      writeMaybeItem(w, resigned.anchorCbor());
    } else {
      throw new IllegalArgumentException("unknown committee authorization: " + auth);
    }
  }

  /**
   * {@code VState = [vsDReps, vsCommitteeState, vsNumDormantEpochs]} (cardano-ledger {@code
   * a8202cd7f3} {@code Conway/State/VState.hs:101-106}): the DRep map, the sparse authorization
   * map ({@code CommitteeState} newtype over {@code Map cold → CommitteeAuthorization}), and the
   * dormant-epoch counter. Both maps sort script-first; either may be empty.
   */
  static byte[] encodeVState(
      Map<Credential, DRepStateView> dreps,
      Map<Credential, CommitteeAuth> committee,
      long dormantEpochs) {
    List<Credential> drepKeys = new ArrayList<>(dreps.keySet());
    drepKeys.sort(SCRIPT_FIRST);
    List<Credential> coldKeys = new ArrayList<>(committee.keySet());
    coldKeys.sort(SCRIPT_FIRST);
    CborWriter w = new CborWriter().writeArrayHeader(3);
    writeMapHeader(w, drepKeys.size());
    for (Credential key : drepKeys) {
      writeCredential(w, key);
      writeDRepState(w, dreps.get(key));
    }
    finishMap(w, drepKeys.size());
    writeMapHeader(w, coldKeys.size());
    for (Credential cold : coldKeys) {
      writeCredential(w, cold);
      writeCommitteeAuthorization(w, committee.get(cold));
    }
    finishMap(w, coldKeys.size());
    w.writeUInt(dormantEpochs);
    return w.toByteArray();
  }

  // ---- SnapShots --------------------------------------------------------------------

  /**
   * One {@code ActiveStake} entry: {@code StakeWithDelegation = [stake, poolId]} (cardano-ledger
   * {@code a8202cd7f3} {@code State/Stake.hs:104-116}). The stake is non-zero upstream ({@code
   * NonZero (CompactForm Coin)}); zeros are already absent from bean's resolved map (gate 9).
   */
  record StakeWithDelegationView(long stake, byte[] poolId) {}

  /**
   * One {@code StakePoolSnapShot} (cardano-ledger {@code a8202cd7f3} {@code
   * State/SnapShots.hs:163-184, :259-271}): {@code [stake, ratio, selfOwners, selfOwnersStake,
   * vrf, bls, pledge, cost, margin, numDelegators, accountId]}. The ratio is the reduced {@code
   * poolStake %. totalActive} — the caller reduces (the dispatcher via gcd); the account id is
   * the bare credential (unlike the address in the registration params).
   *
   * @param selfOwners the self-delegated owner hashes in any order (sorted here unsigned)
   * @param blsOrNull the {@code BlsKey} item bytes as registered, or null for no BLS key
   *     (default {@code StrictMaybe}: absent = {@code 80}, present = {@code 81} + the item)
   */
  record StakePoolSnapShotView(
      long stake,
      long ratioNum,
      long ratioDen,
      List<byte[]> selfOwners,
      long selfOwnersStake,
      byte[] vrf,
      byte[] blsOrNull,
      long pledge,
      long cost,
      long marginNum,
      long marginDen,
      long numDelegators,
      Credential accountId,
      List<Credential> owners,
      byte[] relaysVerbatim,
      byte[] metadataVerbatim) {
    StakePoolSnapShotView {
      selfOwners = List.copyOf(selfOwners);
      owners = List.copyOf(owners);
    }
  }

  /**
   * {@code SnapShot = [ActiveStake, StakePoolsSnapShot]} (cardano-ledger {@code a8202cd7f3}
   * {@code State/SnapShots.hs:310-316}): the 2-field form — {@code ssTotalActiveStake} is
   * deliberately not serialised. Credentials sort script-first, pool ids unsigned.
   */
  static byte[] encodeSnapShot(
      Map<Credential, StakeWithDelegationView> active,
      Map<byte[], StakePoolSnapShotView> pools) {
    List<Credential> creds = new ArrayList<>(active.keySet());
    creds.sort(SCRIPT_FIRST);
    List<byte[]> poolIds = new ArrayList<>(pools.keySet());
    poolIds.sort(DebugEpochStateEncoder::compareUnsigned);
    CborWriter w = new CborWriter().writeArrayHeader(2);
    writeMapHeader(w, creds.size());
    for (Credential cred : creds) {
      StakeWithDelegationView v = active.get(cred);
      if (v.stake() <= 0) {
        throw new IllegalArgumentException("ActiveStake holds no zero stake");
      }
      writeCredential(w, cred);
      w.writeArrayHeader(2).writeUInt(v.stake()).writeBytes(v.poolId());
    }
    finishMap(w, creds.size());
    writeMapHeader(w, poolIds.size());
    for (byte[] poolId : poolIds) {
      StakePoolSnapShotView v = pools.get(poolId);
      w.writeBytes(poolId);
      w.writeArrayHeader(11)
          .writeUInt(v.stake());
      writeUnitInterval(w, v.ratioNum(), v.ratioDen());
      List<byte[]> owners = new ArrayList<>(v.selfOwners());
      owners.sort(DebugEpochStateEncoder::compareUnsigned);
      // Self-owners ride the tag-258 set instance (like every CBOR Set on the wire).
      List<byte[]> ownerItems = new ArrayList<>(owners.size());
      for (byte[] owner : owners) {
        ownerItems.add(new CborWriter().writeBytes(owner).toByteArray());
      }
      writeSet258(w, ownerItems);
      w.writeUInt(v.selfOwnersStake())
          .writeBytes(v.vrf());
      writeMaybeItem(w, v.blsOrNull());
      w.writeUInt(v.pledge())
          .writeUInt(v.cost());
      writeUnitInterval(w, v.marginNum(), v.marginDen());
      w.writeUInt(v.numDelegators());
      writeCredential(w, v.accountId());
    }
    finishMap(w, poolIds.size());
    return w.toByteArray();
  }

  /**
   * {@code SnapShot = [stake, delegations, poolParams]} at ledger-core 1.17 (the shape
   * cardano-cli 10.11 decodes; {@code State/SnapShots.hs} {@code encCBOR SnapShot}): the stake
   * map is credential → bare coin (no pool id — the Dijkstra {@code [stake, poolId]} pair
   * breaks the decode with {@code expected word}), the delegations map is credential → pool
   * id, and the pool map carries the flat 9-field {@code StakePoolParams} rows (no BLS slot,
   * no stake/ratio/delegator columns). Credentials sort script-first, pool ids unsigned —
   * same order convention as the Dijkstra writer.
   *
   * @param active the non-zero delegated stake (keys also feed the stake map; the pool id in
   *     each value is ignored here and read from {@code delegations} instead)
   * @param delegations the full credential → pool-id delegation map (including zero-stake
   *     entries, which carry no stake row but still delegate)
   * @param pools the snapshot pool rows keyed by pool id
   * @param networkId the node's network (for the reward-account address bytes)
   */
  static byte[] encodeSnapShotConway(
      Map<Credential, StakeWithDelegationView> active,
      Map<Credential, byte[]> delegations,
      Map<byte[], StakePoolSnapShotView> pools,
      int networkId) {
    List<Credential> stakeCreds = new ArrayList<>(active.keySet());
    stakeCreds.sort(SCRIPT_FIRST);
    List<Credential> delegCreds = new ArrayList<>(delegations.keySet());
    delegCreds.sort(SCRIPT_FIRST);
    List<byte[]> poolIds = new ArrayList<>(pools.keySet());
    poolIds.sort(DebugEpochStateEncoder::compareUnsigned);
    CborWriter w = new CborWriter().writeArrayHeader(3);
    writeMapHeader(w, stakeCreds.size());
    for (Credential cred : stakeCreds) {
      writeCredential(w, cred);
      w.writeUInt(active.get(cred).stake());
    }
    finishMap(w, stakeCreds.size());
    writeMapHeader(w, delegCreds.size());
    for (Credential cred : delegCreds) {
      writeCredential(w, cred);
      w.writeBytes(delegations.get(cred));
    }
    finishMap(w, delegCreds.size());
    writeMapHeader(w, poolIds.size());
    for (byte[] poolId : poolIds) {
      StakePoolSnapShotView v = pools.get(poolId);
      w.writeBytes(poolId);
      writeStakePoolParams(
          w,
          poolId,
          v.vrf(),
          null,
          false,
          v.pledge(),
          v.cost(),
          v.marginNum(),
          v.marginDen(),
          v.accountId(),
          networkId,
          v.owners(),
          v.relaysVerbatim(),
          v.metadataVerbatim());
    }
    finishMap(w, poolIds.size());
    return w.toByteArray();
  }

  /**
   * One {@code LeiosSeat = [weight, key]} (cardano-ledger prototype {@code 9df9f98} {@code
   * Binary/Encoding/EncCBOR.hs:487-493}): the seat weight is the pool's snapshot ratio (tag 30
   * {@code [num, den]}), and the key rides the default {@code StrictMaybe} instance (absent =
   * {@code 80}, present = {@code 81} + the 96-byte BLS verification key as a byte string —
   * seats never carry proofs of possession).
   *
   * @param verificationKeyOrNull the raw 96-byte BLS verification key, or null for keyless
   */
  record LeiosSeatView(long weightNum, long weightDen, byte[] verificationKeyOrNull) {
    LeiosSeatView {
      if (verificationKeyOrNull != null && verificationKeyOrNull.length != 96) {
        throw new IllegalArgumentException("Leios seat key must be 96 bytes");
      }
    }
  }

  /** Writes one {@code LeiosSeat} (see {@link LeiosSeatView}). */
  static void writeLeiosSeat(CborWriter w, LeiosSeatView seat) {
    w.writeArrayHeader(2);
    writeUnitInterval(w, seat.weightNum(), seat.weightDen());
    byte[] key = seat.verificationKeyOrNull();
    if (key == null) {
      w.writeArrayHeader(0);
    } else {
      w.writeArrayHeader(1).writeBytes(key);
    }
  }

  /**
   * {@code MarkSnapShot = [snapShot, epochNo, leiosCommitteeSize, leiosMaxKeyAge]} (cardano-ledger
   * prototype {@code 9df9f98} {@code State/SnapShots.hs:414-428}): the pool distribution and the
   * Leios committee are deliberately not serialised (both derive from the snapshot). The epoch is
   * the boundary the mark was frozen at; the size is {@code ppLeiosCommitteeSize} as enacted at
   * that boundary; the age bound derives from the immutable genesis KES constants.
   *
   * @param snapshot the {@code SnapShot} item bytes (already encoded)
   */
  static byte[] encodeMarkSnapShot(byte[] snapshot, long epochNo, long committeeSize, long maxKeyAge) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(snapshot)
        .writeUInt(epochNo)
        .writeUInt(committeeSize)
        .writeUInt(maxKeyAge)
        .toByteArray();
  }

  /**
   * {@code SetSnapShot = [snapShot, leiosCommittee]} (cardano-ledger prototype {@code 9df9f98}
   * {@code State/SnapShots.hs:485-494}): the pool distribution is deliberately not serialised
   * (it derives from the snapshot). The committee is the seat list ({@code EncCBOR
   * LeiosCommittee = encCBOR . toList}: the variable-length list convention, indefinite past 23
   * seats), already in seat-index order.
   *
   * @param snapshot the {@code SnapShot} item bytes (already encoded)
   * @param seats the committee seats in index order
   */
  static byte[] encodeSetSnapShot(byte[] snapshot, List<LeiosSeatView> seats) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeEncoded(snapshot);
    writeSeqHeader(w, seats.size());
    for (LeiosSeatView seat : seats) {
      writeLeiosSeat(w, seat);
    }
    finishSeq(w, seats.size());
    return w.toByteArray();
  }

  /**
   * {@code GoSnapShot = [snapShot]} (cardano-ledger prototype {@code 9df9f98} {@code
   * State/SnapShots.hs:523-525}).
   *
   * @param snapshot the {@code SnapShot} item bytes (already encoded)
   */
  static byte[] encodeGoSnapShot(byte[] snapshot) {
    return new CborWriter().writeArrayHeader(1).writeEncoded(snapshot).toByteArray();
  }

  /**
   * One keyed seat's inputs: the pool's frozen 96-byte BLS verification key with its
   * freeze-relative registration epoch. The seat honours the key while {@code committeeEpoch -
   * stamp < maxKeyAge} (upstream {@code selectLeiosCommittee}); an older key seats keyless.
   */
  record SeatKey(byte[] vk, long stamp) {}

  /**
   * The set snapshot's Leios committee over frozen snapshot rows, for the all-keyless case
   * (cardano-ledger prototype {@code 9df9f98} {@code State/SnapShots.hs:545-556} {@code
   * mkSetSnapShot} + {@code State/LeiosCommittee.hs:62-101} {@code selectLeiosCommittee}): seat
   * the {@code min(size, n)} highest-stake pools, largest first, ties by ascending pool id. Every
   * seat is keyless. The weight is the row's own reduced ratio (no recomputation).
   *
   * @param pools the set snapshot's pool rows, in any order (sorted here stake-desc, pool-id-asc)
   * @param size the captured committee size (seats seated)
   * @return the seats in index order
   */
  static List<LeiosSeatView> selectSnapshotSeats(
      Map<byte[], StakePoolSnapShotView> pools, long size) {
    return selectSnapshotSeats(pools, size, Map.of(), 0L, 0L);
  }

  /**
   * As above with keyed seats (R4/C): {@code seatKeys} carries the frozen verification key and
   * registration epoch for the keyed pools (pool id hex → key + stamp); a seated pool whose row
   * carries a key but has no entry refuses (fail-closed: an un-aged key cannot be seated
   * exactly). A keyed row whose key is still honoured seats with it, an aged-out key seats
   * keyless — the pool stays seated either way, upstream {@code honouredKey}.
   *
   * @param committeeEpoch the epoch the committee is selected for (the serve epoch): the key's
   *     age is judged against it
   * @param maxKeyAge the key-age bound in epochs
   */
  static List<LeiosSeatView> selectSnapshotSeats(
      Map<byte[], StakePoolSnapShotView> pools,
      long size,
      Map<String, SeatKey> seatKeys,
      long committeeEpoch,
      long maxKeyAge) {
    return selectSnapshotSeats(pools, size, seatKeys, committeeEpoch, maxKeyAge, false);
  }

  /**
   * As {@link #selectSnapshotSeats(Map, long, Map, long, long)} with the candidate set gated:
   * under the released 12.0.0 rule (cardano-ledger #6381, {@code V12_0}) the committee is selected
   * from the {@code PoolDistr}, so a pool with {@code numDelegators == 0} is NOT a candidate at
   * all and must not take a seat above a delegated pool; below {@code V12_0} (W51A and earlier)
   * every frozen pool, zero delegators included, is a candidate.
   *
   * @param excludeZeroDelegatorPools {@code true} under {@code V12_0}
   */
  static List<LeiosSeatView> selectSnapshotSeats(
      Map<byte[], StakePoolSnapShotView> pools,
      long size,
      Map<String, SeatKey> seatKeys,
      long committeeEpoch,
      long maxKeyAge,
      boolean excludeZeroDelegatorPools) {
    if (size < 0) {
      throw new IllegalArgumentException("committee size must not be negative: " + size);
    }
    List<Map.Entry<byte[], StakePoolSnapShotView>> rows = new ArrayList<>(pools.entrySet());
    if (excludeZeroDelegatorPools) {
      rows.removeIf(row -> row.getValue().numDelegators() <= 0);
    }
    rows.sort(
        (a, b) -> {
          int byStake = Long.compare(b.getValue().stake(), a.getValue().stake());
          return byStake != 0
              ? byStake
              : compareUnsigned(a.getKey(), b.getKey());
        });
    int seated = (int) Math.min(size, rows.size());
    List<LeiosSeatView> seats = new ArrayList<>(seated);
    for (int i = 0; i < seated; i++) {
      StakePoolSnapShotView v = rows.get(i).getValue();
      byte[] vk = null;
      if (v.blsOrNull() != null) {
        SeatKey key =
            seatKeys.get(HexFormat.of().formatHex(rows.get(i).getKey()));
        if (key == null) {
          throw new IllegalArgumentException(
              "keyed pool has no retained registration epoch for its seat");
        }
        if (committeeEpoch - key.stamp() < maxKeyAge) {
          vk = key.vk();
        }
      }
      seats.add(new LeiosSeatView(v.ratioNum(), v.ratioDen(), vk));
    }
    return List.copyOf(seats);
  }

  /**
   * {@code SnapShots = [ssStakeMark, ssStakeSet, ssStakeGo, ssFee]} (cardano-ledger prototype
   * {@code 9df9f98} {@code State/SnapShots.hs:580-587}): the redundant {@code
   * ssStakeMarkPoolDistr} is deliberately not serialised (it is the F1 query value, served
   * separately). On Dijkstra each position carries its wrapper ({@link #encodeMarkSnapShot},
   * {@link #encodeSetSnapShot}, {@link #encodeGoSnapShot}); on Conway each is the bare {@code
   * SnapShot} item.
   *
   * @param mark the mark/set/go item bytes for this era (already encoded)
   */
  static byte[] encodeSnapShots(byte[] mark, byte[] set, byte[] go, long fee) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(mark)
        .writeEncoded(set)
        .writeEncoded(go)
        .writeUInt(fee)
        .toByteArray();
  }

  // ---- GovState: EnactState -----------------------------------------------------------

  /**
   * One {@code GovActionId = [transaction_id, gov_action_index]} (cardano-ledger {@code
   * a8202cd7f3} {@code Governance/Procedures.hs} via {@code GovPurposeId}'s newtype instance).
   */
  record GovActionIdView(byte[] txId, long index) {
    GovActionIdView {
      if (txId.length != 32) {
        throw new IllegalArgumentException("GovActionId txId must be 32 bytes");
      }
    }
  }

  /** Writes one {@code GovActionId} item. */
  static void writeGovActionId(CborWriter w, GovActionIdView id) {
    w.writeArrayHeader(2).writeBytes(id.txId()).writeUInt(id.index());
  }

  /**
   * The four chained parent ids ({@code GovRelation StrictMaybe}, cardano-ledger {@code
   * a8202cd7f3} {@code Governance/Procedures.hs:789-797}): {@code [pparamUpdate, hardFork,
   * committee, constitution]} — note the wire order differs from bean's {@code GovRelation}
   * record order (committee, constitution, hardFork, pparams). Each slot is absent = {@code 80}
   * or present = {@code 81} + the id item (default {@code StrictMaybe} instance).
   */
  record GovRelationView(
      Optional<GovActionIdView> pparams,
      Optional<GovActionIdView> hardFork,
      Optional<GovActionIdView> committee,
      Optional<GovActionIdView> constitution) {}

  /** Writes one {@code GovRelation StrictMaybe} (see {@link GovRelationView}). */
  static void writeGovRelation(CborWriter w, GovRelationView relation) {
    w.writeArrayHeader(4);
    for (Optional<GovActionIdView> slot :
        List.of(relation.pparams(), relation.hardFork(), relation.committee(), relation.constitution())) {
      if (slot.isPresent()) {
        w.writeArrayHeader(1);
        writeGovActionId(w, slot.orElseThrow());
      } else {
        w.writeArrayHeader(0);
      }
    }
  }

  /**
   * One {@code Committee era = [members, threshold]} (cardano-ledger {@code a8202cd7f3} {@code
   * Governance/Procedures.hs:605-640}): the seated cold credentials to their expiry epochs, and
   * the threshold as tag 30. A null view is no committee ({@code SNothing} = {@code 80}).
   *
   * @param members the seated members in any order (sorted here script-first)
   */
  record CommitteeStateView(Map<Credential, Long> members, long thresholdNum, long thresholdDen) {}

  /** Writes one {@code Committee era}, or {@code 80} for no committee. */
  static void writeCommittee(CborWriter w, CommitteeStateView committeeOrNull) {
    if (committeeOrNull == null) {
      w.writeArrayHeader(0);
      return;
    }
    // The committee rides the default StrictMaybe instance (absent = 80, present = 81 + the
    // [members, threshold] pair) — cardano-ledger a8202cd7f3 Governance.hs:245.
    w.writeArrayHeader(1);
    List<Credential> members = new ArrayList<>(committeeOrNull.members().keySet());
    members.sort(SCRIPT_FIRST);
    w.writeArrayHeader(2);
    writeMapHeader(w, members.size());
    for (Credential cold : members) {
      writeCredential(w, cold);
      w.writeUInt(committeeOrNull.members().get(cold));
    }
    finishMap(w, members.size());
    writeUnitInterval(w, committeeOrNull.thresholdNum(), committeeOrNull.thresholdDen());
  }

  /**
   * One {@code Constitution era = [anchor, guardrailsScript]} (cardano-ledger {@code a8202cd7f3}
   * {@code Governance/Procedures.hs:1048-1053}): the anchor rides verbatim, and the guardrails
   * script hash rides bare or as {@code f6} ({@code encodeNullStrictMaybe} — NOT the default
   * instance).
   *
   * @param anchorCbor the verbatim {@code [url, dataHash]} anchor item bytes
   * @param scriptHashOrNull the 28-byte guardrails script hash, or null for none
   */
  record ConstitutionView(byte[] anchorCbor, byte[] scriptHashOrNull) {
    ConstitutionView {
      if (scriptHashOrNull != null && scriptHashOrNull.length != 28) {
        throw new IllegalArgumentException("guardrails script hash must be 28 bytes");
      }
    }
  }

  /** Writes one {@code Constitution era} (see {@link ConstitutionView}). */
  static void writeConstitution(CborWriter w, ConstitutionView constitution) {
    w.writeArrayHeader(2);
    w.writeEncoded(constitution.anchorCbor());
    if (constitution.scriptHashOrNull() == null) {
      w.writeNull();
    } else {
      w.writeBytes(constitution.scriptHashOrNull());
    }
  }

  /**
   * {@code EnactState = [committee, constitution, curPParams, prevPParams, treasury, withdrawals,
   * prevGovActionIds]} (cardano-ledger {@code a8202cd7f3} {@code Governance/Internal.hs:229-237}).
   * The committee slot is default-{@code StrictMaybe} ({@code 80}/{@code 81}); both pparams are
   * the verbatim era-form blobs (gate 11 + R1); withdrawals sort script-first.
   */
  static byte[] encodeEnactState(
      CommitteeStateView committeeOrNull,
      ConstitutionView constitution,
      byte[] curPParams,
      byte[] prevPParams,
      long treasury,
      Map<Credential, Long> withdrawals,
      GovRelationView prevGovActionIds) {
    CborWriter w = new CborWriter().writeArrayHeader(7);
    writeCommittee(w, committeeOrNull);
    writeConstitution(w, constitution);
    w.writeEncoded(curPParams);
    w.writeEncoded(prevPParams);
    w.writeUInt(treasury);
    List<Credential> creditors = new ArrayList<>(withdrawals.keySet());
    creditors.sort(SCRIPT_FIRST);
    writeMapHeader(w, creditors.size());
    for (Credential creditor : creditors) {
      writeCredential(w, creditor);
      w.writeUInt(withdrawals.get(creditor));
    }
    finishMap(w, creditors.size());
    writeGovRelation(w, prevGovActionIds);
    return w.toByteArray();
  }

  // ---- NonMyopic --------------------------------------------------------------------

  /**
   * {@code NonMyopic = [likelihoods, rewardPot]} (cardano-ledger {@code a8202cd7f3} {@code
   * PoolRank.hs:231-250}): pool ids to their {@code Likelihood = StrictSeq LogWeight}, each
   * weight a 32-bit float (cborg {@code encodeFloat} is always {@code 0xFA}; see {@link
   * com.zw3rk.bean.cbor.CborWriter#writeFloat}). Pool ids sort unsigned.
   *
   * <p>The likelihood <em>values</em> are a pending pure port, not held inputs: upstream they
   * come out of the reward pulser ({@code PulsingReward.hs:240-330} {@code completeRupd}, via
   * {@code updateNonMyopic} decaying the previous history by 0.9 against the new per-pool
   * performance from {@code BlocksMade} + stake). The dispatcher must supply the finished
   * sequence per pool; an absent computation refuses at the dispatcher, never zero-fills here.
   *
   * @param likelihoods the finished per-pool log-weight sequences, in any order
   * @param rewardPot the reward pot in lovelace
   */
  static byte[] encodeNonMyopic(Map<byte[], List<Float>> likelihoods, long rewardPot) {
    List<byte[]> pools = new ArrayList<>(likelihoods.keySet());
    pools.sort(DebugEpochStateEncoder::compareUnsigned);
    CborWriter w = new CborWriter().writeArrayHeader(2);
    writeMapHeader(w, pools.size());
    for (byte[] pool : pools) {
      List<Float> weights = likelihoods.get(pool);
      w.writeBytes(pool);
      writeSeqHeader(w, weights.size());
      for (float weight : weights) {
        w.writeFloat(weight);
      }
      finishSeq(w, weights.size());
    }
    finishMap(w, pools.size());
    w.writeUInt(rewardPot);
    return w.toByteArray();
  }

  // ---- GovState: proposals, pulser, ratify --------------------------------------------

  /**
   * Haskell {@code Ord} for {@code DRep} (cardano-ledger {@code a8202cd7f3} {@code DRep.hs:67-71},
   * derived: {@code DRepKeyHash < DRepScriptHash < DRepAlwaysAbstain < DRepAlwaysNoConfidence}).
   * Note credentialed key-hashes sort before script-hashes here — the opposite of {@link
   * #SCRIPT_FIRST} for bare credentials.
   */
  static final Comparator<DelegationCerts.DRep> DREP_ORDER =
      (a, b) -> {
        int rankA = drepRank(a);
        int rankB = drepRank(b);
        if (rankA != rankB) {
          return Integer.compare(rankA, rankB);
        }
        if (a instanceof DelegationCerts.DRep.Credentialed ca
            && b instanceof DelegationCerts.DRep.Credentialed cb) {
          Credential x = ca.credential();
          Credential y = cb.credential();
          if (x.isScript() != y.isScript()) {
            return x.isScript() ? 1 : -1;
          }
          return compareUnsigned(x.hash(), y.hash());
        }
        return 0;
      };

  private static int drepRank(DelegationCerts.DRep drep) {
    if (drep instanceof DelegationCerts.DRep.Credentialed credentialed) {
      return credentialed.credential().isScript() ? 1 : 0;
    } else if (drep instanceof DelegationCerts.DRep.Abstain) {
      return 2;
    } else if (drep instanceof DelegationCerts.DRep.NoConfidence) {
      return 3;
    } else {
      throw new IllegalArgumentException("unknown DRep target: " + drep);
    }
  }

  /**
   * The variable-length list convention (cardano-ledger {@code a8202cd7f3} {@code
   * Binary/Encoding/Encoder.hs:458-467} {@code variableListLenEncoding}): a definite array at 23
   * or fewer items, otherwise indefinite with a break. Shared by sequences, sets (after their
   * tag) and maps.
   */
  static void writeSeqHeader(CborWriter w, long size) {
    if (size <= 23) {
      w.writeArrayHeader(size);
    } else {
      w.beginIndefiniteArray();
    }
  }

  /** Closes a {@link #writeSeqHeader} sequence (break only for the indefinite form). */
  static void finishSeq(CborWriter w, long size) {
    if (size > 23) {
      w.writeBreak();
    }
  }

  /**
   * The variable-length map convention both {@code encodeMap} and {@code encodeVMap} share
   * (cardano-ledger prototype {@code 9df9f98} {@code Binary/Encoding/Encoder.hs:433-438}
   * {@code variableMapLenEncoding}): a definite map at 23 or fewer pairs, otherwise indefinite
   * with a break. The threshold is version-independent from v2 up, so it holds for Conway (v9)
   * and Dijkstra (v12) alike.
   */
  static void writeMapHeader(CborWriter w, long size) {
    if (size <= 23) {
      w.writeMapHeader(size);
    } else {
      w.beginIndefiniteMap();
    }
  }

  /** Closes a {@link #writeMapHeader(CborWriter, long)} map (break only for the indefinite form). */
  static void finishMap(CborWriter w, long size) {
    if (size > 23) {
      w.writeBreak();
    }
  }

  /**
   * A {@code Set} at Conway and above (cardano-ledger {@code a8202cd7f3} {@code
   * Binary/Encoding/Encoder.hs:479-491} {@code encodeSet}: tag 258 + the variable-length form).
   *
   * @param items the already-encoded items in set order (sorted by the caller)
   */
  static void writeSet258(CborWriter w, List<byte[]> items) {
    w.writeTag(258);
    writeSeqHeader(w, items.size());
    for (byte[] item : items) {
      w.writeEncoded(item);
    }
    finishSeq(w, items.size());
  }

  /**
   * {@code FuturePParams} (cardano-ledger {@code a8202cd7f3} {@code State/Governance.hs:150-155}):
   * {@code [0]} no update, {@code [1, pparams]} a definite update, {@code [2, maybePparams]} a
   * potential one where the inner maybe is the DEFAULT instance ({@code 80}/{@code 81}).
   */
  sealed interface FuturePParamsView
      permits FuturePParamsView.NoUpdate, FuturePParamsView.Definite, FuturePParamsView.Potential {
    /** No update expected at the next boundary. */
    record NoUpdate() implements FuturePParamsView {}

    /** The pparams that will definitely be adopted at the next boundary (verbatim blob). */
    record Definite(byte[] pparams) implements FuturePParamsView {}

    /**
     * A potential update: the blob, or null when no candidate is held (upstream {@code Nothing}
     * = {@code 80}).
     */
    record Potential(byte[] pparamsOrNull) implements FuturePParamsView {}
  }

  /** Writes one {@code FuturePParams} (see {@link FuturePParamsView}). */
  static void writeFuturePParams(CborWriter w, FuturePParamsView future) {
    if (future instanceof FuturePParamsView.NoUpdate) {
      w.writeArrayHeader(1).writeUInt(0);
    } else if (future instanceof FuturePParamsView.Definite definite) {
      w.writeArrayHeader(2).writeUInt(1);
      w.writeEncoded(definite.pparams());
    } else if (future instanceof FuturePParamsView.Potential potential) {
      w.writeArrayHeader(2).writeUInt(2);
      writeMaybeItem(w, potential.pparamsOrNull());
    } else {
      throw new IllegalArgumentException("unknown future pparams: " + future);
    }
  }

  /**
   * {@code Proposals} as the encoded pair (cardano-ledger {@code a8202cd7f3} {@code
   * Governance/Proposals.hs:385-388}: {@code encCBOR (roots, pProps)}): the root relation, then
   * the ordered {@code GovActionState} items ({@code OMap} encodes as a strict sequence, {@code
   * Data/OMap/Strict.hs:423-424}).
   *
   * @param gasItems the {@code GovActionState} items in proposal order: snapshot-predating ones
   *     verbatim, followed ones via {@code StakingQueryCodec.encodeGovActionState}
   */
  static void writeProposals(
      CborWriter w, GovRelationView roots, List<byte[]> gasItems) {
    w.writeArrayHeader(2);
    writeGovRelation(w, roots);
    writeSeqHeader(w, gasItems.size());
    for (byte[] gas : gasItems) {
      w.writeEncoded(gas);
    }
    finishSeq(w, gasItems.size());
  }

  /**
   * {@code PulsingSnapshot = [proposals, drepDistr, drepState, poolDistr]} (cardano-ledger {@code
   * a8202cd7f3} {@code Governance/DRepPulser.hs:147-154}): the proposal items in order, the DRep
   * stake distribution keyed in {@code DRep} order, the registered DRep states, and the pool
   * stake distribution keyed unsigned.
   */
  static byte[] encodePulsingSnapshot(
      List<byte[]> proposals,
      Map<DelegationCerts.DRep, Long> drepDistr,
      Map<Credential, DRepStateView> drepState,
      Map<byte[], Long> poolDistr) {
    CborWriter w = new CborWriter().writeArrayHeader(4);
    writeSeqHeader(w, proposals.size());
    for (byte[] gas : proposals) {
      w.writeEncoded(gas);
    }
    finishSeq(w, proposals.size());
    List<DelegationCerts.DRep> dreps = new ArrayList<>(drepDistr.keySet());
    dreps.sort(DREP_ORDER);
    writeMapHeader(w, dreps.size());
    for (DelegationCerts.DRep drep : dreps) {
      writeDRep(w, drep);
      w.writeUInt(drepDistr.get(drep));
    }
    finishMap(w, dreps.size());
    List<Credential> keys = new ArrayList<>(drepState.keySet());
    keys.sort(SCRIPT_FIRST);
    writeMapHeader(w, keys.size());
    for (Credential key : keys) {
      writeCredential(w, key);
      writeDRepState(w, drepState.get(key));
    }
    finishMap(w, keys.size());
    List<byte[]> pools = new ArrayList<>(poolDistr.keySet());
    pools.sort(DebugEpochStateEncoder::compareUnsigned);
    writeMapHeader(w, pools.size());
    for (byte[] pool : pools) {
      w.writeBytes(pool);
      w.writeUInt(poolDistr.get(pool));
    }
    finishMap(w, pools.size());
    return w.toByteArray();
  }

  /**
   * {@code RatifyState = [enactState, enacted, expired, delayed]} (cardano-ledger {@code
   * a8202cd7f3} {@code Governance/Internal.hs:664-672}): the enact-state bytes, the to-be-enacted
   * proposal items in order, the expired ids as a tag-258 set ordered by {@code (txId, index)},
   * and the delayed flag.
   */
  static byte[] encodeRatifyState(
      byte[] enactState,
      List<byte[]> enacted,
      List<GovActionIdView> expired,
      boolean delayed) {
    CborWriter w = new CborWriter().writeArrayHeader(4);
    w.writeEncoded(enactState);
    writeSeqHeader(w, enacted.size());
    for (byte[] gas : enacted) {
      w.writeEncoded(gas);
    }
    finishSeq(w, enacted.size());
    List<GovActionIdView> sorted = new ArrayList<>(expired);
    sorted.sort(
        Comparator.comparing(GovActionIdView::txId, DebugEpochStateEncoder::compareUnsigned)
            .thenComparingLong(GovActionIdView::index));
    List<byte[]> items = new ArrayList<>();
    for (GovActionIdView id : sorted) {
      CborWriter one = new CborWriter();
      writeGovActionId(one, id);
      items.add(one.toByteArray());
    }
    writeSet258(w, items);
    w.writeBool(delayed);
    return w.toByteArray();
  }

  /**
   * {@code DRepPulsingState} is always the finished pair (cardano-ledger {@code a8202cd7f3}
   * {@code Governance/DRepPulser.hs:455-457}: even a pulsing state encodes {@code [snap,
   * ratifyState]} via {@code finishDRepPulser}).
   */
  static byte[] encodeDRepPulsingState(byte[] pulsingSnapshot, byte[] ratifyState) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeEncoded(pulsingSnapshot)
        .writeEncoded(ratifyState)
        .toByteArray();
  }

  /**
   * {@code ConwayGovState = [proposals, committee, constitution, curPParams, prevPParams,
   * futurePParams, dRepPulsingState]} (cardano-ledger {@code a8202cd7f3} {@code
   * Governance.hs:359-371}): the committee slot is default-{@code StrictMaybe} ({@code 80}/{@code
   * 81}).
   */
  static byte[] encodeConwayGovState(
      GovRelationView proposalRoots,
      List<byte[]> proposals,
      CommitteeStateView committeeOrNull,
      ConstitutionView constitution,
      byte[] curPParams,
      byte[] prevPParams,
      FuturePParamsView futurePParams,
      byte[] dRepPulsingState) {
    CborWriter w = new CborWriter().writeArrayHeader(7);
    writeProposals(w, proposalRoots, proposals);
    writeCommittee(w, committeeOrNull);
    writeConstitution(w, constitution);
    w.writeEncoded(curPParams);
    w.writeEncoded(prevPParams);
    writeFuturePParams(w, futurePParams);
    w.writeEncoded(dRepPulsingState);
    return w.toByteArray();
  }

  // ---- UTxOState, LedgerState, EpochState ----------------------------------------------

  /**
   * One {@code TxIn} for map ordering: Haskell derived {@code Ord} compares the transaction id
   * then the index (cardano-ledger {@code a8202cd7f3} {@code TxIn.hs:67-69}).
   */
  record TxInView(byte[] txId, int index) {
    TxInView {
      if (txId.length != 32) {
        throw new IllegalArgumentException("TxIn txId must be 32 bytes");
      }
      if (index < 0 || index > 0xFFFF) {
        throw new IllegalArgumentException("TxIn index must fit a Word16");
      }
    }
  }

  /** Haskell {@code Ord} for {@code TxIn}: transaction id bytes, then the index. */
  static final Comparator<TxInView> TXIN_ORDER =
      Comparator.comparing(TxInView::txId, DebugEpochStateEncoder::compareUnsigned)
          .thenComparingInt(TxInView::index);

  /**
   * Packs one {@code TxIn} as upstream stores it in the state map: {@code TxId} is a 32-byte hash
   * and {@code TxIx} a {@code Word16} (cardano-ledger {@code a8202cd7f3} {@code TxIn.hs:72-78}
   * via the newtype-derived {@code MemPack} instances — fixed big-endian words), and {@code
   * encodeMemPack} embeds the packed bytes as a CBOR byte string ({@code
   * Binary/Encoding.hs:108-109}).
   */
  static byte[] packTxIn(TxInView txIn) {
    byte[] packed = new byte[34];
    System.arraycopy(txIn.txId(), 0, packed, 0, 32);
    packed[32] = (byte) (txIn.index() >>> 8);
    packed[33] = (byte) txIn.index();
    return packed;
  }

  /**
   * Opens the UTxO map. Upstream uses {@code encodeMap} (the variable-length convention: definite
   * at 23 or fewer entries, indefinite otherwise); the caller supplies the exact entry count so
   * the small-map form matches too.
   */
  static void beginUtxoMap(CborWriter w, long size) {
    if (size < 0) {
      throw new IllegalArgumentException("UTxO size must be non-negative");
    }
    if (size <= 23) {
      w.writeMapHeader(size);
    } else {
      w.beginIndefiniteMap();
    }
  }

  /**
   * One UTxO entry: the packed key and value each ride as a byte string ({@code encodeMemPack}).
   * Entries must arrive in {@link #TXIN_ORDER} — the dispatcher's LSM iterator yields that order.
   */
  static void writeUtxoEntry(CborWriter w, byte[] txInPacked, byte[] txOutPacked) {
    w.writeBytes(txInPacked);
    w.writeBytes(txOutPacked);
  }

  /** Closes a {@link #beginUtxoMap} map (break only for the indefinite form). */
  static void finishUtxoMap(CborWriter w, long size) {
    if (size > 23) {
      w.writeBreak();
    }
  }

  /**
   * {@code ConwayInstantStake} is the bare credential→coin map (cardano-ledger {@code a8202cd7f3}
   * {@code Conway/State/Stake.hs:49-53}, derived {@code EncCBOR}), keys script-first.
   */
  static void writeInstantStake(CborWriter w, Map<Credential, Long> stake) {
    List<Credential> creds = new ArrayList<>(stake.keySet());
    creds.sort(SCRIPT_FIRST);
    writeMapHeader(w, creds.size());
    for (Credential cred : creds) {
      writeCredential(w, cred);
      w.writeUInt(stake.get(cred));
    }
    finishMap(w, creds.size());
  }

  /**
   * Opens a {@code UTxOState}: the 6-list header plus the UTxO map header (cardano-ledger {@code
   * a8202cd7f3} {@code Shelley/LedgerState/Types.hs:252-266}).
   */
  static void beginUtxoState(CborWriter w, long utxoSize) {
    w.writeArrayHeader(6);
    beginUtxoMap(w, utxoSize);
  }

  /**
   * Closes a {@code UTxOState} after its entries: deposited, fees, the gov-state bytes, instant
   * stake, donation.
   */
  static void finishUtxoState(
      CborWriter w,
      long utxoSize,
      long deposited,
      long fees,
      byte[] govState,
      Map<Credential, Long> instantStake,
      long donation) {
    finishUtxoMap(w, utxoSize);
    w.writeUInt(deposited);
    w.writeUInt(fees);
    w.writeEncoded(govState);
    writeInstantStake(w, instantStake);
    w.writeUInt(donation);
  }

  /**
   * The TxOut packing half is a pending pure port, not held bytes: upstream packs each output
   * with the 6-constructor compact form (cardano-ledger {@code a8202cd7f3} {@code
   * Babbage/TxOut.hs:168-196} {@code MemPack (BabbageTxOut era)}: tags 0–5 over the packed
   * address, value, datum and script). The nested instances to port with it are the packed
   * compact address, the packed {@code CompactForm Value} (coin + multiasset), the packed datum
   * and the packed era script. Until that port lands with its own byte-exact tests, the
   * dispatcher must refuse a tag-8 serve rather than re-encode outputs from the typed model.
   */

  /**
   * {@code ConwayCertState = [VState, PState, DState]} and {@code LedgerState = [CertState,
   * UTxOState]} (cardano-ledger {@code a8202cd7f3} {@code Conway/State/CertState.hs:142-147};
   * the ledger pair is the order bean's own snapshot walk uses).
   */
  static byte[] encodeLedgerState(byte[] vstate, byte[] pstate, byte[] dstate, byte[] utxoState) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(3)
        .writeEncoded(vstate)
        .writeEncoded(pstate)
        .writeEncoded(dstate)
        .writeEncoded(utxoState)
        .toByteArray();
  }

  /**
   * {@code EpochState = [ChainAccountState, LedgerState, SnapShots, NonMyopic]} (cardano-ledger
   * {@code a8202cd7f3} {@code Shelley/LedgerState/Types.hs:124-135}: the ledger state encodes
   * before the snapshots for better sharing).
   */
  static byte[] encodeEpochState(
      byte[] chainAccountState, byte[] ledgerState, byte[] snapshots, byte[] nonMyopic) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(chainAccountState)
        .writeEncoded(ledgerState)
        .writeEncoded(snapshots)
        .writeEncoded(nonMyopic)
        .toByteArray();
  }

  /**
   * {@code psRetiring}: pool-id hash → retirement epoch, sorted unsigned (cardano-ledger {@code
   * a8202cd7f3} {@code State/CertState.hs:243}).
   */
  static void writeRetiring(CborWriter w, Map<byte[], Long> retiring) {
    List<byte[]> pools = new ArrayList<>(retiring.keySet());
    pools.sort(DebugEpochStateEncoder::compareUnsigned);
    writeMapHeader(w, pools.size());
    for (byte[] pool : pools) {
      w.writeBytes(pool);
      w.writeUInt(retiring.get(pool));
    }
    finishMap(w, pools.size());
  }
}
