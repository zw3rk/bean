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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Relay;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The CBOR codecs for the N2C LocalStateQuery staking queries (n2c-staking-queries I1–I5) — the
 * query-argument decoders and the byte-exact result encoders for {@code GetStakePools} (16), {@code
 * GetFilteredDelegationsAndRewardAccounts} (10), {@code GetStakeDelegDeposits} (22), {@code
 * GetStakePoolParams} (17), {@code GetPoolState} (19), {@code GetStakeSnapshots} (20), {@code
 * GetStakeDistribution2} (37), {@code GetFilteredVoteDelegatees} (28) and {@code GetProposals}
 * (31).
 *
 * <p><b>Byte-exactness.</b> The cardano-ledger reply serialiser ({@code Encoder.encodeSet}/{@code
 * encodeMap}) at the modern serialisation version (≥ 2, what Conway NtC uses) emits a set/map as a
 * <em>definite-length</em> array/map when it holds ≤ 23 elements and an <em>indefinite-length</em>
 * one when it holds &gt; 23 — and emits no {@code 258} set tag (that tag is only used at the legacy
 * version &lt; 2). Keys are folded in Haskell {@code Ord} order, so this codec sorts before
 * encoding:
 *
 * <ul>
 *   <li>{@code KeyHash StakePool} (a 28-byte hash) — lexicographic by the (unsigned) hash bytes.
 *   <li>{@code Credential Staking} — derived {@code Ord} over {@code ScriptHashObj | KeyHashObj}:
 *       <em>all</em> script-hash credentials sort before <em>all</em> key-hash credentials, then by
 *       hash bytes. A credential encodes as {@code [0, b28]} (key) / {@code [1, b28]} (script).
 * </ul>
 *
 * <p>Decoders tolerate an optional leading {@code 258} set tag and both definite- and
 * indefinite-length arrays — what a {@code cardano-cli} may send — mirroring {@link UtxoCodec}.
 */
final class StakingQueryCodec {

  private StakingQueryCodec() {}

  /** Length threshold above which cardano-ledger switches to indefinite-length encoding (≥ 2). */
  private static final int LENGTH_THRESHOLD = 23;

