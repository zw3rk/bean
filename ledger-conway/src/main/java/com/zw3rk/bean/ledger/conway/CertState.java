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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.StrictCborReader;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The Conway certificate state — the delegation/pool/deposit/DRep state folded from the chain
 * (HE-B2 skeleton, {@code lode/plan/certstate.md}). This is the <b>B2.1 immutable skeleton</b>: the
 * core maps and a value-style fold. Wiring the full {@link Certificates} decode (all 17 cert tags),
 * committee/gov-action state, the snapshot rotation, and the cardano-node cross-check are the later
 * sub-plan steps (B2.2–B2.7).
 *
 * <p><b>Immutable value.</b> Every {@code applyX}/{@code with} returns a new {@code CertState}; the
 * maps are defensively copied. This is what lets a follower checkpoint it per block and roll it
 * back precisely on a reorg (the same discipline as {@code GovernanceTracker}/{@code
 * LedgerStateTracker}), and share it freely across virtual threads.
 *
 * <p><b>Deposits are recorded, not recomputed.</b> Conway refunds the deposit that was
 * <em>paid</em> (per registered credential/pool/DRep), not the current protocol parameter — so each
 * map stores the paid amount, which conservation (HE-B4) reads.
 *
 * <p>Pool ids are keyed by lowercase hex (a 28-byte hash is not a content-comparable map key as a
 * raw {@code byte[]}); stake/DRep credentials key directly on {@link Credential} (which
 * content-compares its hash).
 */
