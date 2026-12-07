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
import java.lang.foreign.ValueLayout;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Supplier;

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
    Map<String, String> poolFutureVrfKeyHashes,
    Map<String, String> poolBlsKeys,
    Map<String, String> poolFutureBlsKeys,
    Map<String, String> poolParamsFingerprints,
    Map<String, String> poolFutureParamsFingerprints,
    ConstitutionalCommitteeState committee) {

  /**
   * The empty state (no registrations) — the bootstrap value before any cert is folded. Its
   * committee is {@link ConstitutionalCommitteeState#UNKNOWN}: nothing is wired.
   */
  public static final CertState EMPTY =
      new CertState(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of());

  /**
   * NDC-4 back-compat: every caller that predates the committee seam built a {@link CertState} from
   * the seven stake/pool/DRep/VRF components. Kept so those call sites compile unchanged; the
   * instance carries {@link ConstitutionalCommitteeState#UNKNOWN} (no committee wired), on which
   * the committee rules neither judge nor count.
   */
  public CertState(
      Map<Credential, Long> stakeDeposits,
      Map<Credential, String> delegations,
      Map<String, Long> poolDeposits,
      Map<Credential, Long> drepDeposits,
      Map<Credential, Cert.DRep> voteDelegations,
      Map<String, String> poolVrfKeyHashes,
      Map<String, String> poolFutureVrfKeyHashes) {
    this(
        stakeDeposits,
        delegations,
        poolDeposits,
        drepDeposits,
        voteDelegations,
        poolVrfKeyHashes,
        poolFutureVrfKeyHashes,
        Map.of(),
        Map.of(),
        Map.of(),
        Map.of(),
        ConstitutionalCommitteeState.UNKNOWN);
  }

  /**
   * W49 back-compat: every pre-W49 caller built a {@link CertState} from the seven stake/pool/DRep
   * components above. Kept so those call sites compile unchanged: an instance built this way
   * carries no BLS-key tracking of its own, so {@link #poolBlsKeys} / {@link #poolFutureBlsKeys}
   * are empty and the W49 duplicate-key rule ({@code BlsKeyAlreadyRegistered}) starts fresh from it
   * — inert, never a false reject, exactly like the VRF maps before WS53.
   */
  public CertState(
      Map<Credential, Long> stakeDeposits,
      Map<Credential, String> delegations,
      Map<String, Long> poolDeposits,
      Map<Credential, Long> drepDeposits,
      Map<Credential, Cert.DRep> voteDelegations,
      Map<String, String> poolVrfKeyHashes,
      Map<String, String> poolFutureVrfKeyHashes,
      Map<String, String> poolBlsKeys,
      Map<String, String> poolFutureBlsKeys) {
    this(
        stakeDeposits,
        delegations,
        poolDeposits,
        drepDeposits,
        voteDelegations,
        poolVrfKeyHashes,
        poolFutureVrfKeyHashes,
        poolBlsKeys,
        poolFutureBlsKeys,
        Map.of(),
        Map.of(),
        ConstitutionalCommitteeState.UNKNOWN);
  }

  /**
   * Pool-parameter back-compat: every caller that predates the Dijkstra pool-owner witness rule
   * built a {@link CertState} from the BLS maps and a committee. Kept so those call sites compile
   * unchanged: an instance built this way tracks no pool parameters, so {@link
   * #poolOwnersWitnessRequired} answers {@code true} for every certificate (the owners must sign,
   * the rule every era before Dijkstra uses) — never a false accept.
   */
  public CertState(
      Map<Credential, Long> stakeDeposits,
      Map<Credential, String> delegations,
      Map<String, Long> poolDeposits,
      Map<Credential, Long> drepDeposits,
      Map<Credential, Cert.DRep> voteDelegations,
      Map<String, String> poolVrfKeyHashes,
      Map<String, String> poolFutureVrfKeyHashes,
      Map<String, String> poolBlsKeys,
      Map<String, String> poolFutureBlsKeys,
      ConstitutionalCommitteeState committee) {
    this(
        stakeDeposits,
        delegations,
        poolDeposits,
        drepDeposits,
        voteDelegations,
        poolVrfKeyHashes,
        poolFutureVrfKeyHashes,
        poolBlsKeys,
        poolFutureBlsKeys,
        Map.of(),
        Map.of(),
        committee);
  }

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

  /**
   * Defensive immutable copies (rejects null values, per {@link Map#copyOf}), with ONE exception:
   * when every map is a live view of an {@link Accumulator} (only {@code Builder.live()} builds
   * that), they are kept as they are, since their whole point is to not be copied. Any other mix is
   * copied in full, a live view included: a value built from a live view, by a fold ({@link
   * #applyCertificates}, {@link #registerStakeKey}, ...) or by hand, must never keep following the
   * accumulator through the maps the fold did not write. So a state is either entirely live or
   * entirely a value, and {@link #isLive()} can answer from one map.
   */
  public CertState {
    boolean live =
        stakeDeposits instanceof LiveMap
            && delegations instanceof LiveMap
            && poolDeposits instanceof LiveMap
            && drepDeposits instanceof LiveMap
            && voteDelegations instanceof LiveMap
            && poolVrfKeyHashes instanceof LiveMap
            && poolFutureVrfKeyHashes instanceof LiveMap
            && poolBlsKeys instanceof LiveMap
            && poolFutureBlsKeys instanceof LiveMap
            && poolParamsFingerprints instanceof LiveMap
            && poolFutureParamsFingerprints instanceof LiveMap;
    if (!live) {
      stakeDeposits = Map.copyOf(stakeDeposits);
      delegations = Map.copyOf(delegations);
      poolDeposits = Map.copyOf(poolDeposits);
      drepDeposits = Map.copyOf(drepDeposits);
      voteDelegations = Map.copyOf(voteDelegations);
      poolVrfKeyHashes = Map.copyOf(poolVrfKeyHashes);
      poolFutureVrfKeyHashes = Map.copyOf(poolFutureVrfKeyHashes);
      poolBlsKeys = Map.copyOf(poolBlsKeys);
      poolFutureBlsKeys = Map.copyOf(poolFutureBlsKeys);
      poolParamsFingerprints = Map.copyOf(poolParamsFingerprints);
      poolFutureParamsFingerprints = Map.copyOf(poolFutureParamsFingerprints);
    }
    committee = java.util.Objects.requireNonNull(committee, "committee");
  }

  /**
   * Whether this state is the live view of an {@link Accumulator}: its maps change when the
   * accumulator is applied to, so it is a value only while nobody applies to it. The canonical
   * constructor keeps live maps only when all nine are live, so one map answers for all.
   */
  public boolean isLive() {
    return stakeDeposits instanceof LiveMap;
  }

  /**
   * This state as an immutable value: {@code this} when it is not live, otherwise a copy whose nine
   * maps are snapshotted out of the {@link Accumulator} they follow (NDC-C10). A pass that must
   * keep a certificate view past the accumulator's next {@code apply} — across a pass boundary —
   * detaches first, so a later fold cannot move the view under it.
   */
  public CertState detached() {
    if (!isLive()) {
      return this;
    }
    return detachedWith(committee);
  }

  /**
   * This state with {@code committee} as its committee view. The committee is composed per snapshot
   * by the node (it is never persisted here, see {@link #encode}).
   */
  public CertState withCommittee(ConstitutionalCommitteeState committee) {
    if (committee == this.committee) {
      return this; // identity: folding into an unwired (UNKNOWN) committee allocates nothing
    }
    if (isLive()) {
      // A value built FROM a live view must not keep following the accumulator (NDC fix2, item 2):
      // the canonical constructor keeps an all-live set of maps as it is, so detach them here.
      return detachedWith(committee);
    }
    return new CertState(
        stakeDeposits,
        delegations,
        poolDeposits,
        drepDeposits,
        voteDelegations,
        poolVrfKeyHashes,
        poolFutureVrfKeyHashes,
        poolBlsKeys,
        poolFutureBlsKeys,
        poolParamsFingerprints,
        poolFutureParamsFingerprints,
        committee);
  }

  /**
   * A copy of this state's nine maps (immutable, so never live) with {@code committee}. The one way
   * to build a value from an all-live set of maps: {@link Map#copyOf} of a {@link LiveMap}
   * snapshots what the accumulator holds now.
   */
  private CertState detachedWith(ConstitutionalCommitteeState committee) {
    CertState value =
        new CertState(
            Map.copyOf(stakeDeposits),
            Map.copyOf(delegations),
            Map.copyOf(poolDeposits),
            Map.copyOf(drepDeposits),
            Map.copyOf(voteDelegations),
            Map.copyOf(poolVrfKeyHashes),
            Map.copyOf(poolFutureVrfKeyHashes),
            Map.copyOf(poolBlsKeys),
            Map.copyOf(poolFutureBlsKeys),
            Map.copyOf(poolParamsFingerprints),
            Map.copyOf(poolFutureParamsFingerprints),
            committee);
    assert !value.isLive() : "a detached CertState must be a value";
    return value;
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
        poolFutureVrfKeyHashes,
        poolBlsKeys,
        poolFutureBlsKeys,
        poolParamsFingerprints,
        poolFutureParamsFingerprints,
        committee);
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
        poolFutureVrfKeyHashes,
        poolBlsKeys,
        poolFutureBlsKeys,
        poolParamsFingerprints,
        poolFutureParamsFingerprints,
        committee);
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
        poolFutureVrfKeyHashes,
        poolBlsKeys,
        poolFutureBlsKeys,
        poolParamsFingerprints,
        poolFutureParamsFingerprints,
        committee);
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
        poolFutureVrfKeyHashes,
        poolBlsKeys,
        poolFutureBlsKeys,
        poolParamsFingerprints,
        poolFutureParamsFingerprints,
        committee);
  }

  /**
   * Register (or re-register) a pool, recording the pool deposit it paid. Deposit-only: leaves
   * VRF-key-hash tracking untouched. {@link #applyCert}'s {@code PoolRegister} case does not call
   * this directly — the {@code Builder}'s {@code applyPoolRegisterCert} folds the deposit AND the
   * WS53 VRF bookkeeping together — so this stays the plain, VRF-agnostic fold the pre-WS53 callers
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
        poolFutureVrfKeyHashes,
        poolBlsKeys,
        poolFutureBlsKeys,
        poolParamsFingerprints,
        poolFutureParamsFingerprints,
        committee);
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
        poolFutureVrfKeyHashes,
        poolBlsKeys,
        poolFutureBlsKeys,
        poolParamsFingerprints,
        poolFutureParamsFingerprints,
        committee);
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
        poolFutureVrfKeyHashes,
        poolBlsKeys,
        poolFutureBlsKeys,
        poolParamsFingerprints,
        poolFutureParamsFingerprints,
        committee);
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
        poolFutureVrfKeyHashes,
        poolBlsKeys,
        poolFutureBlsKeys,
        poolParamsFingerprints,
        poolFutureParamsFingerprints,
        committee);
  }

  // ---- fold the decoded certificates (B2.2) --------------------------------------------------

  /**
   * Fold a transaction's {@link Certificates} (in order) into the state (HE-B2.2). Immediate-effect
   * certs — stake/DRep registration, delegation, pool registration — update the maps here;
   * scheduled or governance-VState certs (pool retirement, DRep anchor update) are no-ops on these
   * core maps and are applied by the later VState/epoch-boundary steps (B2.7); the committee
   * hot-key/resign certs (tags 14/15) fold into {@link #committee()} (the identity while it is
   * unwired). {@code keyDeposit}/{@code poolDeposit}/{@code drepDeposit} are the protocol-parameter
   * defaults used when a cert does not carry its own deposit (Conway records the deposit that was
   * paid, which HE-B4 conservation reads).
   */
  public CertState applyCertificates(
      Certificates certs, long keyDeposit, long poolDeposit, long drepDeposit) {
    if (certs.certs().isEmpty()) {
      return this;
    }
    return new Builder(this).applyCertificates(certs, keyDeposit, poolDeposit, drepDeposit).build();
  }

  /**
   * The value-returning batch fold: several transactions' {@link Certificates}, in order, with ONE
   * copy of each touched map instead of one per certificate. Semantically {@link
   * #applyCertificates(Certificates, long, long, long)} applied to each element in turn (the same
   * {@link Builder} does both); what differs is the cost: one builder for the whole batch bounds
   * the copying at {@code O(batch + |state|)} where per-transaction folds cost {@code O(batch x
   * |state|)}.
   *
   * <p>It was the first NDC-4 (PLAN 6.16) fix for the mempool pass's replay of the held set, which
   * took {@code MempoolRevalidationBench.admitBurst} (1000 delegations, same host, back to back)
   * from 12,724 to 389 ms/op. That pass now folds in place through an {@link Accumulator}, the form
   * for a pass that folds one transaction at a time and reads between them, so no production path
   * calls this today; it stays as the batch API for a caller that wants a value, and as the batch
   * form {@code CertStateBatchFoldTest} and the bench compare against.
   */
  public CertState applyAllCertificates(
      Iterable<Certificates> batch, long keyDeposit, long poolDeposit, long drepDeposit) {
    Builder builder = null;
    for (Certificates certs : batch) {
      if (certs.certs().isEmpty()) {
        continue;
      }
      if (builder == null) {
        builder = new Builder(this);
      }
      builder.applyCertificates(certs, keyDeposit, poolDeposit, drepDeposit);
    }
    return builder == null ? this : builder.build();
  }

  /** Fold one certificate. Package-visible for unit testing the per-cert effect. */
  CertState applyCert(Cert c, long keyDeposit, long poolDeposit, long drepDeposit) {
    return new Builder(this).applyCert(c, keyDeposit, poolDeposit, drepDeposit).build();
  }

  /**
   * A certificate state that is folded in place: the mutable form of a pass that applies one
   * transaction's certificates after another and reads the result in between (NDC-4, PLAN 6.16).
   *
   * <p>{@link #applyCertificates} and {@link #applyAllCertificates} return a new value, so a pass
   * that folds N transactions into a state of N entries copies N maps of N entries: {@code O(N^2)}
   * per pass, which a profile of {@code MempoolRevalidationBench.incrementalRevalidate} with {@code
   * shape = delegate} puts at nearly all of its runnable time ({@code HashMap.putMapEntries} and
   * {@code Map.copyOf} under {@code Mempool.applyDelta} and {@code
   * LedgerValidator.replayCertificateEffects}). An accumulator copies each map once, on its first
   * write, and then writes in place: that benchmark at 4000 held delegations went from 1,223 to
   * 10.3 ms per pass (a payment-only pool: 6.7 ms), same host, back to back (the table is in {@code
   * MempoolRevalidationBench}'s Javadoc).
   *
   * <p>{@link #state()} is a LIVE view: it is the same object after every {@link #apply}, and reads
   * whatever has been applied so far. Use it for what the pass reads while it runs, never as a
   * value to keep: a reference held across an {@link #apply} sees the later effects. A fold FROM it
   * ({@code state().applyCertificates(..)}, or any single-map fold) is a value: the canonical
   * constructor copies every map that is still a live view, the ones the fold did not write
   * included, so the result never follows a later {@link #apply} ({@code CertStateAccumulatorTest}
   * pins both directions). Only this class's view is ever live ({@link CertState#isLive()}). Not
   * thread-safe: one pass, one thread, under the lock that owns the pass.
   */
  public static final class Accumulator {
    private final Builder builder;
    private CertState live;

    /** Start from {@code base}, which is not modified. */
    public Accumulator(CertState base) {
      this.builder = new Builder(base, true);
      this.live = builder.live();
    }

    /**
     * The live view of everything applied so far. The maps follow the builder; the committee is an
     * immutable value that a tag-14/15 certificate replaces, so a view made before such a
     * certificate is replaced by a fresh one (cheap: seven thin wrappers). Re-read after {@link
     * #apply}.
     */
    public CertState state() {
      if (live.committee() != builder.committee) {
        live = builder.live();
      }
      return live;
    }

    /** Fold one transaction's certificates, in order, into this state. */
    public void apply(Certificates certs, long keyDeposit, long poolDeposit, long drepDeposit) {
      builder.applyCertificates(certs, keyDeposit, poolDeposit, drepDeposit);
    }

    /**
     * Fold only the committee certificates (tags 14/15) of one transaction. The committee needs no
     * deposit, so a pass with no protocol parameters keeps its committee advancing through this
     * (NDC fix2, item 3); every other certificate needs a deposit and is left alone, as in {@link
     * ConstitutionalCommitteeState#applyCerts}. Re-read {@link #state()} afterwards.
     */
    public void applyCommittee(Certificates certs) {
      builder.committee = builder.committee.applyCerts(certs.certs());
    }
  }

  /**
   * A read-only view of the map a {@link Builder} currently holds. Reads go straight to it (no
   * allocation); the bulk views are the JDK's unmodifiable wrappers.
   */
  private static final class LiveMap<K, V> extends AbstractMap<K, V> {
    private final Supplier<Map<K, V>> source;

    LiveMap(Supplier<Map<K, V>> source) {
      this.source = source;
    }

    @Override
    public V get(Object key) {
      return source.get().get(key);
    }

    @Override
    public boolean containsKey(Object key) {
      return source.get().containsKey(key);
    }

    @Override
    public boolean containsValue(Object value) {
      return source.get().containsValue(value);
    }

    @Override
    public int size() {
      return source.get().size();
    }

    @Override
    public boolean isEmpty() {
      return source.get().isEmpty();
    }

    @Override
    public Set<Entry<K, V>> entrySet() {
      return Collections.unmodifiableMap(source.get()).entrySet();
    }

    @Override
    public Set<K> keySet() {
      return Collections.unmodifiableMap(source.get()).keySet();
    }

    @Override
    public Collection<V> values() {
      return Collections.unmodifiableMap(source.get()).values();
    }
  }

  /**
   * The one implementation of "what a certificate does to this projection", over copy-on-write
   * maps: a map is copied the first time a certificate writes to it and never again, so folding one
   * certificate costs what the immutable folds above cost (one copy of the one map it changes) and
   * folding a thousand costs one copy of each map they touch. The base's maps are {@link Map#copyOf
   * immutable}, so a write that forgot to copy would throw rather than leak into the base.
   *
   * <p>{@code CertStateBatchFoldTest} pins that a batch fold and the per-transaction folds agree on
   * every certificate kind, and that the base is left untouched.
   */
  private static final class Builder {
    private Map<Credential, Long> stakeDeposits;
    private Map<Credential, String> delegations;
    private Map<String, Long> poolDeposits;
    private Map<Credential, Long> drepDeposits;
    private Map<Credential, Cert.DRep> voteDelegations;
    private Map<String, String> poolVrfKeyHashes;
    private Map<String, String> poolFutureVrfKeyHashes;
    private Map<String, String> poolBlsKeys;
    private Map<String, String> poolFutureBlsKeys;
    private Map<String, String> poolParamsFingerprints;
    private Map<String, String> poolFutureParamsFingerprints;
    private boolean ownStake;
    private boolean ownDelegations;
    private boolean ownPools;
    private boolean ownDReps;
    private boolean ownVotes;
    private boolean ownVrf;
    private boolean ownFutureVrf;
    private boolean ownBls;
    private boolean ownFutureBls;
    private boolean ownParams;
    private boolean ownFutureParams;
    // NDC-4 K: the committee seam is an immutable value; tags 14/15 replace it wholesale.
    private ConstitutionalCommitteeState committee;

    private final CertState base;

    Builder(CertState base) {
      this(base, false);
    }

    /**
     * {@code detach}: copy every map now, so a later write to a live {@code base} (an accumulator
     * still being applied to) cannot show through. An accumulator needs that; a one-shot fold that
     * finishes before the base is next written does not.
     */
    Builder(CertState base, boolean detach) {
      this.base = base;
      stakeDeposits = base.stakeDeposits;
      delegations = base.delegations;
      poolDeposits = base.poolDeposits;
      drepDeposits = base.drepDeposits;
      voteDelegations = base.voteDelegations;
      poolVrfKeyHashes = base.poolVrfKeyHashes;
      poolFutureVrfKeyHashes = base.poolFutureVrfKeyHashes;
      poolBlsKeys = base.poolBlsKeys;
      poolFutureBlsKeys = base.poolFutureBlsKeys;
      poolParamsFingerprints = base.poolParamsFingerprints;
      poolFutureParamsFingerprints = base.poolFutureParamsFingerprints;
      committee = base.committee;
      if (detach && base.isLive()) {
        stake();
        delegations();
        pools();
        dreps();
        votes();
        vrf();
        futureVrf();
        bls();
        futureBls();
        params();
        futureParams();
      }
    }

    /**
     * A {@link CertState} whose maps read this builder's CURRENT maps: the copy-on-first-write
     * swaps a map in place, so each view follows the field, not the map it held when it was made.
     */
    CertState live() {
      return new CertState(
          new LiveMap<>(() -> stakeDeposits),
          new LiveMap<>(() -> delegations),
          new LiveMap<>(() -> poolDeposits),
          new LiveMap<>(() -> drepDeposits),
          new LiveMap<>(() -> voteDelegations),
          new LiveMap<>(() -> poolVrfKeyHashes),
          new LiveMap<>(() -> poolFutureVrfKeyHashes),
          new LiveMap<>(() -> poolBlsKeys),
          new LiveMap<>(() -> poolFutureBlsKeys),
          new LiveMap<>(() -> poolParamsFingerprints),
          new LiveMap<>(() -> poolFutureParamsFingerprints),
          committee);
    }

    /**
     * The folded state; the base itself when no certificate wrote to any map. When the base is a
     * live view ({@code detach} false), the maps no certificate wrote are still its live maps here,
     * and the canonical constructor copies them, so the value does not alias the accumulator.
     */
    CertState build() {
      if (!(ownStake
          || ownDelegations
          || ownPools
          || ownDReps
          || ownVotes
          || ownVrf
          || ownFutureVrf
          || ownBls
          || ownFutureBls
          || ownParams
          || ownFutureParams
          || committee != base.committee)) {
        return base;
      }
      if (base.isLive()
          && !(ownStake
              || ownDelegations
              || ownPools
              || ownDReps
              || ownVotes
              || ownVrf
              || ownFutureVrf
              || ownBls
              || ownFutureBls
              || ownParams
              || ownFutureParams)) {
        // Committee-only change from a LIVE base: every map is still the base's live map, which the
        // canonical constructor would keep live (NDC fix2, item 2). Return a value instead.
        return base.detachedWith(committee);
      }
      return new CertState(
          stakeDeposits,
          delegations,
          poolDeposits,
          drepDeposits,
          voteDelegations,
          poolVrfKeyHashes,
          poolFutureVrfKeyHashes,
          poolBlsKeys,
          poolFutureBlsKeys,
          poolParamsFingerprints,
          poolFutureParamsFingerprints,
          committee);
    }

    Builder applyCertificates(
        Certificates certs, long keyDeposit, long poolDeposit, long drepDeposit) {
      for (Cert c : certs.certs()) {
        applyCert(c, keyDeposit, poolDeposit, drepDeposit);
      }
      return this;
    }

    Builder applyCert(Cert c, long keyDeposit, long poolDeposit, long drepDeposit) {
      switch (c) {
        case Cert.RegStaking r -> registerStakeKey(r.stake(), r.deposit().orElse(keyDeposit));
        case Cert.UnRegStaking u -> unregisterStakeKey(u.stake());
        case Cert.DelegStaking d -> delegateTo(d.stake(), d.delegatee());
        case Cert.RegDeleg r -> {
          registerStakeKey(r.stake(), r.deposit());
          delegateTo(r.stake(), r.delegatee());
        }
        case Cert.RegDRep r -> registerDRep(r.drep(), r.deposit());
        case Cert.UnRegDRep u -> unregisterDRep(u.drep());
        case Cert.PoolRegister p ->
            applyPoolRegisterCert(
                java.util.HexFormat.of().formatHex(p.poolId()),
                poolDeposit,
                java.util.HexFormat.of().formatHex(p.vrfKeyHash()),
                blsKeyHexOf(p),
                PoolParamsFingerprint.of(p));
        // Scheduled / governance VState — no immediate effect on these core maps (applied in
        // B2.7):
        case Cert.UpdateDRep ignored -> {}
        case Cert.PoolRetire ignored -> {} // retirement is applied at the scheduled epoch boundary
        // Committee VState (NDC-4 K): the hot-key authorisation / resignation is folded into the
        // committee seam; the identity while the committee is not wired (UNKNOWN).
        case Cert.AuthHotCommittee a -> committee = committee.authorize(a.cold(), a.hot());
        case Cert.ResignColdCommittee r -> committee = committee.resign(r.cold());
        // The Leios voting-key registration (on-chain tag 19) touches none of these core maps: it
        // neither registers nor delegates nor deposits, it only sets the pool's BLS key. That key
        // lives in LedgerState#putPoolLeiosKey, alongside the pool's other registration state.
        case Cert.LeiosKeyRegister ignored -> {}
        // PLT37-1: pre-Conway genesis delegation and MIR move no Conway-tracked stake, pool, or
        // DRep state (their effects belong to the Shelley-era rules), so the fold ignores them.
        case Cert.GenesisDelegCert ignored -> {}
        case Cert.MirCert ignored -> {}
      }
      return this;
    }

    private void delegateTo(Credential stake, Cert.Delegatee delegatee) {
      switch (delegatee) {
        case Cert.Delegatee.Stake s ->
            delegate(stake, java.util.HexFormat.of().formatHex(s.poolId()));
        // Stake-and-vote sets BOTH the pool and the DRep target (HE-B1 DRep-stake foundation).
        case Cert.Delegatee.StakeVote sv -> {
          delegate(stake, java.util.HexFormat.of().formatHex(sv.poolId()));
          delegateVote(stake, sv.drep());
        }
        // Vote-only delegation sets the DRep target, no pool.
        case Cert.Delegatee.Vote v -> delegateVote(stake, v.drep());
      }
    }

    /** {@link CertState#registerStakeKey}. */
    private void registerStakeKey(Credential cred, long deposit) {
      stake().put(cred, deposit);
    }

    /** {@link CertState#unregisterStakeKey}: deposit, pool delegation and vote delegation go. */
    private void unregisterStakeKey(Credential cred) {
      if (stakeDeposits.containsKey(cred)) {
        stake().remove(cred);
      }
      if (delegations.containsKey(cred)) {
        delegations().remove(cred);
      }
      if (voteDelegations.containsKey(cred)) {
        votes().remove(cred);
      }
    }

    /** {@link CertState#delegate}. */
    private void delegate(Credential cred, String poolIdHex) {
      delegations().put(cred, poolIdHex);
    }

    /** {@link CertState#delegateVote}. */
    private void delegateVote(Credential cred, Cert.DRep drep) {
      votes().put(cred, drep);
    }

    /** {@link CertState#registerDRep}. */
    private void registerDRep(Credential cred, long deposit) {
      dreps().put(cred, deposit);
    }

    /** {@link CertState#unregisterDRep}. */
    private void unregisterDRep(Credential cred) {
      if (drepDeposits.containsKey(cred)) {
        dreps().remove(cred);
      }
    }

    /**
     * Fold a {@code PoolRegister} certificate's full effect: the deposit ({@link
     * CertState#registerPool}'s existing semantics) AND the POOL Sum 6 VRF-key-hash bookkeeping
     * (cardano-ledger {@code a8202cd7f3}, {@code Shelley/Rules/Pool.hs:264-306}) that {@link
     * LedgerValidator #requirePoolVrfKeyNotDuplicated} judges against (WS53; WS51 finding H1).
     *
     * <p>A brand-new pool id (absent from {@link CertState#poolDeposits}, mirroring upstream's
     * {@code Map.lookup sppId psStakePools == Nothing}) claims {@code vrfHex} as its ACTIVE vrf
     * immediately ({@code psVRFKeyHashesL %~ Map.insert sppVrf 1}, Pool.hs:266-268). An
     * already-known pool id — a re-registration — stages {@code vrfHex} as its FUTURE
     * (POOLREAP-pending) vrf, which simply <em>replaces</em> whatever it had staged before: this
     * map holds at most one current entry per pool id, so overwriting the old value is exactly
     * upstream's {@code updateFutureVRFKeyHash} deleting the superseded future vrf from {@code
     * psVRFKeyHashes} before inserting the new one (Pool.hs:283-293) — the old value is no longer
     * present in {@link CertState#poolFutureVrfKeyHashes} once put() has overwritten the entry, so
     * it reads as "no longer claimed" with no separate removal step.
     */
    /**
     * Fold a {@code PoolRegister} certificate's full effect: the deposit ({@code registerPool}'s
     * existing semantics), the POOL Sum 6 VRF-key-hash bookkeeping, AND the W49 BLS-key bookkeeping
     * (cardano-ledger {@code cf400247}, {@code Dijkstra/Rules/Pool.hs:250-268}) that {@link
     * LedgerValidator#requirePoolBlsKeyNotDuplicated} judges against.
     *
     * <p>A brand-new pool id claims its keys as ACTIVE immediately; a re-registration stages them
     * as FUTURE (POOLREAP-pending), replacing whatever it had staged (upstream's {@code
     * updateFutureBlsKeyHash}, which deletes the superseded hash unless it equals the active one —
     * the per-pool map overwrite is exactly that delete-then-insert). A keyless registration
     * records nothing in the BLS maps (upstream's {@code strictMaybe id Set.insert}: {@code
     * SNothing} inserts nothing); a keyless re-registration clears the staged future entry, which
     * is the folded form of the new future params carrying no key.
     *
     * @param blsHex the pool's raw 192-byte BLS public key (hex), or {@code null} when the
     *     registration carries no {@code bls_key}. Stored verbatim (wire bytes, not hashed): the
     *     rule canonicalises and hashes at judgement time, so the fold needs no cryptography.
     */
    private void applyPoolRegisterCert(
        String poolIdHex, long deposit, String vrfHex, String blsHex, String paramsFingerprint) {
      boolean isNewPool = !poolDeposits.containsKey(poolIdHex);
      // LED8-2: a re-registration preserves the deposit the original registration paid (upstream
      // Shelley/Rules/Pool.hs:262-306 keeps the stake pool's deposit on re-register; only a new
      // pool records one). Overwriting it refunded the wrong amount at retirement.
      if (isNewPool) {
        pools().put(poolIdHex, deposit);
        vrf().put(poolIdHex, vrfHex);
        if (blsHex != null) {
          bls().put(poolIdHex, blsHex);
        }
        putFingerprint(params(), poolIdHex, paramsFingerprint);
      } else {
        // psFutureStakePoolParams is a plain Map.insert (Pool.hs): the latest registration is the
        // pending one, whatever it holds.
        putFingerprint(futureParams(), poolIdHex, paramsFingerprint);
        futureVrf().put(poolIdHex, vrfHex);
        if (blsHex != null) {
          futureBls().put(poolIdHex, blsHex);
        } else {
          futureBls().remove(poolIdHex);
        }
      }
    }

    /**
     * Record {@code fp}; parameters that cannot be compared are recorded as {@link
     * PoolParamsFingerprint#UNKNOWN}, which equals nothing, so a pending registration never falls
     * back to the active parameters it replaced.
     */
    private static void putFingerprint(Map<String, String> into, String poolIdHex, String fp) {
      into.put(poolIdHex, fp == null ? PoolParamsFingerprint.UNKNOWN : fp);
    }

    /**
     * The pool registration's raw BLS public key (the {@code bls_key} slot's first half, hex), or
     * {@code null} when the registration is keyless. Reads the slot structurally (array of two byte
     * strings) without judging sizes — the ledger rule judges those under the armed generation.
     */
    private static String blsKeyHexOf(Cert.PoolRegister p) {
      return p.leiosKeySlot()
          .map(
              slot -> {
                CborReader r = new CborReader(MemorySegment.ofArray(slot));
                r.readArrayHeader();
                return HexFormat.of().formatHex(r.readByteString().toArray(ValueLayout.JAVA_BYTE));
              })
          .orElse(null);
    }

    // ---- copy-on-first-write accessors ----------------------------------------------------

    private Map<Credential, Long> stake() {
      if (!ownStake) {
        stakeDeposits = new HashMap<>(stakeDeposits);
        ownStake = true;
      }
      return stakeDeposits;
    }

    private Map<Credential, String> delegations() {
      if (!ownDelegations) {
        delegations = new HashMap<>(delegations);
        ownDelegations = true;
      }
      return delegations;
    }

    private Map<String, Long> pools() {
      if (!ownPools) {
        poolDeposits = new HashMap<>(poolDeposits);
        ownPools = true;
      }
      return poolDeposits;
    }

    private Map<Credential, Long> dreps() {
      if (!ownDReps) {
        drepDeposits = new HashMap<>(drepDeposits);
        ownDReps = true;
      }
      return drepDeposits;
    }

    private Map<Credential, Cert.DRep> votes() {
      if (!ownVotes) {
        voteDelegations = new HashMap<>(voteDelegations);
        ownVotes = true;
      }
      return voteDelegations;
    }

    private Map<String, String> vrf() {
      if (!ownVrf) {
        poolVrfKeyHashes = new HashMap<>(poolVrfKeyHashes);
        ownVrf = true;
      }
      return poolVrfKeyHashes;
    }

    private Map<String, String> futureVrf() {
      if (!ownFutureVrf) {
        poolFutureVrfKeyHashes = new HashMap<>(poolFutureVrfKeyHashes);
        ownFutureVrf = true;
      }
      return poolFutureVrfKeyHashes;
    }

    private Map<String, String> bls() {
      if (!ownBls) {
        poolBlsKeys = new HashMap<>(poolBlsKeys);
        ownBls = true;
      }
      return poolBlsKeys;
    }

    private Map<String, String> futureBls() {
      if (!ownFutureBls) {
        poolFutureBlsKeys = new HashMap<>(poolFutureBlsKeys);
        ownFutureBls = true;
      }
      return poolFutureBlsKeys;
    }

    private Map<String, String> params() {
      if (!ownParams) {
        poolParamsFingerprints = new HashMap<>(poolParamsFingerprints);
        ownParams = true;
      }
      return poolParamsFingerprints;
    }

    private Map<String, String> futureParams() {
      if (!ownFutureParams) {
        poolFutureParamsFingerprints = new HashMap<>(poolFutureParamsFingerprints);
        ownFutureParams = true;
      }
      return poolFutureParamsFingerprints;
    }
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

  /**
   * Whether the owners listed in {@code registration} must sign the transaction that carries it
   * (Dijkstra's {@code poolOwnersWitnessRequired}, cardano-ledger {@code 7e72138b} {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:187-202}). They must, unless the pool is
   * already registered and the certificate matches its latest parameters — the pending
   * re-registration's when there is one, else the active ones — in everything except the BLS key.
   * That exempts a BLS-key-only update, a no-op re-registration, and un-retiring a pool.
   *
   * <p>Conservative: a pool this state tracks no parameters for, or a certificate that cannot be
   * compared, answers {@code true}.
   */
  public boolean poolOwnersWitnessRequired(Cert.PoolRegister registration) {
    String poolId = java.util.HexFormat.of().formatHex(registration.poolId());
    if (!poolDeposits.containsKey(poolId)) {
      return true; // a new pool
    }
    String latest =
        poolFutureParamsFingerprints.containsKey(poolId)
            ? poolFutureParamsFingerprints.get(poolId)
            : poolParamsFingerprints.get(poolId);
    String proposed = PoolParamsFingerprint.of(registration);
    return latest == null || proposed == null || !latest.equals(proposed);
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

    private DRepRegistrations(CertState tip, Map<Credential, Boolean> effects) {
      this.tip = tip;
      this.effects.putAll(effects);
    }

    /** A snapshot of this overlay: the same tip with the effects applied so far. */
    public DRepRegistrations copy() {
      return new DRepRegistrations(tip, effects);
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
   *   v2+W49: the 8-element array with [blsEntry*] and [futureBlsEntry*] appended (10 elements);
   *       written only while either BLS-key map is non-empty, so every pre-existing encoding is
   *       byte-identical otherwise. {@code blsEntry = [poolId, blsPubkey]} (raw 192-byte key).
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
    // two trailing string-to-bytes maps, which decode() reads back. W49 extends the same ladder:
    // with either BLS-key map non-empty it emits the 10-element array with two more trailing
    // maps (possibly empty VRF maps between).
    boolean extended = !poolVrfKeyHashes.isEmpty() || !poolFutureVrfKeyHashes.isEmpty();
    boolean blsExtended = !poolBlsKeys.isEmpty() || !poolFutureBlsKeys.isEmpty();
    w.writeArrayHeader(blsExtended ? 10 : extended ? 8 : 6);
    w.writeUInt(2); // version
    writeCredLongMap(w, stakeDeposits);
    writeDelegations(w);
    writePoolDeposits(w);
    writeCredLongMap(w, drepDeposits);
    writeVoteDelegations(w);
    if (extended || blsExtended) {
      writeStringBytesMap(w, poolVrfKeyHashes);
      writeStringBytesMap(w, poolFutureVrfKeyHashes);
      if (blsExtended) {
        writeStringBytesMap(w, poolBlsKeys);
        writeStringBytesMap(w, poolFutureBlsKeys);
      }
    }
    return w.toByteArray();
  }

  /**
   * Reload a state produced by {@link #encode} (accepts the v1 format, the 6-element v2 format, the
   * 8-element v2 format with the two VRF-key-hash maps, and the 10-element v2 format with the two
   * BLS-key maps appended).
   */
  public static CertState decode(byte[] bytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(bytes));
    long arity = definiteArray(r);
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
    Map<String, String> blsKeys = Map.of();
    Map<String, String> futureBlsKeys = Map.of();
    if (arity == 8 || arity == 10) {
      if (version != 2) {
        throw new IllegalStateException(
            "cert-state version " + version + " carries no VRF key-hash maps");
      }
      vrfKeyHashes = readStringBytesMap(r);
      futureVrfKeyHashes = readStringBytesMap(r);
    }
    if (arity == 10) {
      blsKeys = readStringBytesMap(r);
      futureBlsKeys = readStringBytesMap(r);
    }
    return new CertState(
        stake,
        deleg,
        pools,
        dreps,
        votes,
        vrfKeyHashes,
        futureVrfKeyHashes,
        blsKeys,
        futureBlsKeys);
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

  /** AD78: a persisted array is always definite-length; the indefinite sentinel fails closed. */
  private static long definiteArray(CborReader r) {
    long n = r.readArrayHeader();
    if (n < 0) {
      throw new IllegalStateException("cert-state: indefinite-length array");
    }
    return n;
  }

  private static Map<Credential, Long> readCredLongMap(CborReader r) {
    long n = definiteArray(r);
    Map<Credential, Long> m = new HashMap<>();
    for (long i = 0; i < n; i++) {
      r.readArrayHeader();
      m.put(readCred(r), r.readUInt());
    }
    return m;
  }

  private static Map<Credential, String> readDelegations(CborReader r) {
    long n = definiteArray(r);
    Map<Credential, String> m = new HashMap<>();
    for (long i = 0; i < n; i++) {
      r.readArrayHeader();
      Credential c = readCred(r);
      m.put(c, HexFormat.of().formatHex(CborSegments.bytes(r.readByteString())));
    }
    return m;
  }

  private static Map<String, Long> readPoolDeposits(CborReader r) {
    long n = definiteArray(r);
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
    long n = definiteArray(r);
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
    long n = definiteArray(r);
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