  /** Unsigned lexicographic byte-array order — Haskell {@code Ord} over a hash. */
  private static final Comparator<byte[]> UNSIGNED_BYTES =
      (a, b) -> {
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
          int d = (a[i] & 0xff) - (b[i] & 0xff);
          if (d != 0) {
            return d;
          }
        }
        return a.length - b.length;
      };

  /**
   * Haskell {@code Ord (Credential kr)}: {@code ScriptHashObj} (constructor 0) precedes {@code
   * KeyHashObj} (constructor 1); within a constructor, by the (unsigned) 28-byte hash.
   */
  static final Comparator<Credential> CREDENTIAL_ORD =
      Comparator.comparing(Credential::isScript, Comparator.reverseOrder()) // script (true) first
          .thenComparing(Credential::hash, UNSIGNED_BYTES);

  // ---- query-argument decoders ------------------------------------------------------------------

  /**
   * Decode a {@code Set (Credential Staking)} query argument: an optional {@code 258} set tag, then
   * a (definite or indefinite) array of {@code [0|1, b28]} credentials.
   */
  static Set<Credential> decodeCredentialSet(byte[] cbor) {
    Set<Credential> creds = new LinkedHashSet<>();
    if (cbor == null) {
      return creds;
    }
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    if (r.peekMajorType() == 6) {
      r.readTag(); // 258 (set)
    }
    long n = r.readArrayHeader();
    boolean indef = n < 0;
    for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
      r.readArrayHeader(); // [credType, hash]
      long credType = r.readUInt(); // 0 = key hash, 1 = script hash
      byte[] hash = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
      creds.add(new Credential(credType == 1, hash));
    }
    return creds;
  }

  /**
   * Decode a {@code Set (KeyHash StakePool)} query argument: an optional {@code 258} set tag, then
   * a (definite or indefinite) array of 28-byte pool-id byte strings. Returns the ids as hex
   * strings (the {@link com.zw3rk.bean.ledger.conway.LedgerState} keys pools by hex).
   */
  static Set<String> decodePoolIdSet(byte[] cbor) {
    Set<String> ids = new LinkedHashSet<>();
    if (cbor == null) {
      return ids;
    }
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    if (r.peekMajorType() == 6) {
      r.readTag(); // 258 (set)
    }
    long n = r.readArrayHeader();
    boolean indef = n < 0;
    for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
      ids.add(
          java.util.HexFormat.of().formatHex(r.readByteString().toArray(ValueLayout.JAVA_BYTE)));
    }
    return ids;
  }

  /**
   * Decode a {@code Maybe (Set (KeyHash StakePool))} GetCBOR query argument (the {@code
   * GetPoolState}/{@code GetStakeSnapshots} filter): {@code null} → "all pools" (returns {@code
   * null}); a set → the filter (returns the hex ids). A leading {@code 258} set tag is tolerated.
   */
  static Set<String> decodeMaybePoolIdSet(byte[] cbor) {
    if (cbor == null) {
      return null;
    }
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    if (r.peekMajorType() == 7) {
      r.readNull(); // Nothing → all pools
      return null;
    }
    return decodePoolIdSet(cbor);
  }

  // ---- result encoders --------------------------------------------------------------------------

  /**
   * {@code GetStakePools} result = {@code Set (KeyHash StakePool)} — the registered pool key
   * hashes, each a 28-byte string, in unsigned lexicographic order.
   */
  static byte[] encodePoolKeyHashSet(Set<byte[]> poolKeyHashes) {
    List<byte[]> sorted = new ArrayList<>(poolKeyHashes);
    sorted.sort(UNSIGNED_BYTES);
    CborWriter w = new CborWriter();
    writeSetHeader(w, sorted.size());
    for (byte[] h : sorted) {
      w.writeBytes(h);
    }
    finishVarLen(w, sorted.size());
    return w.toByteArray();
  }

  /**
   * {@code GetFilteredDelegationsAndRewardAccounts} result = {@code [ map<credential, bytes28>,
   * map<credential, coin> ]} — the delegations map (cred → pool key hash) and the rewards map (cred
   * → reward balance), each keyed in credential {@code Ord} order. A cred appears in delegations
   * iff it delegates to a pool, and in rewards iff it is registered (cardano-ledger {@code
   * filterStakePoolDelegsAndRewards} domain-restricts to exactly those).
   */
  static byte[] encodeDelegationsAndRewards(
      Map<Credential, byte[]> delegations, Map<Credential, Long> rewards) {
    CborWriter w = new CborWriter().writeArrayHeader(2);
    writeCredentialMap(w, delegations, CborWriter::writeBytes);
    writeCredentialMap(w, rewards, CborWriter::writeUInt);
    return w.toByteArray();
  }

  /**
   * {@code GetStakeDelegDeposits} result = {@code map<credential, coin>} — the stake deposit per
   * registered credential, keyed in credential {@code Ord} order.
   */
  static byte[] encodeDeposits(Map<Credential, Long> deposits) {
    CborWriter w = new CborWriter();
    writeCredentialMap(w, deposits, CborWriter::writeUInt);
    return w.toByteArray();
  }

  /** Append a credential {@code [0|1, b28]} (key/script). */
  static void writeCredential(CborWriter w, Credential c) {
    w.writeArrayHeader(2).writeUInt(c.isScript() ? 1 : 0).writeBytes(c.hash());
  }

  // ---- I3: StakePoolParams (tag 17) + PoolState (tag 19, GetCBOR)
  // --------------------------------

  /**
   * A pool's full registration parameters in the shape the {@code StakePoolParams} wire encoder
   * needs: the 28-byte pool id (cold-key hash), its 32-byte VRF key hash, the reward-relevant
   * {@link PoolParameters} (pledge/cost/margin/rewardAccount/owners/relays), and the network id (0
   * testnet / 1 mainnet) that fixes the reward-account address header.
   *
   * <p><b>Byte-exact metadata + relays.</b> When the pool's {@link PoolParameters} carry the
   * verbatim {@code relays}/{@code metadata} sub-CBOR captured at registration (the common case — a
   * followed pool-registration cert, or a bootstrap {@code StakePoolState}), {@link #writeStakePool}
   * re-emits those bytes <em>verbatim</em>, so fields 8 ({@code relays}) and 9 ({@code metadata}) are
   * byte-identical to the cardano-node reply. When the raw bytes are absent (a snapshot reward-state
   * row, or a test fixture), it falls back to re-encoding {@link PoolParameters#relays} (lossy: a
   * dual-stack relay was split / a nil-port relay dropped) and a {@code null} metadata — the prior
   * best-effort behaviour. The other seven fields (id, vrf, pledge, cost, margin, rewardAccount,
   * owners) are always exact.
   */
  record StakePoolParam(byte[] poolId, byte[] vrfKeyHash, PoolParameters params, int networkId) {}

  /**
   * {@code GetStakePoolParams} result = {@code map<poolId, StakePoolParams>} — one entry per
   * queried pool that is registered, keyed by the 28-byte pool id in unsigned lexicographic ({@code
   * Ord}) order, the value the 9-element {@code StakePoolParams} array.
   */
  static byte[] encodePoolParamsMap(List<StakePoolParam> pools) {
    CborWriter w = new CborWriter();
    writePoolParamsMap(w, pools);
    return w.toByteArray();
  }

  /**
   * Wrap a {@code GetPoolState}/{@code GetStakeSnapshots} inner result as a CBOR <b>bytestring</b>
   * (cardano-ledger {@code mkSerialised}: a {@code GetCBOR}-wrapped query returns the inner
   * result's CBOR as a single byte string, <em>not</em> tagged 24).
   */
  static byte[] wrapCbor(byte[] innerCbor) {
    return new CborWriter().writeBytes(innerCbor).toByteArray();
  }

  /**
   * {@code QueryPoolStateResult} (the {@code GetPoolState} inner result, before the GetCBOR
   * bytestring wrap) = a 4-element array {@code [ map<poolId,StakePoolParams>(registered),
   * map<poolId,StakePoolParams>(future/pending — empty here, bean tracks no future params),
   * map<poolId,epoch>(retiring), map<poolId,coin>(deposits) ]}. Pool-id keys are in {@code Ord}
   * order throughout.
   */
  static byte[] encodePoolState(
      List<StakePoolParam> registered, Map<byte[], Long> retiring, Map<byte[], Long> deposits) {
    CborWriter w = new CborWriter().writeArrayHeader(4);
    writePoolParamsMap(w, registered);
    writePoolParamsMap(w, List.of()); // future params — none tracked
    writePoolKeyedMap(w, retiring, CborWriter::writeUInt);
    writePoolKeyedMap(w, deposits, CborWriter::writeUInt);
    return w.toByteArray();
  }

  /** Append a {@code map<poolId, StakePoolParams>}, keys in unsigned lexicographic order. */
  private static void writePoolParamsMap(CborWriter w, List<StakePoolParam> pools) {
    List<StakePoolParam> sorted = new ArrayList<>(pools);
    sorted.sort(Comparator.comparing(StakePoolParam::poolId, UNSIGNED_BYTES));
    writeMapHeader(w, sorted.size());
    for (StakePoolParam p : sorted) {
      w.writeBytes(p.poolId());
      writeStakePool(w, p);
    }
    finishVarLen(w, sorted.size());
  }

  /**
   * Append a pool's 9-element {@code StakePoolParams} CBORGroup array:
   *
   * <pre>
   *   [ poolId(b28), vrf(b32), pledge(uint), cost(uint), margin(#6.30([num,den])),
   *     rewardAccount(b29), owners(set<b28>), relays([*relay]), metadata(null / [url,hash]) ]
   * </pre>
   */
  static void writeStakePool(CborWriter w, StakePoolParam p) {
    PoolParameters pp = p.params();
    w.writeArrayHeader(9)
        .writeBytes(p.poolId())
        .writeBytes(p.vrfKeyHash())
        .writeUInt(pp.pledge())
        .writeUInt(pp.cost());
    writeUnitInterval(w, pp.margin());
    w.writeBytes(rewardAccountBytes(pp.rewardAccount(), p.networkId()));
    writeOwnerSet(w, pp.owners());
    // relays (field 8): emit the verbatim CBOR captured at registration when available (byte-exact),
    // else re-encode the normalised model (lossy fallback for snapshot reward-state rows / tests).
    if (pp.rawRelays().isPresent()) {
      w.writeEncoded(pp.rawRelays().get());
    } else {
      writeRelays(w, pp.relays());
    }
    // metadata (field 9): emit the verbatim [url, hash] / null captured at registration when
    // available (byte-exact, == encodeNullStrictMaybe), else a null (bean modelled none).
    if (pp.rawMetadata().isPresent()) {
      w.writeEncoded(pp.rawMetadata().get());
    } else {
      w.writeNull();
    }
  }

  /** A unit-interval rational {@code #6.30([numerator, denominator])} (margin). */
  static void writeUnitInterval(CborWriter w, Ratio r) {
    w.writeTag(30).writeArrayHeader(2).writeInteger(r.numerator()).writeInteger(r.denominator());
  }

  /**
   * The 29-byte reward (stake) account address: a header byte {@code 0b111?_nnnn} — bits 7..5 fixed
   * {@code 111}, bit 4 the credential kind (0 key / 1 script), bits 3..0 the network id — followed
   * by the 28-byte staking credential hash.
   */
  static byte[] rewardAccountBytes(Credential rewardAccount, int networkId) {
    int header = 0xE0 | (rewardAccount.isScript() ? 0x10 : 0x00) | (networkId & 0x0f);
    byte[] hash = rewardAccount.hash();
    byte[] out = new byte[1 + hash.length];
    out[0] = (byte) header;
    System.arraycopy(hash, 0, out, 1, hash.length);
    return out;
  }

  /** A {@code set<bytes28>} of owner key-hash credentials, in unsigned lexicographic order. */
  private static void writeOwnerSet(CborWriter w, List<Credential> owners) {
    List<byte[]> hashes = new ArrayList<>(owners.size());
    for (Credential c : owners) {
      hashes.add(c.hash());
    }
    hashes.sort(UNSIGNED_BYTES);
    writeSetHeader(w, hashes.size());
    for (byte[] h : hashes) {
      w.writeBytes(h);
    }
    finishVarLen(w, hashes.size());
  }

  /**
   * The {@code relays : [* relay]} array (always a definite-length list — cardano-ledger encodes it
   * with {@code encodeStrictSeq}). Each {@link Relay} maps to its CDDL sum arm: {@code Address →
   * single_host_addr [0, port, ipvN, nil...]}, {@code Host → single_host_name [1, port, dns]},
   * {@code Srv → multi_host_name [2, dns]}.
   */
  static void writeRelays(CborWriter w, List<Relay> relays) {
    w.writeArrayHeader(relays.size());
    for (Relay relay : relays) {
      switch (relay) {
        case Relay.Address a -> {
          // single_host_addr = [0, port/nil, ipv4/nil, ipv6/nil]; a 4-byte ip is v4, 16-byte v6.
          w.writeArrayHeader(4).writeUInt(0).writeUInt(a.port());
          if (a.ip().length == 4) {
            w.writeBytes(a.ip()).writeNull();
          } else {
            w.writeNull().writeBytes(a.ip());
          }
        }
        case Relay.Host h -> // single_host_name = [1, port, dns]
            w.writeArrayHeader(3).writeUInt(1).writeUInt(h.port()).writeText(h.dnsName());
        case Relay.Srv s -> // multi_host_name = [2, dns]
            w.writeArrayHeader(2).writeUInt(2).writeText(s.dnsName());
      }
    }
  }

  // ---- I4: StakeSnapshots (tag 20, GetCBOR) + StakeDistribution2 (tag 37)
  // ------------------------

  /**
   * {@code StakeSnapshots} (the {@code GetStakeSnapshots} inner result, before the GetCBOR
   * bytestring wrap) = {@code [ map<poolId,[markCoin,setCoin,goCoin]>, markTotal, setTotal, goTotal
   * ]}. Pool-id keys are in unsigned lexicographic ({@code Ord}) order; each value is the pool's
   * mark/set/go coin triple.
   */
  static byte[] encodeStakeSnapshots(
      Map<byte[], long[]> perPool, long markTotal, long setTotal, long goTotal) {
    List<Map.Entry<byte[], long[]>> entries = new ArrayList<>(perPool.entrySet());
    entries.sort(Map.Entry.comparingByKey(UNSIGNED_BYTES));
    CborWriter w = new CborWriter().writeArrayHeader(4);
    writeMapHeader(w, entries.size());
    for (Map.Entry<byte[], long[]> e : entries) {
      long[] msg = e.getValue();
      w.writeBytes(e.getKey())
          .writeArrayHeader(3)
          .writeUInt(msg[0])
          .writeUInt(msg[1])
          .writeUInt(msg[2]);
    }
    finishVarLen(w, entries.size());
    w.writeUInt(markTotal).writeUInt(setTotal).writeUInt(goTotal);
    return w.toByteArray();
  }

  /**
   * One {@code IndividualPoolStake} for the {@code GetStakeDistribution2} result: the pool id, its
   * relative active stake as an exact {@code numerator/denominator}, its absolute total pool stake,
   * and its 32-byte VRF key hash.
   */
  record IndividualPoolStake(
      byte[] poolId, long stakeNumerator, long stakeDenominator, long totalPoolStake, byte[] vrf) {}

  /**
   * {@code GetStakeDistribution2} result = {@code PoolDistr = [ map<poolId,IndividualPoolStake>,
   * totalActiveStake ]}, where {@code IndividualPoolStake = [ ratio(#6.30([num,den])),
   * totalPoolStake, vrf(b32) ]}. Pool-id keys in unsigned lexicographic ({@code Ord}) order.
   */
  static byte[] encodePoolDistr(List<IndividualPoolStake> pools, long totalActiveStake) {
    List<IndividualPoolStake> sorted = new ArrayList<>(pools);
    sorted.sort(Comparator.comparing(IndividualPoolStake::poolId, UNSIGNED_BYTES));
    CborWriter w = new CborWriter().writeArrayHeader(2);
    writeMapHeader(w, sorted.size());
    for (IndividualPoolStake p : sorted) {
      w.writeBytes(p.poolId()).writeArrayHeader(3); // IndividualPoolStake [ratio, totalStake, vrf]
      // The relative stake is a #6.30 unit-interval rational num/den.
      w.writeTag(30)
          .writeArrayHeader(2)
          .writeUInt(p.stakeNumerator())
          .writeUInt(p.stakeDenominator());
      w.writeUInt(p.totalPoolStake()).writeBytes(p.vrf());
    }
    finishVarLen(w, sorted.size());
    w.writeUInt(totalActiveStake);
    return w.toByteArray();
  }

  // ---- I5: GetFilteredVoteDelegatees (tag 28) + GetProposals (tag 31)
  // --------------------------

  /**
   * {@code GetFilteredVoteDelegatees} result = {@code VoteDelegatees = Map (Credential Staking)
   * DRep} — the {@link DRep} each queried stake credential delegates its voting power to, keyed in
   * credential {@code Ord} order. cardano-ledger domain-restricts to the credentials that
   * <em>have</em> a vote delegation (an empty query argument means "the full map"). A node not
   * tracking per-cred vote delegation answers the empty map (see {@link
   * com.zw3rk.bean.node.localclient.NodeQueryState#voteDelegateesCbor}).
   */
  static byte[] encodeVoteDelegatees(Map<Credential, DRep> delegatees) {
    CborWriter w = new CborWriter();
    writeCredentialMap(w, delegatees, StakingQueryCodec::writeDRep);
    return w.toByteArray();
  }

  /**
   * Append a {@code DRep} per cardano-ledger's {@code EncCBOR (DRep c)} ({@code Core/TxCert.hs}, a
   * {@code Sum}/{@code !>} sum encoding): {@code DRepKeyHash kh} → {@code [0, keyhash_b28]}, {@code
   * DRepScriptHash sh} → {@code [1, scripthash_b28]}, {@code DRepAlwaysAbstain} → {@code [2]},
   * {@code DRepAlwaysNoConfidence} → {@code [3]}. The {@code Sum _ tag} encoder writes {@code
   * encodeListLen (fields + 1)}, so the credentialed forms are 2-element arrays and the
   * pseudo-DReps single-element arrays.
   */
  static void writeDRep(CborWriter w, DRep drep) {
    switch (drep) {
      case DRep.Credentialed c ->
          w.writeArrayHeader(2)
              .writeUInt(c.credential().isScript() ? 1 : 0)
              .writeBytes(c.credential().hash());
      case DRep.Abstain a -> w.writeArrayHeader(1).writeUInt(2);
      case DRep.NoConfidence n -> w.writeArrayHeader(1).writeUInt(3);
    }
  }

  /**
   * {@code GetProposals} result = {@code Seq (GovActionState era)} — the live governance proposals.
   * cardano-ledger serialises a {@code Seq} with {@code encodeSeq} (the variable-length list
   * convention: definite ≤ 23, indefinite otherwise). bean tracks proposal deposits (id → deposit +
   * return account + expiry) but not the full {@code GovActionState} structure, so it answers an
   * <b>empty sequence</b> {@code []} — a spec-valid reply that lets {@code cardano-cli query
   * stake-address-info} complete (see {@link
   * com.zw3rk.bean.node.localclient.NodeQueryState#proposalsCbor}). The empty Seq is a
   * definite-length zero array.
   */
  static byte[] encodeProposalsEmpty() {
    return new CborWriter().writeArrayHeader(0).toByteArray();
  }

  /**
   * {@code GetProposals} result = {@code Seq (GovActionState era)}, encoded from the <b>verbatim</b>
   * ordered {@code GovActionState} CBOR captured from the snapshot's proposals omap (see {@link
   * com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader#loadProposalGovActionStatesRaw}).
   * cardano-ledger serialises a {@code Seq} with the variable-length list convention (definite ≤ 23,
   * indefinite otherwise) — the same as a set/map header here — and each element is re-emitted
   * unchanged, so the reply is byte-identical to {@code proposalsActions} on the snapshot proposals.
   * The given list must already be in proposal (insertion) order.
   */
  static byte[] encodeProposals(List<byte[]> govActionStatesRaw) {
    CborWriter w = new CborWriter();
    writeSetHeader(w, govActionStatesRaw.size()); // Seq uses the same ≤23-definite / >23-indefinite
    for (byte[] gas : govActionStatesRaw) {
      w.writeEncoded(gas); // the GovActionState bytes verbatim (byte-exact)
    }
    finishVarLen(w, govActionStatesRaw.size());
    return w.toByteArray();
  }

  /**
   * The reconstructed fields of one {@code GovActionState} for a proposal tabled by a <b>followed
   * block after the snapshot</b> (the residual the snapshot-verbatim path cannot cover): the {@code
   * gasId}, the three role-split vote maps ({@code gasCommitteeVotes} by hot-CC credential, {@code
   * gasDRepVotes} by DRep credential, {@code gasStakePoolVotes} by bare pool key-hash), the
   * <b>verbatim</b> {@code gasProposalProcedure} CBOR captured from the tabling tx body (byte-exact,
   * including the anchor bean's typed model drops), and the two epoch fields the live fold now records
   * — {@code gasProposedIn} = the epoch at tabling and {@code gasExpiresAfter} = {@code gasProposedIn
   * + govActionLifetime} (cardano-ledger {@code Gov.addAction}: {@code gasExpiresAfter = epoch +
   * gaExpiry}).
   */
  record GovActionStateView(
      com.zw3rk.bean.ledger.conway.Governance.GovActionId gasId,
      Map<Credential, com.zw3rk.bean.ledger.conway.Governance.Vote> committeeVotes,
      Map<Credential, com.zw3rk.bean.ledger.conway.Governance.Vote> dRepVotes,
      Map<byte[], com.zw3rk.bean.ledger.conway.Governance.Vote> stakePoolVotes,
      byte[] rawProcedure,
      long proposedIn,
      long expiresAfter) {}

  /**
   * Encode one {@code GovActionState} from its reconstructed fields, byte-identical to cardano-ledger
   * {@code EncCBOR (GovActionState)} (released 7-field form — {@code [gasId, gasCommitteeVotes,
   * gasDRepVotes, gasStakePoolVotes, gasProposalProcedure, gasProposedIn, gasExpiresAfter]}). The
   * vote maps use the {@code encodeMap} convention (definite ≤ 23 / indefinite otherwise) with keys
   * in {@code Map (Ord)} order: committee/DRep credentials in credential {@code Ord} (script before
   * key, then hash bytes) and pool votes by unsigned key-hash. The {@code gasProposalProcedure} is
   * re-emitted verbatim, and the two epochs are plain uints. Used for proposals tabled AFTER the
   * snapshot, which the snapshot-verbatim path ({@link #encodeProposals}) cannot serve.
   */
  static byte[] encodeGovActionState(GovActionStateView gas) {
    CborWriter w = new CborWriter().writeArrayHeader(7);
    // gasId = [transaction_id, gov_action_index]
    w.writeArrayHeader(2).writeBytes(gas.gasId().txId()).writeUInt(gas.gasId().index());
    // gasCommitteeVotes / gasDRepVotes — Map (Credential _) Vote, credential-Ord keyed.
    writeVoteCredentialMap(w, gas.committeeVotes());
    writeVoteCredentialMap(w, gas.dRepVotes());
    // gasStakePoolVotes — Map (KeyHash StakePool) Vote, unsigned-key-hash keyed.
    writeVotePoolMap(w, gas.stakePoolVotes());
    // gasProposalProcedure — verbatim.
    w.writeEncoded(gas.rawProcedure());
    // gasProposedIn, gasExpiresAfter.
    w.writeUInt(gas.proposedIn()).writeUInt(gas.expiresAfter());
    return w.toByteArray();
  }

  /** A {@code Map (Credential _) Vote} in credential {@code Ord} order, {@code encodeMap} convention. */
  private static void writeVoteCredentialMap(
      CborWriter w, Map<Credential, com.zw3rk.bean.ledger.conway.Governance.Vote> votes) {
    List<Map.Entry<Credential, com.zw3rk.bean.ledger.conway.Governance.Vote>> entries =
        new ArrayList<>(votes.entrySet());
    entries.sort(Map.Entry.comparingByKey(CREDENTIAL_ORD));
    writeMapHeader(w, entries.size());
    for (var e : entries) {
      writeCredential(w, e.getKey());
      w.writeUInt(voteCode(e.getValue()));
    }
    finishVarLen(w, entries.size());
  }

  /** A {@code Map (KeyHash StakePool) Vote} by unsigned key-hash, {@code encodeMap} convention. */
  private static void writeVotePoolMap(
      CborWriter w, Map<byte[], com.zw3rk.bean.ledger.conway.Governance.Vote> votes) {
    List<Map.Entry<byte[], com.zw3rk.bean.ledger.conway.Governance.Vote>> entries =
        new ArrayList<>(votes.entrySet());
    entries.sort(Map.Entry.comparingByKey(UNSIGNED_BYTES));
    writeMapHeader(w, entries.size());
    for (var e : entries) {
      w.writeBytes(e.getKey()).writeUInt(voteCode(e.getValue()));
    }
    finishVarLen(w, entries.size());
  }

  /** {@code Vote} enum → its {@code encodeEnum} code: No 0, Yes 1, Abstain 2. */
  private static long voteCode(com.zw3rk.bean.ledger.conway.Governance.Vote v) {
    return switch (v) {
      case NO -> 0;
      case YES -> 1;
      case ABSTAIN -> 2;
    };
  }

  /** Append a {@code map<poolId, V>} with pool-id keys in unsigned lexicographic order. */
  private static <V> void writePoolKeyedMap(
      CborWriter w, Map<byte[], V> map, ValueWriter<V> writeValue) {
    List<Map.Entry<byte[], V>> entries = new ArrayList<>(map.entrySet());
    entries.sort(Map.Entry.comparingByKey(UNSIGNED_BYTES));
    writeMapHeader(w, entries.size());
    for (Map.Entry<byte[], V> e : entries) {
      w.writeBytes(e.getKey());
      writeValue.write(w, e.getValue());
    }
    finishVarLen(w, entries.size());
  }

  // ---- internals --------------------------------------------------------------------------------

  /**
   * Write a {@code map<credential, V>} with credential keys in {@code Ord} order, applying {@code
   * writeValue} to each value. Uses the ledger's variable-length map convention (definite ≤ 23,
   * indefinite otherwise).
   */
  private static <V> void writeCredentialMap(
      CborWriter w, Map<Credential, V> map, ValueWriter<V> writeValue) {
    List<Map.Entry<Credential, V>> entries = new ArrayList<>(map.entrySet());
    entries.sort(Map.Entry.comparingByKey(CREDENTIAL_ORD));
    writeMapHeader(w, entries.size());
    for (Map.Entry<Credential, V> e : entries) {
      writeCredential(w, e.getKey());
      writeValue.write(w, e.getValue());
    }
    finishVarLen(w, entries.size());
  }

  /** A {@code (CborWriter, V) -> void} value-encoder, so int/byte[] values share the map writer. */
  @FunctionalInterface
  private interface ValueWriter<V> {
    void write(CborWriter w, V value);
  }

  /** Set header: definite array if ≤ 23, else indefinite — matching {@code Encoder.encodeSet}. */
  private static void writeSetHeader(CborWriter w, int size) {
    if (size <= LENGTH_THRESHOLD) {
      w.writeArrayHeader(size);
    } else {
      w.beginIndefiniteArray(); // 0x9f …
    }
  }

  /** Map header: definite map if ≤ 23, else indefinite — matching {@code Encoder.encodeMap}. */
  private static void writeMapHeader(CborWriter w, int size) {
    if (size <= LENGTH_THRESHOLD) {
      w.writeMapHeader(size);
    } else {
      w.beginIndefiniteMap(); // 0xbf …
    }
  }

  /** Close an indefinite-length array/map with a break byte; a no-op for the definite form. */
  private static void finishVarLen(CborWriter w, int size) {
    if (size > LENGTH_THRESHOLD) {
      w.writeBreak();
    }
  }
}