public record CertState(
    Map<Credential, Long> stakeDeposits,
    Map<Credential, String> delegations,
    Map<String, Long> poolDeposits,
    Map<Credential, Long> drepDeposits,
    Map<Credential, Cert.DRep> voteDelegations,
    Map<String, String> poolVrfKeyHashes,
    Map<String, String> poolFutureVrfKeyHashes) {

  /** The empty state (no registrations) — the bootstrap value before any cert is folded. */
  public static final CertState EMPTY =
      new CertState(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of());

  /**
   * WS53 back-compat: every pre-WS53 caller built a {@link CertState} from the five original
   * components. Kept so those call sites — production seams that do not (yet) seed VRF-key-hash
   * membership ({@code certStateAt}'s point-in-time reconstruction, {@link #registeredPools}, and a
   * fixed test/tool fixture) and the pre-existing regression fixtures that construct one directly —
   * need no change: an instance built this way carries no VRF-key-hash tracking of its own, so
   * {@link #poolVrfKeyHashes} / {@link #poolFutureVrfKeyHashes} are empty and {@link #applyCert}'s
   * {@code PoolRegister} bookkeeping (WS53) starts fresh from it — inert, never a false reject,
   * exactly like every other optional context in this projection.
   */
  public CertState(
      Map<Credential, Long> stakeDeposits,
      Map<Credential, String> delegations,
      Map<String, Long> poolDeposits,
      Map<Credential, Long> drepDeposits,
      Map<Credential, Cert.DRep> voteDelegations) {
    this(
        stakeDeposits,
        delegations,
        poolDeposits,
        drepDeposits,
        voteDelegations,
        Map.of(),
        Map.of());
  }

  /**
   * A stake/DRep deposit value meaning <b>registered, but this projection does not know what it
   * paid</b>. A deposit is a {@code coin = uint} on the wire, so a negative value cannot collide
   * with a real one.
   *
   * <p>It exists because membership and amount have different availability. A targeted validation
   * projection ({@code LedgerStateTracker.validationCertState}, {@link LedgerState#certStateAt})
   * always knows whether a credential is registered, but not always what it deposited: a credential
   * registered by the deprecated tag-0 cert records no coin, a bootstrap snapshot seeds stake
   * deposits but not DRep ones, and the point-in-time reconstruction journals registration flags
   * without amounts. Those projections used to store {@code 0L}, which reads as "deposited nothing"
   * — and a refund check comparing against it would reject every honest deregistration.
   *
   * <p>Read amounts through {@link #stakeDeposit(Credential)} / {@link #drepDeposit(Credential)},
   * which map this to an empty {@link OptionalLong}, so "unknown" can never be mistaken for "zero".
   * Empty means <em>fall back to the parameter bound</em>, never <em>reject</em>. L-REFUND.
   */
  public static final long DEPOSIT_UNKNOWN = -1L;

  /** Defensive immutable copies (rejects null values, per {@link Map#copyOf}). */
  public CertState {
    stakeDeposits = Map.copyOf(stakeDeposits);
    delegations = Map.copyOf(delegations);
    poolDeposits = Map.copyOf(poolDeposits);
    drepDeposits = Map.copyOf(drepDeposits);
    voteDelegations = Map.copyOf(voteDelegations);
    poolVrfKeyHashes = Map.copyOf(poolVrfKeyHashes);
    poolFutureVrfKeyHashes = Map.copyOf(poolFutureVrfKeyHashes);
  }

  // ---- folds (each returns a new value) ------------------------------------------------------

  /** Register a stake credential, recording the key deposit it paid. */
  public CertState registerStakeKey(Credential cred, long deposit) {
    return new CertState(
        put(stakeDeposits, cred, deposit),
        delegations,
        poolDeposits,
        drepDeposits,
        voteDelegations,
        poolVrfKeyHashes,
        poolFutureVrfKeyHashes);
  }

  /** Unregister a stake credential — removes its deposit, pool delegation, and vote delegation. */
  public CertState unregisterStakeKey(Credential cred) {
    return new CertState(
        remove(stakeDeposits, cred),
        remove(delegations, cred),
        poolDeposits,
        drepDeposits,
        remove(voteDelegations, cred),
        poolVrfKeyHashes,
        poolFutureVrfKeyHashes);
  }

  /** Delegate a (registered) stake credential to a pool (hex id). */
  public CertState delegate(Credential cred, String poolIdHex) {
    return new CertState(
        stakeDeposits,
        put(delegations, cred, poolIdHex),
        poolDeposits,
        drepDeposits,
        voteDelegations,
        poolVrfKeyHashes,
        poolFutureVrfKeyHashes);
  }

  /**
   * Delegate a (registered) stake credential's voting power to a {@link Cert.DRep} (the foundation
   * for the live DRep-stake distribution, HE-B1). A {@code Cred} DRep, or the predefined {@code
   * AlwaysAbstain}/{@code AlwaysNoConfidence} buckets.
   */
  public CertState delegateVote(Credential cred, Cert.DRep drep) {
    return new CertState(
        stakeDeposits,
        delegations,
        poolDeposits,
        drepDeposits,
        put(voteDelegations, cred, drep),
        poolVrfKeyHashes,
        poolFutureVrfKeyHashes);
  }

  /**
   * Register (or re-register) a pool, recording the pool deposit it paid. Deposit-only: leaves
   * VRF-key-hash tracking untouched. {@link #applyCert}'s {@code PoolRegister} case does not call
   * this directly — it calls {@link #applyPoolRegisterCert}, which folds the deposit AND the WS53
   * VRF bookkeeping together — so this stays the plain, VRF-agnostic fold the pre-WS53 callers
   * (including tests exercising deposit/membership alone) already use.
   */
  public CertState registerPool(String poolIdHex, long deposit) {
    return new CertState(
        stakeDeposits,
        delegations,
        put(poolDeposits, poolIdHex, deposit),
        drepDeposits,
        voteDelegations,
        poolVrfKeyHashes,
        poolFutureVrfKeyHashes);
  }

  /** Retire a pool — removes it from the registered set (the deposit refund is the caller's). */
  public CertState retirePool(String poolIdHex) {
    return new CertState(
        stakeDeposits,
        delegations,
        remove(poolDeposits, poolIdHex),
        drepDeposits,
        voteDelegations,
        poolVrfKeyHashes,
        poolFutureVrfKeyHashes);
  }

  /** Register a DRep, recording its deposit. */
  public CertState registerDRep(Credential cred, long deposit) {
    return new CertState(
        stakeDeposits,
        delegations,
        poolDeposits,
        put(drepDeposits, cred, deposit),
        voteDelegations,
        poolVrfKeyHashes,
        poolFutureVrfKeyHashes);
  }

  /** Unregister a DRep. */
  public CertState unregisterDRep(Credential cred) {
    return new CertState(
        stakeDeposits,
        delegations,
        poolDeposits,
        remove(drepDeposits, cred),
        voteDelegations,
        poolVrfKeyHashes,
        poolFutureVrfKeyHashes);
  }

  /**
   * Fold a {@code PoolRegister} certificate's full effect: the deposit ({@link #registerPool}'s
   * existing semantics) AND the POOL Sum 6 VRF-key-hash bookkeeping (cardano-ledger {@code
   * a8202cd7f3}, {@code Shelley/Rules/Pool.hs:264-306}) that {@link LedgerValidator
   * #requirePoolVrfKeyNotDuplicated} judges against (WS53; WS51 finding H1).
   *
   * <p>A brand-new pool id (absent from {@link #poolDeposits}, mirroring upstream's {@code
   * Map.lookup sppId psStakePools == Nothing}) claims {@code vrfHex} as its ACTIVE vrf immediately
   * ({@code psVRFKeyHashesL %~ Map.insert sppVrf 1}, Pool.hs:266-268). An already-known pool id — a
   * re-registration — stages {@code vrfHex} as its FUTURE (POOLREAP-pending) vrf, which simply
   * <em>replaces</em> whatever it had staged before: this map holds at most one current entry per
   * pool id, so overwriting the old value is exactly upstream's {@code updateFutureVRFKeyHash}
   * deleting the superseded future vrf from {@code psVRFKeyHashes} before inserting the new one
   * (Pool.hs:283-293) — the old value is no longer present in {@link #poolFutureVrfKeyHashes} once
   * put() has overwritten the entry, so it reads as "no longer claimed" with no separate removal
   * step.
   */
  private CertState applyPoolRegisterCert(String poolIdHex, long deposit, String vrfHex) {
    boolean isNewPool = !poolDeposits.containsKey(poolIdHex);
    return new CertState(
        stakeDeposits,
        delegations,
        // LED8-2: a re-registration preserves the deposit the original registration paid
        // (upstream Shelley/Rules/Pool.hs:262-306 keeps the stake pool's deposit on re-register;
        // only a new pool records one). Overwriting it refunded the wrong amount at retirement.
        isNewPool ? put(poolDeposits, poolIdHex, deposit) : poolDeposits,
        drepDeposits,
        voteDelegations,
        isNewPool ? put(poolVrfKeyHashes, poolIdHex, vrfHex) : poolVrfKeyHashes,
        isNewPool ? poolFutureVrfKeyHashes : put(poolFutureVrfKeyHashes, poolIdHex, vrfHex));
  }

  // ---- fold the decoded certificates (B2.2) --------------------------------------------------

  /**
   * Fold a transaction's {@link Certificates} (in order) into the state (HE-B2.2). Immediate-effect
   * certs — stake/DRep registration, delegation, pool registration — update the maps here;
   * scheduled or governance-VState certs (pool retirement, committee hot-key/resign, DRep anchor
   * update) are no-ops on these core maps and are applied by the later VState/epoch-boundary steps
   * (B2.7). {@code keyDeposit}/{@code poolDeposit}/{@code drepDeposit} are the protocol-parameter
   * defaults used when a cert does not carry its own deposit (Conway records the deposit that was
   * paid, which HE-B4 conservation reads).
   */
  public CertState applyCertificates(
      Certificates certs, long keyDeposit, long poolDeposit, long drepDeposit) {
    CertState s = this;
    for (Cert c : certs.certs()) {
      s = s.applyCert(c, keyDeposit, poolDeposit, drepDeposit);
    }
    return s;
  }

  /** Fold one certificate. Package-visible for unit testing the per-cert effect. */
  CertState applyCert(Cert c, long keyDeposit, long poolDeposit, long drepDeposit) {
    return switch (c) {
      case Cert.RegStaking r -> registerStakeKey(r.stake(), r.deposit().orElse(keyDeposit));
      case Cert.UnRegStaking u -> unregisterStakeKey(u.stake());
      case Cert.DelegStaking d -> delegateTo(d.stake(), d.delegatee());
      case Cert.RegDeleg r ->
          registerStakeKey(r.stake(), r.deposit()).delegateTo(r.stake(), r.delegatee());
      case Cert.RegDRep r -> registerDRep(r.drep(), r.deposit());
      case Cert.UnRegDRep u -> unregisterDRep(u.drep());
      case Cert.PoolRegister p ->
          applyPoolRegisterCert(
              java.util.HexFormat.of().formatHex(p.poolId()),
              poolDeposit,
              java.util.HexFormat.of().formatHex(p.vrfKeyHash()));
      // Scheduled / governance VState — no immediate effect on these core maps (applied in B2.7):
      case Cert.UpdateDRep ignored -> this;
      case Cert.PoolRetire ignored -> this; // retirement is applied at the scheduled epoch boundary
      case Cert.AuthHotCommittee ignored -> this;
      case Cert.ResignColdCommittee ignored -> this;
      // The Leios voting-key registration (on-chain tag 19) touches none of these core maps: it
      // neither registers nor delegates nor deposits, it only sets the pool's BLS key. That key
      // lives in LedgerState#putPoolLeiosKey, alongside the pool's other registration state.
      case Cert.LeiosKeyRegister ignored -> this;
    };
  }

  private CertState delegateTo(Credential stake, Cert.Delegatee delegatee) {
    return switch (delegatee) {
      case Cert.Delegatee.Stake s ->
          delegate(stake, java.util.HexFormat.of().formatHex(s.poolId()));
      // Stake-and-vote sets BOTH the pool and the DRep target (HE-B1 DRep-stake foundation).
      case Cert.Delegatee.StakeVote sv ->
          delegate(stake, java.util.HexFormat.of().formatHex(sv.poolId()))
              .delegateVote(stake, sv.drep());
      // Vote-only delegation sets the DRep target, no pool.
      case Cert.Delegatee.Vote v -> delegateVote(stake, v.drep());
    };
  }

  // ---- queries (the consumers: HE-B3 gov-state checks, HE-B4 conservation) --------------------

  /** Whether a stake credential is registered (DState membership). */
  public boolean isStakeRegistered(Credential cred) {
    return stakeDeposits.containsKey(cred);
  }

  /** The pool (hex id) a credential is delegated to, if any. */
  public Optional<String> delegationOf(Credential cred) {
    return Optional.ofNullable(delegations.get(cred));
  }

  /** Whether a pool (hex id) is registered (PState membership). */
  public boolean isPoolRegistered(String poolIdHex) {
    return poolDeposits.containsKey(poolIdHex);
  }

  /**
   * Build the validation snapshot used by pool-registration conservation from the live registered
   * pool set. Deposit values are membership markers here: conservation asks only whether a pool was
   * already registered, while the current protocol parameter supplies the amount for a new pool.
   */
  public static CertState registeredPools(java.util.Set<String> poolIds) {
    Map<String, Long> pools = new HashMap<>();
    for (String poolId : poolIds) {
      pools.put(poolId, 0L);
    }
    return new CertState(Map.of(), Map.of(), pools, Map.of(), Map.of());
  }

  /** The deposit recorded for a registered pool — the amount conservation refunds (HE-B4). */
  public OptionalLong poolDeposit(String poolIdHex) {
    Long d = poolDeposits.get(poolIdHex);
    return d == null ? OptionalLong.empty() : OptionalLong.of(d);
  }

  /**
   * The deposit recorded for a registered stake credential — the amount a deregistration refunds.
   *
   * <p>Empty when the credential is not registered <em>or</em> when this projection carries it as
   * {@link #DEPOSIT_UNKNOWN}. This is the accessor a refund check must use: upstream's {@code
   * checkInvalidRefund} compares a deregistration's declared refund against {@code accountState ^.
   * depositAccountStateL}, and the difference between "deposited nothing" and "we do not know"
   * decides between a correct rejection and a false one (L-REFUND).
   */
  public OptionalLong stakeDeposit(Credential cred) {
    return recorded(stakeDeposits.get(cred));
  }

  /**
   * The deposit recorded for a registered DRep — the tag-17 twin of {@link
   * #stakeDeposit(Credential)}, with the same {@link #DEPOSIT_UNKNOWN} contract (L-REFUND).
   */
  public OptionalLong drepDeposit(Credential cred) {
    return recorded(drepDeposits.get(cred));
  }

  /** Absent or {@link #DEPOSIT_UNKNOWN} → empty; both mean "fall back", never "reject". */
  private static OptionalLong recorded(Long deposit) {
    return deposit == null || deposit == DEPOSIT_UNKNOWN
        ? OptionalLong.empty()
        : OptionalLong.of(deposit);
  }

  /** Whether a DRep is registered (VState membership) — for DisallowedVoters (HE-B3). */
  public boolean isDRepRegistered(Credential cred) {
    return drepDeposits.containsKey(cred);
  }

  /** The {@link Cert.DRep} a stake credential has delegated its voting power to, if any (HE-B1). */
  public Optional<Cert.DRep> voteDelegationOf(Credential cred) {
    return Optional.ofNullable(voteDelegations.get(cred));
  }

  /**
   * The DRep registrations a multi-transaction <b>pass</b> validates against: an immutable {@link
   * CertState} snapshot of the tip plus the {@code reg_drep_cert} / {@code unreg_drep_cert}
   * certificates of the transactions the pass has already accepted.
   *
   * <p>It is the DRep twin of {@link RewardAccountView.Overlay}, and exists for the same reason. A
   * snapshot alone lets two held transactions each deregister the same DRep: judged independently
   * both find it registered, both are packed, and the second is {@code ConwayDRepNotRegistered} in
   * the block. The snapshot supplies one instant, this overlay supplies the order.
   *
   * <p>Folding a certificate here costs one map write. Folding it into the {@link CertState} itself
   * copies a map per certificate, which a pass over many held transactions cannot afford.
   *
   * <p>The snapshot must have been asked about every DRep the pass reads ({@link
   * LedgerValidator#drepCredentials}): a targeted projection answers "not registered" for a
   * credential nobody requested. Mutable and <b>not</b> thread-safe: one pass, one thread.
   */
  public static final class DRepRegistrations {

    private final CertState tip;
    private final Map<Credential, Boolean> effects = new HashMap<>();

    public DRepRegistrations(CertState tip) {
      this.tip = java.util.Objects.requireNonNull(tip, "tip");
    }

    /** Whether {@code drep} is registered given the tip and the pass so far. */
    public boolean isRegistered(Credential drep) {
      Boolean effect = effects.get(drep);
      return effect != null ? effect : tip.isDRepRegistered(drep);
    }

    /** Fold an accepted transaction's DRep registrations and deregistrations in, in order. */
    public void applyValidated(Transaction tx) {
      for (Cert cert : tx.certificates().certs()) {
        switch (cert) {
          case Cert.RegDRep registration -> effects.put(registration.drep(), true);
          case Cert.UnRegDRep deregistration -> effects.put(deregistration.drep(), false);
          default -> {
            // No other certificate changes which DReps are registered.
          }
        }
      }
    }
  }

  // ---- persistence (B2.6) --------------------------------------------------------------------

  // Order credentials deterministically (key < script, then hash unsigned) so encode() is
  // byte-deterministic — a reloaded state re-encodes identically, like the UTxO snapshot.
  private static final Comparator<Credential> CRED_ORDER =
      Comparator.comparing((Credential c) -> c.isScript())
          .thenComparing(Credential::hash, Arrays::compareUnsigned);

  /**
   * Serialize to deterministic CBOR so a follower can persist the cert state alongside its UTxO
   * snapshot and reload it on resume without re-folding from genesis (HE-B2.6, bean-side). The
   * format is its own versioned blob, independent of {@link LedgerSnapshot}:
   *
   * <pre>
   *   v2: [ 2(version), [stakeEntry*], [delegEntry*], [poolEntry*], [drepEntry*], [voteEntry*] ]
   *   v2+LED8-2: the v2 array with [vrfEntry*] and [futureVrfEntry*] appended (8 elements);
   *       written only while either VRF-key-hash map is non-empty, so the v2 encoding is
   *       byte-identical otherwise
   *   v1: [ 1(version), [stakeEntry*], [delegEntry*], [poolEntry*], [drepEntry*] ] (read-compatible)
   *   stake/drepEntry = [ credTag, credHash, deposit ]   credTag: 1 key, 2 script
   *   delegEntry      = [ credTag, credHash, poolId ]
   *   poolEntry       = [ poolId, deposit ]
   *   voteEntry       = [ credTag, credHash, drepKind, drepCredTag?, drepCredHash? ]
   *                       drepKind: 0 Cred(+credTag,credHash), 1 AlwaysAbstain, 2 AlwaysNoConfidence
   * </pre>
   */
  public byte[] encode() {
    CborWriter w = new CborWriter();
    // LED8-2: while neither VRF-key-hash map carries an entry the codec keeps the 6-element
    // [2, deposits, pools, poolDeposits, drepDeposits, rewards] array, so every pre-existing
    // encoding is byte-identical. With either map non-empty it emits the 8-element array with the
    // two trailing string-to-bytes maps, which decode() reads back.
    boolean extended = !poolVrfKeyHashes.isEmpty() || !poolFutureVrfKeyHashes.isEmpty();
    w.writeArrayHeader(extended ? 8 : 6);
    w.writeUInt(2); // version
    writeCredLongMap(w, stakeDeposits);
    writeDelegations(w);
    writePoolDeposits(w);
    writeCredLongMap(w, drepDeposits);
    writeVoteDelegations(w);
    if (extended) {
      writeStringBytesMap(w, poolVrfKeyHashes);
      writeStringBytesMap(w, poolFutureVrfKeyHashes);
    }
    return w.toByteArray();
  }

  /**
   * Reload a state produced by {@link #encode} (accepts the v1 format, the 6-element v2 format, and
   * the 8-element v2 format with the two VRF-key-hash maps).
   */
  public static CertState decode(byte[] bytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(bytes));
    long arity = r.readArrayHeader();
    long version = r.readUInt();
    if (version != 1 && version != 2) {
      throw new IllegalStateException("unknown cert-state version " + version);
    }
    Map<Credential, Long> stake = readCredLongMap(r);
    Map<Credential, String> deleg = readDelegations(r);
    Map<String, Long> pools = readPoolDeposits(r);
    Map<Credential, Long> dreps = readCredLongMap(r);
    Map<Credential, Cert.DRep> votes = version >= 2 ? readVoteDelegations(r) : Map.of();
    Map<String, String> vrfKeyHashes = Map.of();
    Map<String, String> futureVrfKeyHashes = Map.of();
    if (arity == 8) {
      if (version != 2) {
        throw new IllegalStateException(
            "cert-state version " + version + " carries no VRF key-hash maps");
      }
      vrfKeyHashes = readStringBytesMap(r);
      futureVrfKeyHashes = readStringBytesMap(r);
    }
    return new CertState(stake, deleg, pools, dreps, votes, vrfKeyHashes, futureVrfKeyHashes);
  }

  private static void writeCredLongMap(CborWriter w, Map<Credential, Long> m) {
    List<Map.Entry<Credential, Long>> es = new ArrayList<>(m.entrySet());
    es.sort(Map.Entry.comparingByKey(CRED_ORDER));
    w.writeArrayHeader(es.size());
    for (Map.Entry<Credential, Long> e : es) {
      Credential c = e.getKey();
      w.writeArrayHeader(3)
          .writeUInt(c.isScript() ? 2 : 1)
          .writeBytes(c.hash())
          .writeUInt(e.getValue());
    }
  }

  private void writeDelegations(CborWriter w) {
    List<Map.Entry<Credential, String>> es = new ArrayList<>(delegations.entrySet());
    es.sort(Map.Entry.comparingByKey(CRED_ORDER));
    w.writeArrayHeader(es.size());
    for (Map.Entry<Credential, String> e : es) {
      Credential c = e.getKey();
      w.writeArrayHeader(3)
          .writeUInt(c.isScript() ? 2 : 1)
          .writeBytes(c.hash())
          .writeBytes(HexFormat.of().parseHex(e.getValue()));
    }
  }

  private void writePoolDeposits(CborWriter w) {
    List<Map.Entry<String, Long>> es = new ArrayList<>(poolDeposits.entrySet());
    es.sort(Map.Entry.comparingByKey());
    w.writeArrayHeader(es.size());
    for (Map.Entry<String, Long> e : es) {
      w.writeArrayHeader(2).writeBytes(HexFormat.of().parseHex(e.getKey())).writeUInt(e.getValue());
    }
  }

  private static Map<Credential, Long> readCredLongMap(CborReader r) {
    long n = r.readArrayHeader();
    Map<Credential, Long> m = new HashMap<>();
    for (long i = 0; i < n; i++) {
      r.readArrayHeader();
      m.put(readCred(r), r.readUInt());
    }
    return m;
  }

  private static Map<Credential, String> readDelegations(CborReader r) {
    long n = r.readArrayHeader();
    Map<Credential, String> m = new HashMap<>();
    for (long i = 0; i < n; i++) {
      r.readArrayHeader();
      Credential c = readCred(r);
      m.put(c, HexFormat.of().formatHex(CborSegments.bytes(r.readByteString())));
    }
    return m;
  }

  private static Map<String, Long> readPoolDeposits(CborReader r) {
    long n = r.readArrayHeader();
    Map<String, Long> m = new HashMap<>();
    for (long i = 0; i < n; i++) {
      r.readArrayHeader();
      m.put(HexFormat.of().formatHex(CborSegments.bytes(r.readByteString())), r.readUInt());
    }
    return m;
  }

  /** LED8-2: the VRF-key-hash maps, keyed by pool-id hex with 32-byte VRF key-hash values. */
  private static void writeStringBytesMap(CborWriter w, Map<String, String> m) {
    List<Map.Entry<String, String>> es = new ArrayList<>(m.entrySet());
    es.sort(Map.Entry.comparingByKey());
    w.writeArrayHeader(es.size());
    for (Map.Entry<String, String> e : es) {
      w.writeArrayHeader(2)
          .writeBytes(HexFormat.of().parseHex(e.getKey()))
          .writeBytes(HexFormat.of().parseHex(e.getValue()));
    }
  }

  /** LED8-2: read back {@link #writeStringBytesMap}. */
  private static Map<String, String> readStringBytesMap(CborReader r) {
    long n = r.readArrayHeader();
    Map<String, String> m = new HashMap<>();
    for (long i = 0; i < n; i++) {
      r.readArrayHeader();
      String key = HexFormat.of().formatHex(CborSegments.bytes(r.readByteString()));
      String value = HexFormat.of().formatHex(CborSegments.bytes(r.readByteString()));
      if (m.putIfAbsent(key, value) != null) {
        throw new IllegalStateException("duplicate VRF key-hash entry for pool " + key);
      }
    }
    return m;
  }

  private void writeVoteDelegations(CborWriter w) {
    List<Map.Entry<Credential, Cert.DRep>> es = new ArrayList<>(voteDelegations.entrySet());
    es.sort(Map.Entry.comparingByKey(CRED_ORDER));
    w.writeArrayHeader(es.size());
    for (Map.Entry<Credential, Cert.DRep> e : es) {
      Credential c = e.getKey();
      switch (e.getValue()) {
        case Cert.DRep.Cred cd -> {
          Credential dc = cd.credential();
          w.writeArrayHeader(5)
              .writeUInt(c.isScript() ? 2 : 1)
              .writeBytes(c.hash())
              .writeUInt(0)
              .writeUInt(dc.isScript() ? 2 : 1)
              .writeBytes(dc.hash());
        }
        case Cert.DRep.AlwaysAbstain ignored ->
            w.writeArrayHeader(3).writeUInt(c.isScript() ? 2 : 1).writeBytes(c.hash()).writeUInt(1);
        case Cert.DRep.AlwaysNoConfidence ignored ->
            w.writeArrayHeader(3).writeUInt(c.isScript() ? 2 : 1).writeBytes(c.hash()).writeUInt(2);
      }
    }
  }

  private static Map<Credential, Cert.DRep> readVoteDelegations(CborReader r) {
    long n = r.readArrayHeader();
    Map<Credential, Cert.DRep> m = new HashMap<>();
    for (long i = 0; i < n; i++) {
      r.readArrayHeader();
      Credential c = readCred(r);
      int kind = new StrictCborReader(r).readSmallTag(2); // D-REFTYPE: checked, not narrowed
      Cert.DRep drep =
          switch (kind) {
            case 0 -> new Cert.DRep.Cred(readCred(r));
            case 1 -> new Cert.DRep.AlwaysAbstain();
            case 2 -> new Cert.DRep.AlwaysNoConfidence();
            default -> throw new IllegalStateException("unknown DRep kind " + kind);
          };
      m.put(c, drep);
    }
    return m;
  }

  private static Credential readCred(CborReader r) {
    // D-REFTYPE: encode() writes 1 (key) or 2 (script); 0x1_0000_0002 used to read as script.
    int tag = new StrictCborReader(r).readSmallTag(2);
    byte[] hash = CborSegments.bytes(r.readByteString());
    return tag == 2 ? Credential.scriptHash(hash) : Credential.keyHash(hash);
  }

  // ---- helpers ------------------------------------------------------------------------------

  private static <K, V> Map<K, V> put(Map<K, V> base, K key, V value) {
    Map<K, V> next = new HashMap<>(base);
    next.put(key, value);
    return next;
  }

  private static <K, V> Map<K, V> remove(Map<K, V> base, K key) {
    if (!base.containsKey(key)) {
      return base;
    }
    Map<K, V> next = new HashMap<>(base);
    next.remove(key);
    return next;
  }
}
