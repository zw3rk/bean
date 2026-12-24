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
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Relay;
import java.lang.foreign.MemorySegment;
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
 * <p><b>Byte-exactness.</b> Two distinct cardano-ledger container conventions appear in these
 * replies, confirmed byte-for-byte against a stock cardano-node 11.0.1's LSQ goldens (#98 I6):
 *
 * <ul>
 *   <li><b>Sets</b> ({@code encodeSet}, current cardano-ledger {@code
 *       Cardano.Ledger.Binary.Encoding.Encoder}) emit the {@code 258} set tag ({@code setTag},
 *       {@code 0xd9 0x0102}) followed by a <em>definite-length</em> array — <em>always</em>,
 *       regardless of size. (The 703-pool {@code GetStakePools} reply is {@code 258(array(703))}, a
 *       definite header, not the indefinite-&gt;23 form an older {@code encodeSet} used.) {@link
 *       #writeSet258} emits this; the pool-id set and the pool-owners set both use it.
 *   <li><b>Maps</b> ({@code encodeMap}) and <b>Seqs</b> ({@code encodeSeq}) use the variable-length
 *       convention: a <em>definite</em> map/array when it holds ≤ 23 elements and an
 *       <em>indefinite</em> one when it holds &gt; 23, with no tag. {@link #writeMapHeader} /{@link
 *       #writeSeqHeader} emit this.
 * </ul>
 *
 * <p>Keys are folded in Haskell {@code Ord} order, so this codec sorts before encoding:
 *
 * <ul>
 *   <li>{@code KeyHash StakePool} (a 28-byte hash) — lexicographic by the (unsigned) hash bytes.
 *   <li>{@code Credential Staking} — derived {@code Ord} over {@code ScriptHashObj | KeyHashObj}:
 *       <em>all</em> script-hash credentials sort before <em>all</em> key-hash credentials, then by
 *       hash bytes. A credential encodes as {@code [0, b28]} (key) / {@code [1, b28]} (script).
 * </ul>
 *
 * <p>Decoders tolerate an optional leading {@code 258} set tag and both definite- and
 * indefinite-length arrays — what a {@code cardano-cli} may send — mirroring the UTxO-query
 * decoders in {@code SnapshotUtxoLsm} ({@code decodeTxInSet} / {@code decodeAddressSet}).
 */
final class StakingQueryCodec {

  private StakingQueryCodec() {}

  /** Length threshold above which cardano-ledger switches to indefinite-length encoding (≥ 2). */
  private static final int LENGTH_THRESHOLD = 23;

  /**
   * The cbor-sets-spec set tag ({@code setTag}, cardano-ledger {@code
   * Cardano.Ledger.Binary.Decoding.Decoder.setTag = 258}). Current {@code encodeSet} prefixes every
   * set with this tag (then a definite-length array).
   */
  private static final int SET_TAG = 258;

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
  static final Comparator<Credential> CREDENTIAL_ORD = Credential.LEDGER_ORDER;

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
      long tag = r.readTag(); // 258 (set)
      if (tag != 258L) {
        throw new IllegalArgumentException("set tag " + tag + ", expected 258");
      }
    }
    long n = r.readArrayHeader();
    boolean indef = n < 0;
    for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
      // CN51: the reference reads the tuple with decodeListLenOrIndef, so a definite 2-element
      // array and an indefinite one (9f 00 581c<28B> ff) both decode; anything else is refused.
      long tupleLen = r.readArrayHeader(); // [credType, hash]; -1 = indefinite
      if (tupleLen != 2 && tupleLen != -1) {
        throw new IllegalArgumentException(
            "expected 2-element Credential [credType, hash], got length " + tupleLen);
      }
      long credType = r.readUInt(); // 0 = key hash, 1 = script hash
      if (Long.compareUnsigned(credType, 1L) > 0) {
        throw new IllegalArgumentException(
            "unknown Credential constructor tag: " + Long.toUnsignedString(credType));
      }
      byte[] hash = CborSegments.bytes(r.readByteString());
      if (tupleLen == -1 && !r.tryReadBreak()) {
        throw new IllegalArgumentException(
            "indefinite Credential tuple has more than 2 elements or no break");
      }
      // CN22: decodeSetEnforceNoDuplicates (era version >= 9) fails the whole query on a repeat.
      if (!creds.add(new Credential(credType == 1, hash))) {
        throw new IllegalArgumentException("duplicate Credential in the query set");
      }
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
      long tag = r.readTag(); // 258 (set)
      if (tag != 258L) {
        throw new IllegalArgumentException("set tag " + tag + ", expected 258");
      }
    }
    long n = r.readArrayHeader();
    boolean indef = n < 0;
    for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
      byte[] poolBytes = CborSegments.bytes(r.readByteString());
      if (poolBytes.length != 28) {
        throw new IllegalArgumentException("pool id must be 28 bytes, got " + poolBytes.length);
      }
      // CN22: no-duplicates enforcement, as for the credential set.
      if (!ids.add(java.util.HexFormat.of().formatHex(poolBytes))) {
        throw new IllegalArgumentException("duplicate pool id in the query set");
      }
    }
    return ids;
  }

  /**
   * Decode a {@code Maybe (Set (KeyHash StakePool))} GetCBOR query argument (the {@code
   * GetPoolState}/{@code GetStakeSnapshots} filter). The stock node decodes this through the strict
   * {@code fromCBOR} path, where {@code Maybe} is <b>list-encoded</b> ({@code decodeMaybe},
   * cardano- binary): {@code Nothing} = {@code []} ({@code 0x80}, "all pools" → returns {@code
   * null}), {@code Just s} = {@code [s]} ({@code 0x81 <s>} → the inner set). A leading {@code 258}
   * set tag inside the {@code Just} is tolerated; a bare CBOR {@code null} or a bare set (the
   * pre-fix forms) are also tolerated for robustness.
   */
  static Set<String> decodeMaybePoolIdSet(byte[] cbor) {
    if (cbor == null) {
      return null;
    }
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    int major = r.peekMajorType();
    if (major == 7) {
      r.readNull(); // legacy/tolerated: bare null → all pools
      return null;
    }
    if (major == 4) {
      long n = r.readArrayHeader();
      if (n == 0) {
        return null; // list-encoded Maybe Nothing = [] (all pools)
      }
      // A 1-element array is `Just innerSet` iff the element is itself a set — an array (major 4)
      // or a
      // 258-tagged array (major 6). If the element is a bytestring (major 2), the outer array is a
      // BARE pool-set whose only element is that 28-byte id (a cli sending a plain set), so decode
      // the
      // whole input as a plain set. This disambiguates the list-encoded Just from a bare 1-elem
      // set.
      if (n == 1 && (r.peekMajorType() == 4 || r.peekMajorType() == 6)) {
        Set<String> ids = new LinkedHashSet<>();
        if (r.peekMajorType() == 6) {
          long tag = r.readTag(); // 258 (set)
          if (tag != 258L) {
            throw new IllegalArgumentException("set tag " + tag + ", expected 258");
          }
        }
        long m = r.readArrayHeader();
        boolean indef = m < 0;
        for (long i = 0; indef ? !r.tryReadBreak() : i < m; i++) {
          byte[] poolBytes = CborSegments.bytes(r.readByteString());
          if (poolBytes.length != 28) {
            throw new IllegalArgumentException("pool id must be 28 bytes, got " + poolBytes.length);
          }
          ids.add(java.util.HexFormat.of().formatHex(poolBytes));
        }
        return ids;
      }
      // otherwise the outer array is itself the (bare) pool-set
      return decodePoolIdSet(cbor);
    }
    // tolerated: a bare set (258-tagged or plain) with no Maybe wrapper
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
    writeSet258(w, sorted, CborWriter::writeBytes);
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
    w.writeArrayHeader(2).writeUInt(c.isScript() ? 1 : 0).writeBytes(c.hashReadOnly());
  }

  /**
   * {@code GetCBOR(DebugChainDepState)}'s {@code ocertCounters} field — {@code map<bytes28,
   * uint64>} keyed by the issuer's cold-key hash ({@code KeyHash 'BlockIssuer}), hex-encoded (the
   * form {@code PeerHeaderValidator}/{@code HeaderMonitor}/{@code SettledNonceCheckpointer} already
   * carry it in). Sorted ascending by key — for these fixed-length (56 hex char / 28 byte) keys,
   * {@code String}'s natural order is exactly the unsigned lexicographic byte order
   * (cardano-ledger's canonical {@code Data.Map} iteration): every hex digit before position N
   * determines the comparison before position N+1 is examined, matching a byte-by-byte compare one
   * nibble at a time, and {@code '0'..'9' < 'a'..'f'} in ASCII preserves nibble value order.
   *
   * <p>The map header is always definite-length. {@code PraosState} uses consensus serialisation
   * version 0, whose {@code Map} decoder calls {@code decodeMapLen} and rejects an indefinite map.
   * This differs from ledger-era maps encoded at version 2+, where cardano-ledger permits the
   * variable-length form above 23 entries.
   */
  static byte[] encodeOcertCounters(Map<String, Long> counters) {
    List<Map.Entry<String, Long>> entries = new ArrayList<>(counters.entrySet());
    entries.sort(Map.Entry.comparingByKey());
    CborWriter w = new CborWriter();
    w.writeMapHeader(entries.size());
    java.util.HexFormat hex = java.util.HexFormat.of();
    for (Map.Entry<String, Long> e : entries) {
      w.writeBytes(hex.parseHex(e.getKey())).writeUInt(e.getValue());
    }
    return w.toByteArray();
  }

  // ---- I3: StakePoolParams (tag 17) + PoolState (tag 19, GetCBOR)
  // --------------------------------

  /**
   * A pool's full registration parameters in the shape the {@code StakePoolParams} wire encoder
   * needs: the 28-byte pool id (cold-key hash), its 32-byte VRF key hash, the reward-relevant
   * {@link PoolParameters} (pledge/cost/margin/rewardAccount/owners/relays), and the network id (0
   * testnet / 1 mainnet) that fixes the reward-account address header.
   *
   * <p><b>Held metadata + relays.</b> When the pool's {@link PoolParameters} carry the {@code
   * relays}/{@code metadata} sub-CBOR captured at registration (the common case — a followed
   * pool-registration cert, or a bootstrap {@code StakePoolState}), {@link #writeStakePool} writes
   * those bytes as held, and the map writer re-encodes the whole value as a stock node does (WS80):
   * a certificate's bytes need not be the stock form; a snapshot's already are. When the raw bytes
   * are absent (a snapshot reward-state row, or a test fixture), it falls back to re-encoding
   * {@link PoolParameters#relays} (lossy: a dual-stack relay was split / a nil-port relay dropped)
   * and a {@code null} metadata — the prior best-effort behaviour. The other seven fields (id, vrf,
   * pledge, cost, margin, rewardAccount, owners) are always exact.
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
   * Wrap a {@code GetPoolState}/{@code GetStakeSnapshots} inner result as a CBOR-in-CBOR value
   * (cardano-ledger {@code mkSerialised} = {@code Serialised} = {@code #6.24(bstr .cbor inner)}: a
   * CBOR {@code tag 24} over the byte string holding the inner result's CBOR). The {@code
   * GetStakeSnapshots}/{@code GetPoolState} goldens both lead with {@code d818} (tag 24) — a bare
   * untagged byte string is wrong.
   */
  static byte[] wrapCbor(byte[] innerCbor) {
    return new CborWriter(innerCbor.length + 10).writeTag(24).writeBytes(innerCbor).toByteArray();
  }

  /**
   * {@code QueryPoolStateResult} (the {@code GetPoolState} inner result, before the GetCBOR
   * bytestring wrap) = a 4-element array {@code [ map<poolId,StakePoolParams>(registered),
   * map<poolId,StakePoolParams>(future/pending), map<poolId,epoch>(retiring),
   * map<poolId,coin>(deposits) ]}. Pool-id keys are in {@code Ord} order throughout. Compat
   * overload for a caller with no staged re-registrations to report — same as passing an empty
   * {@code future} to the four-argument form below.
   */
  static byte[] encodePoolState(
      List<StakePoolParam> registered, Map<byte[], Long> retiring, Map<byte[], Long> deposits) {
    return encodePoolState(registered, List.of(), retiring, deposits);
  }

  /**
   * As above, additionally serving {@code future} — the pools' <b>staged re-registrations</b>
   * (upstream {@code psFutureStakePoolParams}, cardano-ledger {@code a8202cd7f3} {@code
   * CertState.hs:235-239}), keyed and shaped exactly like {@code registered} (both are a {@code
   * map<poolId, StakePoolParams>} of the very same 9/10-element {@code StakePoolParams} value —
   * upstream's {@code PState} carries both maps over the identical {@code StakePoolParams} type, so
   * {@link #writePoolParamsMap} needs no separate encoder for this field). Before WS47 this field
   * was always emitted empty ("bean tracks no future params"), although {@link
   * com.zw3rk.bean.ledger.conway.LedgerState} has tracked the map since WS40 — only the query
   * never read it.
   */
  static byte[] encodePoolState(
      List<StakePoolParam> registered,
      List<StakePoolParam> future,
      Map<byte[], Long> retiring,
      Map<byte[], Long> deposits) {
    CborWriter w = new CborWriter().writeArrayHeader(4);
    writePoolParamsMap(w, registered);
    writePoolParamsMap(w, future);
    writePoolKeyedMap(w, retiring, CborWriter::writeUInt);
    writePoolKeyedMap(w, deposits, CborWriter::writeUInt);
    return w.toByteArray();
  }

  /**
   * Append a {@code map<poolId, StakePoolParams>}, keys in unsigned lexicographic order. Each value
   * is the stock node's encoding of the pool's parameters (WS80): {@link #writeStakePool} writes
   * the certificate's relays and metadata as held, which a stock node re-encodes ({@link
   * com.zw3rk.bean.ledger.conway.StockShapes#STAKE_POOL_PARAMS}).
   */
  private static void writePoolParamsMap(CborWriter w, List<StakePoolParam> pools) {
    List<StakePoolParam> sorted = new ArrayList<>(pools);
    sorted.sort(Comparator.comparing(StakePoolParam::poolId, UNSIGNED_BYTES));
    writeMapHeader(w, sorted.size());
    for (StakePoolParam p : sorted) {
      w.writeBytes(p.poolId());
      CborWriter held = new CborWriter(256);
      writeStakePool(held, p);
      com.zw3rk.bean.ledger.conway.StockCbor.reencodeInto(
          com.zw3rk.bean.ledger.conway.StockShapes.STAKE_POOL_PARAMS, held.toByteArray(), w);
    }
    finishVarLen(w, sorted.size());
  }

  /**
   * Append a pool's {@code StakePoolParams} CBORGroup array:
   *
   * <pre>
   *   [ poolId(b28), vrf(b32), ?leios_key([bstr96,bstr48]), pledge(uint), cost(uint),
   *     margin(#6.30([num,den])), rewardAccount(b29), owners(set<b28>), relays([*relay]),
   *     metadata(null / [url,hash]) ]
   * </pre>
   *
   * <p>Nine elements, or ten for a pool that registered a Leios key. The Leios {@code
   * prototype-2026w30} ledger inserted {@code ? leios_key} between {@code vrf_keyhash} and {@code
   * pledge} at protocol version ≥ 12 (Dijkstra); its encoder <em>omits</em> the slot entirely when
   * there is no key rather than emitting a {@code nil} filler, so a Conway (pv-11) reply stays
   * byte-unchanged. The bytes captured at registration are re-emitted verbatim, exactly as {@code
   * relays}/{@code metadata} are. See {@code lode/research/leios/w30-delta.md}.
   */
  static void writeStakePool(CborWriter w, StakePoolParam p) {
    PoolParameters pp = p.params();
    w.writeArrayHeader(pp.rawLeiosKey().isPresent() ? 10 : 9)
        .writeBytes(p.poolId())
        .writeBytes(p.vrfKeyHash());
    pp.rawLeiosKey().ifPresent(w::writeEncoded);
    w.writeUInt(pp.pledge()).writeUInt(pp.cost());
    writeUnitInterval(w, pp.margin());
    w.writeBytes(rewardAccountBytes(pp.rewardAccount(), p.networkId()));
    writeOwnerSet(w, pp.owners());
    // relays (field 8): emit the verbatim CBOR captured at registration when available
    // (byte-exact),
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
    byte[] hash = rewardAccount.hashReadOnly();
    byte[] out = new byte[1 + hash.length];
    out[0] = (byte) header;
    System.arraycopy(hash, 0, out, 1, hash.length);
    return out;
  }

  /**
   * A {@code set<bytes28>} of owner key-hash credentials, in unsigned lexicographic order. Emitted
   * as upstream's {@code encodeSet} at the era version: tag {@code 258}, then a definite array up
   * to 23 owners and an indefinite one above ({@code encCBOR (sppOwners poolParams)},
   * cardano-ledger {@code a8202cd7f3} {@code State/StakePool.hs:686}, {@code Encoder.hs:479-490};
   * the query is {@code LC.toEraCBOR}, ouroboros-consensus {@code Shelley/Ledger/Query.hs:1025,
   * :1027}) (HC84). The {@code GetStakePools} id set is {@code toCBOR} and stays definite ({@link
   * #writeSet258}).
   */
  private static void writeOwnerSet(CborWriter w, List<Credential> owners) {
    List<byte[]> hashes = new ArrayList<>(owners.size());
    for (Credential c : owners) {
      hashes.add(c.hashReadOnly());
    }
    hashes.sort(UNSIGNED_BYTES);
    w.writeTag(SET_TAG);
    writeSeqHeader(w, hashes.size());
    for (byte[] h : hashes) {
      w.writeBytes(h);
    }
    finishSeq(w, hashes.size());
  }

  /**
   * The {@code relays : [* relay]} array. cardano-ledger encodes it with {@code encodeStrictSeq},
   * which is {@code variableListLenEncoding}: definite up to 23 entries, indefinite above (ZD188).
   * Each {@link Relay} maps to its CDDL sum arm: {@code Address →
   * single_host_addr [0, port, ipvN, nil...]}, {@code Host → single_host_name [1, port, dns]},
   * {@code Srv → multi_host_name [2, dns]}.
   */
  static void writeRelays(CborWriter w, List<Relay> relays) {
    writeSeqHeader(w, relays.size());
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
    finishSeq(w, relays.size());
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
   * absolute active stake (the {@code individualTotalPoolStake} field <em>and</em> the ratio
   * numerator), its 32-byte VRF key hash, and (WS87) its registered BLS/Leios key, if any — the raw
   * {@code [bstr96, bstr48]} pair {@code PoolParameters#rawLeiosKey()} already holds. The relative
   * stake the reply carries is {@code activeStake / circulation}, reduced to lowest terms by {@link
   * #encodePoolDistr} (the denominator — the network circulation — is shared by every pool, so it
   * is passed once to the encoder).
   */
  record IndividualPoolStake(
      byte[] poolId,
      long activeStake,
      byte[] vrf,
      java.util.Optional<byte[]> blsKey,
      java.util.Optional<BlsKeyState> blsState) {

    IndividualPoolStake {
      poolId = poolId.clone();
      vrf = vrf.clone();
      blsKey = blsKey.map(byte[]::clone);
      blsState = blsState.map(s -> new BlsKeyState(s.publicKey, s.registeredIn));
    }

    IndividualPoolStake(
        byte[] poolId, long activeStake, byte[] vrf, java.util.Optional<byte[]> blsKey) {
      this(poolId, activeStake, vrf, blsKey, java.util.Optional.empty());
    }

    /** Conway-only convenience (no registered BLS key known/needed): kept for existing callers. */
    IndividualPoolStake(byte[] poolId, long activeStake, byte[] vrf) {
      this(poolId, activeStake, vrf, java.util.Optional.empty());
    }
  }

  /**
   * The cardano-node 12.0.0 (cardano-ledger #6381) form of {@code individualPoolStakeBls}: a {@code
   * BlsKeyState} — the registered 192-byte verification key WITH its registration epoch — instead
   * of the bare key. Encoded as {@code SJust [key, registeredIn]} inside the version-12 fourth
   * field. Callers set it only under {@code V12_0}; below it the legacy bare-key form stands.
   */
  record BlsKeyState(byte[] publicKey, long registeredIn) {

    BlsKeyState {
      publicKey = publicKey.clone();
    }
  }

  /**
   * {@code GetStakeDistribution2} result = {@code PoolDistr = [ map<poolId,IndividualPoolStake>,
   * pdTotalActiveStake ]} (cardano-ledger {@code PoolDistr}, current 2-field form), where {@code
   * IndividualPoolStake = [ individualPoolStake(#6.30([num,den])), individualTotalPoolStake(coin),
   * individualPoolStakeVrf(b32), ?individualPoolStakeBls(BlsKey) ]}, version-gated (cardano-ledger
   * {@code a8202cd7f3 libs/cardano-ledger-core/src/Cardano/Ledger/State/PoolDistr.hs:89-96},
   * verified directly via {@code git show}):
   *
   * <pre>
   *   -- BlsKey is only supported from version 12 (Dijkstra), so the record grows a
   *   -- fourth field exactly at the era boundary that introduces it.
   *   instance EncCBOR IndividualPoolStake where
   *     encCBOR (IndividualPoolStake stake stakeCoin vrf blsKey) =
   *       mconcat
   *         [ ifEncodingVersionAtLeast (natVersion @12) (encodeListLen 4) (encodeListLen 3)
   *         , encCBOR stake, encCBOR stakeCoin, encCBOR vrf
   *         , ifEncodingVersionAtLeast (natVersion @12) (encCBOR blsKey) mempty ]
   * </pre>
   *
   * {@code SJust x} appends {@code encCBOR (SJust x)}, i.e. {@code StrictMaybe}'s own {@code EncCBOR}
   * ({@code encodeStrictMaybe}, {@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/
   * Encoding/Encoder.hs:331-333}): {@code SJust x -> encodeListLen 1 <> encCBOR x} (a one-element
   * array wrapping {@code x}) — a different wrapping from {@code StakePoolParams}'s own {@code
   * leios_key}, which is a bare CDDL optional field (simply omitted, never wrapped). {@code
   * SNothing} at version ≥ 12 contributes {@code encodeListLen 0} ({@code 80}); below 12 there is
   * no 4th item at all. Pool-id keys in unsigned lexicographic ({@code Ord}) order.
   *
   * <p>The earlier presence-only rule (ledger {@code d93c6546}, WS87/WS101: keyless pools 3 fields
   * at every version) is superseded at this pin: what the Dijkstra client decodes ({@code
   * LC.fromEraCBOR @DijkstraEra}, decoder version 12) is the 4-field form for EVERY pool.
   *
   * <p>This is cardano-ledger {@code poolsByTotalStakeFraction}: each pool's relative stake is
   * {@code activeStake / circulation} (a Haskell {@code Rational}, hence reduced to lowest terms by
   * the GCD), its {@code individualTotalPoolStake} is the same absolute {@code activeStake}, and
   * the trailing {@code pdTotalActiveStake} is the sum of the pools' active stake. A pool with
   * {@code activeStake == 0} emits {@code 0 % 1} (the Haskell {@code Rational} normal form),
   * matching the stock node.
   *
   * @param circulation {@code maxLovelaceSupply − reserves} — the shared ratio denominator
   */
  static byte[] encodePoolDistr(List<IndividualPoolStake> pools, long circulation) {
    return encodePoolDistr(pools, circulation, false);
  }

  /**
   * As {@link #encodePoolDistr(List, long, boolean)}, with an explicit trailing {@code
   * pdTotalActiveStake} instead of the pools' own summed active stake. Upstream's {@code
   * querySetSnapshotStakePoolDistr} (cardano-ledger {@code a8202cd7f3} {@code Api/State/Query.hs:827-833})
   * restricts the served map to the queried pool set but keeps the <em>full</em> total — a filtered
   * {@code GetPoolDistr2} reply carries the unfiltered total, and per-pool ratios stay computed
   * against the unfiltered denominator.
   *
   * @param denominator the shared ratio denominator: the network circulation for the live tag-37
   *     distribution, the snapshot's {@code totalActiveStake} for the tag-36 set-snapshot
   *     distribution
   */
  static byte[] encodePoolDistr(
      List<IndividualPoolStake> pools, long denominator, boolean dijkstra, long totalActiveStake) {
    return encodePoolDistr(pools, denominator, dijkstra, totalActiveStake, false);
  }

  /**
   * As {@link #encodePoolDistr(List, long, boolean, long)}, with the BLS-key wire form selected
   * explicitly: {@code blsKeyStateForm} (released 12.0.0 / cardano-ledger #6381) requires {@code
   * BlsKeyState = [key192, registeredIn]} for every keyed pool and REFUSES (throws) rather than
   * falling back to the pre-#6381 bare {@code [bstr192, bstr96]} pair — a 12.0.0 client decodes a
   * {@code uint} epoch where the bare form carries the 96-byte proof, so emitting it would be a
   * client-side CBOR decode failure. A keyless pool still encodes {@code SNothing} ({@code 80}).
   * Below {@code V12_0} ({@code blsKeyStateForm == false}) the legacy bare-key fallback is kept,
   * which is the W51A (cardano-node 11.3) wire form.
   */
  static byte[] encodePoolDistr(
      List<IndividualPoolStake> pools,
      long denominator,
      boolean dijkstra,
      long totalActiveStake,
      boolean blsKeyStateForm) {
    List<IndividualPoolStake> sorted = new ArrayList<>(pools);
    sorted.sort(Comparator.comparing(IndividualPoolStake::poolId, UNSIGNED_BYTES));
    CborWriter w =
        new CborWriter((int) Math.min(1 << 20, 16L + (long) sorted.size() * 128L))
            .writeArrayHeader(2);
    writeMapHeader(w, sorted.size());
    for (IndividualPoolStake p : sorted) {
      // relative stake = activeStake / denominator, reduced to lowest terms (Haskell Rational).
      long num = p.activeStake();
      long den = denominator;
      if (num == 0) {
        den = 1; // 0 % anything normalises to 0 % 1
      } else {
        long g = gcd(num, den);
        num /= g;
        den /= g;
      }
      // Row shape is era-version-gated (cardano-ledger a8202cd7f3 PoolDistr.hs:89-96 and
      // Api/State/Query.hs:787-801: `ifEncodingVersionAtLeast (natVersion @12)`): below 12
      // (Conway, ProtVerLow 9) every row is 3 fields and a registered key is dropped; at 12
      // (Dijkstra, ProtVerLow 12) every row is 4 fields, with SNothing as `80`
      // (StrictMaybe's own EncCBOR: SNothing -> encodeListLen 0, SJust x -> encodeListLen 1 <>
      // encCBOR x). Bean's `dijkstra` flag selects that encoder version (Conway vs Dijkstra
      // QueryIfCurrent era arm), matching what LC.toEraCBOR/@era (and the client's
      // LC.fromEraCBOR/@era decode) uses.
      w.writeBytes(p.poolId()).writeArrayHeader(dijkstra ? 4 : 3);
      w.writeTag(30).writeArrayHeader(2).writeUInt(num).writeUInt(den); // #6.30([num, den])
      w.writeUInt(p.activeStake()).writeBytes(p.vrf());
      if (dijkstra) {
        if (p.blsState().isPresent()) {
          // cardano-ledger #6381: SJust (BlsKeyState key registeredIn) = [ [key192, epoch] ] —
          // the key WITH its registration epoch, not the bare registered pair.
          BlsKeyState state = p.blsState().get();
          w.writeArrayHeader(1)
              .writeArrayHeader(2)
              .writeBytes(state.publicKey())
              .writeUInt(state.registeredIn());
        } else if (p.blsKey().isPresent()) {
          if (blsKeyStateForm) {
            throw new IllegalStateException(
                "pool "
                    + java.util.HexFormat.of().formatHex(p.poolId())
                    + " carries a bare BLS key with no retained registration epoch, but the "
                    + "12.0.0 (cardano-ledger #6381) form expects BlsKeyState [key192, "
                    + "registeredIn] — refusing to emit [bstr192, bstr96] where a client decodes "
                    + "an epochNo uint");
          }
          // SJust x = encodeListLen 1 <> encCBOR x -- a 1-element array around the raw
          // [bstr96, bstr48] BlsKey bytes already held, verbatim (pre-#6381, e.g. W51A).
          w.writeArrayHeader(1).writeEncoded(p.blsKey().get());
        } else {
          // SNothing contributes an empty array (encodeListLen 0 = 0x80).
          w.writeArrayHeader(0);
        }
      }
    }
    finishVarLen(w, sorted.size());
    // 9df9f98c PoolDistr.pdTotalActiveStake is NonZero Coin (PoolDistr.hs). The empty
    // distribution's Default is knownNonZeroCoin @1, and that is the first example in
    // golden/dijkstra/cbor/querySetSnapshotStakePoolDistr.cbor (`82 a0 01`). A zero sum cannot
    // be encoded; writing 0 is what `dijkstra query stake-distribution` rejects with
    // "Encountered zero while trying to construct a NonZero value".
    w.writeUInt(totalActiveStake == 0 ? 1 : totalActiveStake);
    return w.toByteArray();
  }

  /**
   * As {@link #encodePoolDistr(List, long)}. The row shape follows upstream's era-version gate
   * (cardano-ledger {@code a8202cd7f3} {@code PoolDistr.hs:89-96}: below version 12 every row is 3
   * fields; at 12 every row is 4 fields). Bean's {@code dijkstra} flag selects that encoder
   * version: a pre-Dijkstra caller ({@code dijkstra=false}, including the no-arg overload above)
   * always gets the 3-field form (a registered key is dropped, as the version-12 encoder would
   * never see one — no Conway-era pool can register a BLS key). Only when {@code dijkstra=true}
   * does the 4-field form apply, with a keyless pool's {@code SNothing} as {@code 80}.
   *
   * @param circulation {@code maxLovelaceSupply − reserves} — the shared ratio denominator
   * @param dijkstra whether the caller is Dijkstra-aware; {@code false} selects the pre-12
   *     3-field row form, {@code true} the version-12 4-field form
   */
  static byte[] encodePoolDistr(
      List<IndividualPoolStake> pools, long circulation, boolean dijkstra) {
    long pdTotalActiveStake = 0;
    for (IndividualPoolStake p : pools) {
      pdTotalActiveStake += p.activeStake();
    }
    return encodePoolDistr(pools, circulation, dijkstra, pdTotalActiveStake);
  }

  /** Euclid's GCD of two non-negative longs (for reducing a Haskell {@code Rational}). */
  private static long gcd(long a, long b) {
    while (b != 0) {
      long t = b;
      b = a % b;
      a = t;
    }
    return a;
  }

  /**
   * The <em>deprecated</em> {@code GetStakeDistribution} (tag 5) result: the ouroboros-consensus
   * <em>copy</em> {@code PoolDistr} (the pre-ledger-#4324 copy at {@code ouroboros-consensus-
   * cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Query/Types.hs} at the {@code 0ce94ef21}
   * pin), i.e. a BARE map {@code poolId → [individualPoolStake, individualPoolStakeVrf]} with NO
   * trailing total — a different result type (and codec) from {@code GetStakeDistribution2} (tag
   * 37), whose result is the ledger {@code SL.PoolDistr} 2-list {@code [map, pdTotalActiveStake]}
   * ({@link #encodePoolDistr}).
   *
   * <p>Upstream shape ({@code Query/Types.hs}): {@code IndividualPoolStake} is the 2-field record
   * ({@code individualPoolStake :: Rational}, {@code individualPoolStakeVrf}) at {@code :32-37}
   * with {@code encodeListLen 2 <> encCBOR stake <> encCBOR vrf} at {@code :46-52}, and {@code
   * PoolDistr} is the newtype over the bare {@code Map} at {@code :63-67} (encoding derived, so
   * just the map).
   *
   * <p>The query association ({@code Shelley/Ledger/Query.hs:164-165} vs {@code :365-366})
   * confirms the split: {@code GetStakeDistribution :: ... (PoolDistr (ProtoCrypto proto))} (the
   * copy) versus {@code GetStakeDistribution2 :: ... SL.PoolDistr} (the ledger type). Verified
   * against a stock cardano-node 11.0.1 oracle: its tag-5 reply inner bytes are {@code a3 ...}
   * (bare map, 2-field values), which cardano-cli 10.11.1.0 parses while it rejects the tag-37
   * {@code 82 ...} shape with {@code DeserialiseFailure 3 "expected map len or indef"} (see
   * {@code Regression_n2c37_1_tag5_legacy_pool_distr_shape}).
   *
   * <p>Same row semantics as {@link #encodePoolDistr(List, long)}: keys in unsigned-lexicographic
   * ({@code Ord}) order, each relative stake {@code activeStake / circulation} reduced to lowest
   * terms (the Haskell {@code Rational} normal form; {@code 0} stake is {@code 0 % 1}). The BLS
   * key plays no role here (the copy predates it). The map header follows the same
   * definite-≤-23/indefinite convention as {@code encodeMap}.
   *
   * @param circulation {@code maxLovelaceSupply − reserves} — the shared ratio denominator
   */
  static byte[] encodeLegacyPoolDistr(List<IndividualPoolStake> pools, long circulation) {
    List<IndividualPoolStake> sorted = new ArrayList<>(pools);
    sorted.sort(Comparator.comparing(IndividualPoolStake::poolId, UNSIGNED_BYTES));
    CborWriter w = new CborWriter((int) Math.min(1 << 20, 8L + (long) sorted.size() * 96L));
    writeMapHeader(w, sorted.size());
    for (IndividualPoolStake p : sorted) {
      long num = p.activeStake();
      long den = circulation;
      if (num == 0) {
        den = 1; // 0 % anything normalises to 0 % 1
      } else {
        long g = gcd(num, den);
        num /= g;
        den /= g;
      }
      w.writeBytes(p.poolId()).writeArrayHeader(2);
      w.writeTag(30).writeArrayHeader(2).writeUInt(num).writeUInt(den); // #6.30([num, den])
      w.writeBytes(p.vrf());
    }
    finishVarLen(w, sorted.size());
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
   * {@code GetProposals} result = {@code Seq (GovActionState era)}, encoded from the
   * <b>verbatim</b> ordered {@code GovActionState} CBOR captured from the snapshot's proposals omap
   * (see {@link
   * com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader#loadProposalGovActionStatesRaw}).
   * cardano-ledger serialises a {@code Seq} with the variable-length list convention (definite ≤
   * 23, indefinite otherwise) — the same as a set/map header here — and each element is re-emitted
   * unchanged, so the reply is byte-identical to {@code proposalsActions} on the snapshot
   * proposals. The given list must already be in proposal (insertion) order.
   */
  static byte[] encodeProposals(List<byte[]> govActionStatesRaw) {
    // R5-S2-16: pre-size the writer once — the elements are verbatim CBOR, so the total length
    // is known exactly up front and the buffer never regrows.
    int cap = 10;
    for (byte[] gas : govActionStatesRaw) {
      cap += gas.length;
    }
    CborWriter w = new CborWriter(cap);
    writeSeqHeader(w, govActionStatesRaw.size()); // Seq: ≤23 definite / >23 indefinite, no 258 tag
    for (byte[] gas : govActionStatesRaw) {
      w.writeEncoded(gas); // the GovActionState bytes verbatim (byte-exact)
    }
    finishSeq(w, govActionStatesRaw.size());
    return w.toByteArray();
  }

  /**
   * The reconstructed fields of one {@code GovActionState} for a proposal tabled by a <b>followed
   * block after the snapshot</b> (the residual the snapshot-verbatim path cannot cover): the {@code
   * gasId}, the three role-split vote maps ({@code gasCommitteeVotes} by hot-CC credential, {@code
   * gasDRepVotes} by DRep credential, {@code gasStakePoolVotes} by bare pool key-hash), the
   * <b>verbatim</b> {@code gasProposalProcedure} CBOR captured from the tabling tx body
   * (byte-exact, including the anchor bean's typed model drops), and the two epoch fields the live
   * fold now records — {@code gasProposedIn} = the epoch at tabling and {@code gasExpiresAfter} =
   * {@code gasProposedIn + govActionLifetime} (cardano-ledger {@code Gov.addAction}: {@code
   * gasExpiresAfter = epoch + gaExpiry}).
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
   * Encode one {@code GovActionState} from its reconstructed fields, byte-identical to
   * cardano-ledger {@code EncCBOR (GovActionState)} (released 7-field form — {@code [gasId,
   * gasCommitteeVotes, gasDRepVotes, gasStakePoolVotes, gasProposalProcedure, gasProposedIn,
   * gasExpiresAfter]}). The vote maps use the {@code encodeMap} convention (definite ≤ 23 /
   * indefinite otherwise) with keys in {@code Map (Ord)} order: committee/DRep credentials in
   * credential {@code Ord} (script before key, then hash bytes) and pool votes by unsigned
   * key-hash. The {@code gasProposalProcedure} is the stock encoding of the held procedure ({@link
   * com.zw3rk.bean.ledger.conway.StockShapes#PROPOSAL_PROCEDURE}, WS80), and the two epochs
   * are plain uints. Used for proposals tabled AFTER the snapshot, which the snapshot-verbatim path
   * ({@link #encodeProposals}) cannot serve.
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
    // gasProposalProcedure — as a stock node encodes the decoded procedure (WS80): bean holds the
    // transaction's bytes, a stock node re-encodes (Procedures.hs:574-581 at a8202cd7f3).
    w.writeEncoded(
        com.zw3rk.bean.ledger.conway.StockCbor.reencode(
            com.zw3rk.bean.ledger.conway.StockShapes.proposalProcedure(
                com.zw3rk.bean.ledger.conway.LeiosPrototype.active()),
            gas.rawProcedure()));
    // gasProposedIn, gasExpiresAfter.
    w.writeUInt(gas.proposedIn()).writeUInt(gas.expiresAfter());
    return w.toByteArray();
  }

  /**
   * A {@code Map (Credential _) Vote} in credential {@code Ord} order, {@code encodeMap}
   * convention.
   */
  private static void writeVoteCredentialMap(
      CborWriter w, Map<Credential, com.zw3rk.bean.ledger.conway.Governance.Vote> votes) {
    // Zero-clone ledger order — same encoded bytes as the old hash-decorated sort.
    List<Map.Entry<Credential, com.zw3rk.bean.ledger.conway.Governance.Vote>> entries =
        new ArrayList<>(votes.entrySet());
    entries.sort(Map.Entry.comparingByKey(Credential.LEDGER_ORDER));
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
   *
   * <p>Zero-clone: sorted by {@link Credential#LEDGER_ORDER}, which compares the backing hashes
   * directly — the same order (and bytes) as sorting hash-decorated entries.
   */
  private static <V> void writeCredentialMap(
      CborWriter w, Map<Credential, V> map, ValueWriter<V> writeValue) {
    // Zero-clone ledger order — same encoded bytes as the old hash-decorated sort.
    List<Map.Entry<Credential, V>> entries = new ArrayList<>(map.entrySet());
    entries.sort(Map.Entry.comparingByKey(Credential.LEDGER_ORDER));
    writeMapHeader(w, entries.size());
    for (var e : entries) {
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

  /**
   * Append a cardano-ledger {@code Set} ({@code encodeSet}): the {@code 258} set tag then a
   * <em>definite</em>-length array of the (already-sorted) elements — always, regardless of size.
   * The {@code 0xd9 0x0102} tag prefixes the array and the length is exact (never indefinite).
   */
  private static <T> void writeSet258(
      CborWriter w, List<T> sortedElements, ValueWriter<T> writeOne) {
    w.writeTag(SET_TAG).writeArrayHeader(sortedElements.size());
    for (T e : sortedElements) {
      writeOne.write(w, e);
    }
  }

  /**
   * Seq/list header: definite array if ≤ 23, else indefinite — matching {@code Encoder.encodeSeq}
   * (the {@code GetProposals} {@code Seq (GovActionState)} convention). Pair with {@link
   * #finishSeq}.
   */
  private static void writeSeqHeader(CborWriter w, int size) {
    if (size <= LENGTH_THRESHOLD) {
      w.writeArrayHeader(size);
    } else {
      w.beginIndefiniteArray(); // 0x9f …
    }
  }

  /** Close an indefinite-length Seq with a break byte; a no-op for the definite form. */
  private static void finishSeq(CborWriter w, int size) {
    if (size > LENGTH_THRESHOLD) {
      w.writeBreak();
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

  /** Close an indefinite-length map with a break byte; a no-op for the definite form. */
  private static void finishVarLen(CborWriter w, int size) {
    if (size > LENGTH_THRESHOLD) {
      w.writeBreak();
    }
  }
}
