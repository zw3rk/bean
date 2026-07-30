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
package com.zw3rk.bean.index;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CredentialRef;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The Tier-2 ledger-accounting projection (ADR-0011) — the chain-derivable ledger state an explorer
 * /Ogmios {@code queryLedgerState/*} surfaces beyond UTxO: registered stake pools, stake
 * delegations (credential → pool), registered DReps, and governance state (proposals + votes, via
 * {@link GovState}). It folds the same blocks as the index, decoupled from the node's follow loop,
 * and is rollback-aware (the inverse-op journal mirrors {@link InMemoryIndex}).
 *
 * <p><b>Scope.</b> This is the on-chain-event-derivable half. Reward <em>amounts</em>, the
 * per-epoch stake-distribution snapshot, and treasury/reserve evolution require the full ledger
 * reward rules (epoch boundary) — ADR-0011 resolves those by piggybacking the node's LSQ rather
 * than re-deriving them here. Pool retirement is recorded immediately (the real effect is at the
 * retiring epoch).
 */
public final class LedgerProjection {

  private static final HexFormat HEX = HexFormat.of();

  /** Settled export state. Rollback undo entries are intentionally not part of the snapshot. */
  public record Snapshot(
      IndexPoint tip,
      Map<String, byte[]> pools,
      Map<String, Cert.PoolRegister.MetadataRef> poolMetadata,
      Map<String, PoolParams> poolParams,
      Map<Credential, byte[]> delegations,
      Set<Credential> dreps,
      Map<Credential, Cert.Anchor> drepAnchors,
      Map<String, Cert.Anchor> proposalAnchors,
      Map<String, Cert.Anchor> constitutionAnchors,
      Map<String, Cert.Anchor> voteAnchors,
      GovState gov) {
    public Snapshot {
      pools = copyByteMap(Objects.requireNonNull(pools, "pools"));
      poolMetadata = copyMetadataMap(Objects.requireNonNull(poolMetadata, "poolMetadata"));
      poolParams = copyPoolParamsMap(Objects.requireNonNull(poolParams, "poolParams"));
      delegations = copyCredentialByteMap(Objects.requireNonNull(delegations, "delegations"));
      dreps = copyCredentialSet(Objects.requireNonNull(dreps, "dreps"));
      drepAnchors = copyCredentialAnchorMap(Objects.requireNonNull(drepAnchors, "drepAnchors"));
      proposalAnchors = copyAnchorMap(Objects.requireNonNull(proposalAnchors, "proposalAnchors"));
      constitutionAnchors =
          copyAnchorMap(Objects.requireNonNull(constitutionAnchors, "constitutionAnchors"));
      voteAnchors = copyAnchorMap(Objects.requireNonNull(voteAnchors, "voteAnchors"));
      gov = copyGovState(Objects.requireNonNull(gov, "gov"));
    }
  }

  private final Map<String, byte[]> pools = new HashMap<>(); // hex poolId -> vrf key hash
  private final Map<String, Cert.PoolRegister.MetadataRef> poolMetadata =
      new HashMap<>(); // hex poolId -> SMASH metadata anchor (url + hash), for pools that have one
  private final Map<String, PoolParams> poolParams =
      new HashMap<>(); // hex poolId -> on-chain registration params (rollback-aware), for pool_dim
  private final Map<Credential, byte[]> delegations = new HashMap<>(); // stake cred -> poolId
  private final Set<Credential> dreps = new HashSet<>();
  private final Map<Credential, Cert.Anchor> drepAnchors =
      new HashMap<>(); // DRep cred -> registration metadata anchor (url + hash), for the archive
  // Governance anchors for the metadata archive, keyed by a subject string (rollback-aware):
  private final Map<String, Cert.Anchor> proposalAnchors = new HashMap<>(); // "txIdHex#index"
  private final Map<String, Cert.Anchor> constitutionAnchors = new HashMap<>(); // "txIdHex#index"
  private final Map<String, Cert.Anchor> voteAnchors = new HashMap<>(); // "voterHex@txIdHex#index"
  private GovState gov = GovState.EMPTY;

  private final Deque<Undo> undoLog = new ArrayDeque<>();
  private final int maxRollbackDepth;
  private int blocksSinceGovCompact;
  private IndexPoint tip;

  public LedgerProjection() {
    this(InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
  }

  public LedgerProjection(int maxRollbackDepth) {
    if (maxRollbackDepth < 1) {
      throw new IllegalArgumentException("maxRollbackDepth must be >= 1");
    }
    this.maxRollbackDepth = maxRollbackDepth;
  }

  /**
   * A registered pool's on-chain economic + topology parameters (the {@code pool_registration}
   * fields beyond the script-visible keys) — the body of a {@code pool_dim} row. {@code
   * retiredEpoch} is set when a {@code pool_retirement} certificate schedules the pool's retirement
   * (a later re-registration clears it). {@code rewardAccount} / {@code owners} are defensively
   * copied; {@code relays} are pre-decoded host strings.
   */
  public record PoolParams(
      long pledge,
      long cost,
      double margin,
      byte[] rewardAccount,
      List<byte[]> owners,
      List<String> relays,
      Optional<Long> retiredEpoch) {
    public PoolParams {
      rewardAccount = rewardAccount == null ? new byte[0] : rewardAccount.clone();
      owners =
          owners == null
              ? List.of()
              : owners.stream().map(byte[]::clone).toList();
      relays = relays == null ? List.of() : List.copyOf(relays);
      retiredEpoch = retiredEpoch == null ? Optional.empty() : retiredEpoch;
    }

    /** The reward-account bytes. <b>Returns a copy.</b> */
    @Override
    public byte[] rewardAccount() {
      return rewardAccount.clone();
    }

    /** The pool owner key hashes. <b>Returns cloned byte arrays.</b> */
    @Override
    public List<byte[]> owners() {
      return owners.stream().map(byte[]::clone).toList();
    }

    /** A copy marked retired at {@code epoch}; a subsequent re-registration clears it. */
    PoolParams withRetiredEpoch(long epoch) {
      return new PoolParams(
          pledge, cost, margin, rewardAccount, owners, relays, Optional.of(epoch));
    }
  }

  // ================================ ingest ======================================================

  /**
   * Seed the pool metadata anchors from a node snapshot's registered-pool set (e.g. {@link
   * com.zw3rk.bean.ledger.conway.SnapshotLoader#loadStakePoolMetadata}) as a settled prefix,
   * and set the tip. No undo log is created — a later {@link #apply} folds the post-snapshot tail
   * on top; a rollback into the seeded prefix is refused. Without this the anchor archive
   * (Workstream E) is blind to pre-snapshot pools' SMASH metadata until each pool happens to
   * re-register.
   *
   * <p>Scope: pool metadata only. Seeding DRep / governance anchors from the snapshot's VState /
   * ConwayGovState is the next increment (those are Conway-native, so a from-genesis fold already
   * sees them; the gap is purely the snapshot-bootstrap path).
   */
  public void seedPoolMetadata(
      Map<String, Cert.PoolRegister.MetadataRef> anchors, IndexPoint snapshotTip) {
    Objects.requireNonNull(anchors, "anchors");
    Objects.requireNonNull(snapshotTip, "snapshotTip");
    poolMetadata.putAll(anchors);
    this.tip = snapshotTip;
  }

  /** Fold one block's certificates + governance (valid transactions only). */
  public void apply(IngestBlock block) {
    Objects.requireNonNull(block, "block");
    if (tip != null && block.point().compareTo(tip) <= 0) {
      throw new IllegalArgumentException(
          "non-monotonic apply: " + block.point() + " <= tip " + tip);
    }
    Undo undo = new Undo(tip, gov);
    List<GovState.TxGov> govs = new ArrayList<>();
    List<Optional<LedgerStateEventProjection.Events>> projectedEvents =
        new ArrayList<>(block.transactions().size());
    for (int i = 0; i < block.transactions().size(); i++) {
      BlockTransaction btx = block.transactions().get(i);
      projectedEvents.add(btx.valid() ? LedgerStateEvents.project(block, i) : Optional.empty());
    }
    for (int i = 0; i < block.transactions().size(); i++) {
      BlockTransaction btx = block.transactions().get(i);
      if (!btx.valid()) {
        continue; // phase-2-failed txs apply no certificates/governance (only collateral)
      }
      projectedEvents.get(i).ifPresent(events -> foldCertificateEvents(undo, events));
      Transaction tx = btx.tx();
      if (!tx.governance().isEmpty()) {
        govs.add(new GovState.TxGov(tx.txId(), tx.governance()));
      }
      foldGovAnchors(undo, tx);
    }
    gov = gov.applyAll(govs);
    undoLog.addLast(undo);
    while (undoLog.size() > maxRollbackDepth) {
      undoLog.removeFirst();
    }
    if (++blocksSinceGovCompact >= maxRollbackDepth) {
      gov = gov.compactVotes();
      blocksSinceGovCompact = 0;
    }
    tip = block.point();
  }

  private void foldCertificateEvents(Undo undo, LedgerStateEventProjection.Events events) {
    events.pool().forEach(event -> foldPoolEvent(undo, event));
    events.stake().forEach(event -> foldStakeEvent(undo, event));
    events.drep().forEach(event -> foldDRepEvent(undo, event));
  }

  private void foldPoolEvent(Undo undo, LedgerStateEventProjection.PoolEvent event) {
    switch (event) {
      case LedgerStateEventProjection.PoolRegistered registration -> {
        String id = HEX.formatHex(registration.pool().id());
        byte[] prev = pools.put(id, registration.vrfKeyHash());
        undo.add(() -> restore(pools, id, prev));
        // The latest registration sets (or, with no anchor, clears) the pool's metadata pointer.
        Cert.PoolRegister.MetadataRef prevMeta;
        if (registration.metadata().isPresent()) {
          var metadata = registration.metadata().get();
          prevMeta =
              poolMetadata.put(
                  id, new Cert.PoolRegister.MetadataRef(metadata.url(), metadata.hash()));
        } else {
          prevMeta = poolMetadata.remove(id);
        }
        undo.add(() -> putOrRemove(poolMetadata, id, prevMeta));
        // The economic/topology params; a fresh registration also clears any pending retirement.
        PoolParams prevParams =
            poolParams.put(
                id,
                new PoolParams(
                    registration.pledge(),
                    registration.cost(),
                    registration.margin(),
                    registration.rewardAccount(),
                    registration.owners(),
                    registration.relays(),
                    Optional.empty()));
        undo.add(() -> putOrRemove(poolParams, id, prevParams));
      }
      case LedgerStateEventProjection.PoolRetired retirement -> {
        String id = HEX.formatHex(retirement.pool().id());
        byte[] prev = pools.remove(id);
        if (prev != null) {
          undo.add(() -> pools.put(id, prev));
        }
        Cert.PoolRegister.MetadataRef prevMeta = poolMetadata.remove(id);
        if (prevMeta != null) {
          undo.add(() -> poolMetadata.put(id, prevMeta));
        }
        // Record the scheduled retirement epoch but keep the params row (so pool_dim can surface
        // it).
        PoolParams prevParams = poolParams.get(id);
        if (prevParams != null) {
          poolParams.put(id, prevParams.withRetiredEpoch(retirement.epoch()));
          undo.add(() -> poolParams.put(id, prevParams));
        }
      }
    }
  }

  private void foldStakeEvent(Undo undo, LedgerStateEventProjection.StakeEvent event) {
    switch (event) {
      case LedgerStateEventProjection.StakeDelegated delegation ->
          delegation
              .pool()
              .ifPresent(
                  pool -> {
                    Credential stake = credential(delegation.credential());
                    byte[] prev = delegations.put(stake, pool.id());
                    undo.add(() -> restore(delegations, stake, prev));
                  });
      case LedgerStateEventProjection.StakeRegistered ignored -> {}
      case LedgerStateEventProjection.StakeUnregistered ignored -> {}
    }
  }

  private void foldDRepEvent(Undo undo, LedgerStateEventProjection.DRepEvent event) {
    switch (event) {
      case LedgerStateEventProjection.DRepRegistered registration -> {
        Credential drep = credential(registration.credential());
        if (dreps.add(drep)) {
          undo.add(() -> dreps.remove(drep));
        }
        registration
            .anchor()
            .ifPresent(
                anchor -> {
                  Cert.Anchor prevAnchor =
                      drepAnchors.put(drep, new Cert.Anchor(anchor.url(), anchor.hash()));
                  undo.add(() -> putOrRemove(drepAnchors, drep, prevAnchor));
                });
      }
      case LedgerStateEventProjection.DRepUnregistered unregistration -> {
        Credential drep = credential(unregistration.credential());
        if (dreps.remove(drep)) {
          undo.add(() -> dreps.add(drep));
        }
        Cert.Anchor prevAnchor = drepAnchors.remove(drep);
        if (prevAnchor != null) {
          undo.add(() -> drepAnchors.put(drep, prevAnchor));
        }
      }
    }
  }

  private static Credential credential(LedgerStateEventProjection.Credential credential) {
    return new Credential(credential.script(), credential.hash());
  }

  /**
   * Capture a tx's governance anchors — proposal rationale, constitution document, vote rationale —
   * into the rollback-aware archive-feed maps. Script-invisible metadata; the platform archives it.
   */
  private void foldGovAnchors(Undo undo, Transaction tx) {
    String txHex = HEX.formatHex(tx.txId());
    List<Governance.ProposalProcedure> proposals = tx.governance().proposals();
    for (int i = 0; i < proposals.size(); i++) {
      Governance.ProposalProcedure p = proposals.get(i);
      String id = txHex + "#" + i; // the GovActionId this proposal tables
      p.anchor()
          .ifPresent(
              a -> {
                Cert.Anchor prev = proposalAnchors.put(id, a);
                undo.add(() -> putOrRemove(proposalAnchors, id, prev));
              });
      if (p.action() instanceof Governance.GovAction.NewConstitution nc) {
        nc.anchor()
            .ifPresent(
                a -> {
                  Cert.Anchor prev = constitutionAnchors.put(id, a);
                  undo.add(() -> putOrRemove(constitutionAnchors, id, prev));
                });
      }
    }
    tx.governance()
        .voteAnchors()
        .forEach(
            (voter, byAction) -> {
              String voterHex = HEX.formatHex(voter.hash());
              byAction.forEach(
                  (gid, anchor) -> {
                    String key = voterHex + "@" + HEX.formatHex(gid.txId()) + "#" + gid.index();
                    Cert.Anchor prev = voteAnchors.put(key, anchor);
                    undo.add(() -> putOrRemove(voteAnchors, key, prev));
                  });
            });
  }

  // ================================ rollback ====================================================

  public void rollbackTo(IndexPoint target) {
    Objects.requireNonNull(target, "target");
    while (tip != null && tip.compareTo(target) > 0 && !undoLog.isEmpty()) {
      Undo undo = undoLog.removeLast();
      undo.undoAll();
      gov = undo.previousGov;
      tip = undo.previousTip;
      blocksSinceGovCompact = 0;
    }
    if (!target.equals(tip)) {
      throw new IllegalArgumentException(
          "cannot roll back to " + target + " (tip now " + tip + ")");
    }
  }

  public void rollbackToOrigin() {
    while (!undoLog.isEmpty()) {
      Undo undo = undoLog.removeLast();
      undo.undoAll();
      gov = undo.previousGov;
    }
    tip = null;
    blocksSinceGovCompact = 0;
  }

  // ================================ queries =====================================================

  public Optional<IndexPoint> tip() {
    return Optional.ofNullable(tip);
  }

  /**
   * Export a settled baseline snapshot. The undo log is deliberately excluded; live rollback
   * history starts fresh after {@link #restore(Snapshot)}.
   */
  public Snapshot snapshot() {
    return new Snapshot(
        tip,
        pools,
        poolMetadata,
        poolParams,
        delegations,
        dreps,
        drepAnchors,
        proposalAnchors,
        constitutionAnchors,
        voteAnchors,
        gov);
  }

  /** Restore a settled baseline snapshot and clear the live rollback journal. */
  public void restore(Snapshot snapshot) {
    Objects.requireNonNull(snapshot, "snapshot");
    pools.clear();
    snapshot.pools().forEach((poolId, vrf) -> pools.put(poolId, vrf.clone()));
    poolMetadata.clear();
    snapshot.poolMetadata().forEach((poolId, ref) -> poolMetadata.put(poolId, copyMetadata(ref)));
    poolParams.clear();
    snapshot
        .poolParams()
        .forEach((poolId, params) -> poolParams.put(poolId, copyPoolParams(params)));
    delegations.clear();
    snapshot
        .delegations()
        .forEach((stake, poolId) -> delegations.put(copyCredential(stake), poolId.clone()));
    dreps.clear();
    snapshot.dreps().forEach(drep -> dreps.add(copyCredential(drep)));
    drepAnchors.clear();
    snapshot
        .drepAnchors()
        .forEach((drep, anchor) -> drepAnchors.put(copyCredential(drep), copyAnchor(anchor)));
    proposalAnchors.clear();
    snapshot
        .proposalAnchors()
        .forEach((id, anchor) -> proposalAnchors.put(id, copyAnchor(anchor)));
    constitutionAnchors.clear();
    snapshot
        .constitutionAnchors()
        .forEach((id, anchor) -> constitutionAnchors.put(id, copyAnchor(anchor)));
    voteAnchors.clear();
    snapshot.voteAnchors().forEach((id, anchor) -> voteAnchors.put(id, copyAnchor(anchor)));
    gov = copyGovState(snapshot.gov());
    undoLog.clear();
    blocksSinceGovCompact = 0;
    tip = snapshot.tip();
  }

  public int registeredPoolCount() {
    return pools.size();
  }

  public boolean isRegisteredPool(byte[] poolId) {
    return pools.containsKey(HEX.formatHex(poolId));
  }

  /** The VRF key hash of a registered pool, if any. Returns a copy. */
  public Optional<byte[]> poolVrf(byte[] poolId) {
    byte[] vrf = pools.get(HEX.formatHex(poolId));
    return vrf == null ? Optional.empty() : Optional.of(vrf.clone());
  }

  /** All currently registered pools' VRF key hashes, keyed by hex pool id. Returns cloned values. */
  public Map<String, byte[]> poolVrfs() {
    return copyByteMap(pools);
  }

  /**
   * A registered pool's on-chain metadata anchor (the {@code url} + {@code hash} from its
   * registration), if it registered with one — the input to SMASH resolution ({@code
   * com.zw3rk.bean.index.pool.PoolMetadataResolver}). Empty when the pool has no metadata
   * pointer or is unknown.
   */
  public Optional<Cert.PoolRegister.MetadataRef> poolMetadata(byte[] poolId) {
    return Optional.ofNullable(poolMetadata.get(HEX.formatHex(poolId)));
  }

  /**
   * All registered pools' on-chain metadata anchors, keyed by hex pool id — the feed the {@code
   * anchor} archive (Workstream E) iterates to fetch + verify + store each off-chain document.
   * Returns an unmodifiable snapshot. (DRep/governance anchors join this once ledger-conway retains
   * them — see lode/plan/bean-sentry-enrichment-design.md §E.)
   */
  public Map<String, Cert.PoolRegister.MetadataRef> poolAnchors() {
    return copyMetadataMap(poolMetadata);
  }

  /**
   * Every registered pool's current on-chain registration params, keyed by hex pool id — the body
   * the {@code pool_dim} feed ({@link com.zw3rk.bean.index.cnt.PoolDimFeed}) projects into
   * ClickHouse. A retired pool stays in the map with its {@code retiredEpoch} set. Unmodifiable
   * snapshot.
   */
  public Map<String, PoolParams> poolParams() {
    return copyPoolParamsMap(poolParams);
  }

  /**
   * Every registered DRep's on-chain metadata anchor (from its registration), keyed by DRep
   * credential — the DRep half of the {@code anchor} archive feed (Workstream E). Unmodifiable
   * snapshot.
   */
  public Map<Credential, Cert.Anchor> drepAnchors() {
    return copyCredentialAnchorMap(drepAnchors);
  }

  /** Governance proposal-rationale anchors, keyed by {@code txIdHex#index}. Unmodifiable. */
  public Map<String, Cert.Anchor> proposalAnchors() {
    return copyAnchorMap(proposalAnchors);
  }

  /** New-constitution document anchors, keyed by the proposing {@code txIdHex#index}. */
  public Map<String, Cert.Anchor> constitutionAnchors() {
    return copyAnchorMap(constitutionAnchors);
  }

  /** Vote-rationale anchors, keyed by {@code voterHex@txIdHex#index}. Unmodifiable. */
  public Map<String, Cert.Anchor> voteAnchors() {
    return copyAnchorMap(voteAnchors);
  }

  /** The pool a stake credential currently delegates to, if any. Returns a copy. */
  public Optional<byte[]> delegationOf(Credential stake) {
    byte[] poolId = delegations.get(stake);
    return poolId == null ? Optional.empty() : Optional.of(poolId.clone());
  }

  /** The pool an owner-neutral stake credential currently delegates to, if any. Returns a copy. */
  public Optional<byte[]> delegationOf(CredentialRef stake) {
    Objects.requireNonNull(stake, "stake");
    return delegationOf(new Credential(stake.script(), stake.hash()));
  }

  /** All stake-pool delegations. Returns copied credentials and cloned pool ids. */
  public Map<Credential, byte[]> delegations() {
    return copyCredentialByteMap(delegations);
  }

  public int delegatorCount() {
    return delegations.size();
  }

  public boolean isRegisteredDRep(Credential drep) {
    return dreps.contains(drep);
  }

  /** All registered DRep credentials. Returns copied credentials. */
  public Set<Credential> dreps() {
    return copyCredentialSet(dreps);
  }

  public int drepCount() {
    return dreps.size();
  }

  /** The accumulated governance state (tabled proposals + votes). */
  public GovState governance() {
    return gov;
  }

  public int tabledProposalCount() {
    return gov.tabledCount();
  }

  private static Map<String, byte[]> copyByteMap(Map<String, byte[]> input) {
    Map<String, byte[]> copy = new LinkedHashMap<>();
    input.entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .forEach(e -> copy.put(e.getKey(), e.getValue().clone()));
    return Collections.unmodifiableMap(copy);
  }

  private static Map<String, Cert.PoolRegister.MetadataRef> copyMetadataMap(
      Map<String, Cert.PoolRegister.MetadataRef> input) {
    Map<String, Cert.PoolRegister.MetadataRef> copy = new LinkedHashMap<>();
    input.entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .forEach(e -> copy.put(e.getKey(), copyMetadata(e.getValue())));
    return Collections.unmodifiableMap(copy);
  }

  private static Map<String, PoolParams> copyPoolParamsMap(Map<String, PoolParams> input) {
    Map<String, PoolParams> copy = new LinkedHashMap<>();
    input.entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .forEach(e -> copy.put(e.getKey(), copyPoolParams(e.getValue())));
    return Collections.unmodifiableMap(copy);
  }

  private static Map<Credential, byte[]> copyCredentialByteMap(Map<Credential, byte[]> input) {
    Map<Credential, byte[]> copy = new LinkedHashMap<>();
    input.entrySet().stream()
        .sorted(Map.Entry.comparingByKey((a, b) -> a.toString().compareTo(b.toString())))
        .forEach(e -> copy.put(copyCredential(e.getKey()), e.getValue().clone()));
    return Collections.unmodifiableMap(copy);
  }

  private static Set<Credential> copyCredentialSet(Set<Credential> input) {
    Set<Credential> copy = new LinkedHashSet<>();
    input.stream()
        .sorted((a, b) -> a.toString().compareTo(b.toString()))
        .forEach(c -> copy.add(copyCredential(c)));
    return Collections.unmodifiableSet(copy);
  }

  private static Map<Credential, Cert.Anchor> copyCredentialAnchorMap(
      Map<Credential, Cert.Anchor> input) {
    Map<Credential, Cert.Anchor> copy = new LinkedHashMap<>();
    input.entrySet().stream()
        .sorted(Map.Entry.comparingByKey((a, b) -> a.toString().compareTo(b.toString())))
        .forEach(e -> copy.put(copyCredential(e.getKey()), copyAnchor(e.getValue())));
    return Collections.unmodifiableMap(copy);
  }

  private static Map<String, Cert.Anchor> copyAnchorMap(Map<String, Cert.Anchor> input) {
    Map<String, Cert.Anchor> copy = new LinkedHashMap<>();
    input.entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .forEach(e -> copy.put(e.getKey(), copyAnchor(e.getValue())));
    return Collections.unmodifiableMap(copy);
  }

  private static Cert.PoolRegister.MetadataRef copyMetadata(
      Cert.PoolRegister.MetadataRef metadata) {
    return new Cert.PoolRegister.MetadataRef(metadata.url(), metadata.hash());
  }

  private static Cert.Anchor copyAnchor(Cert.Anchor anchor) {
    return new Cert.Anchor(anchor.url(), anchor.hash());
  }

  private static PoolParams copyPoolParams(PoolParams params) {
    return new PoolParams(
        params.pledge(),
        params.cost(),
        params.margin(),
        params.rewardAccount(),
        params.owners(),
        params.relays(),
        params.retiredEpoch());
  }

  private static Credential copyCredential(Credential credential) {
    return new Credential(credential.isScript(), credential.hash());
  }

  private static GovState copyGovState(GovState state) {
    Map<Governance.GovActionId, Governance.ProposalProcedure> tabled = new LinkedHashMap<>();
    state.tabledProposals().entrySet().stream()
        .sorted(Map.Entry.comparingByKey(LedgerProjection::compareGovActionId))
        .forEach(e -> tabled.put(copyGovActionId(e.getKey()), copyProposal(e.getValue())));

    Map<Governance.GovActionId, Map<Governance.Voter, Governance.Vote>> votes =
        new LinkedHashMap<>();
    state.votes().entrySet().stream()
        .sorted(Map.Entry.comparingByKey(LedgerProjection::compareGovActionId))
        .forEach(
            e -> {
              Map<Governance.Voter, Governance.Vote> perVoter = new LinkedHashMap<>();
              e.getValue().entrySet().stream()
                  .sorted(Map.Entry.comparingByKey(LedgerProjection::compareVoter))
                  .forEach(v -> perVoter.put(copyVoter(v.getKey()), v.getValue()));
              votes.put(copyGovActionId(e.getKey()), perVoter);
            });
    return GovState.seeded(tabled, votes);
  }

  private static Governance.ProposalProcedure copyProposal(Governance.ProposalProcedure proposal) {
    return new Governance.ProposalProcedure(
        proposal.deposit(),
        proposal.rewardAccount(),
        copyGovAction(proposal.action()),
        proposal.anchor().map(LedgerProjection::copyAnchor));
  }

  private static Governance.GovAction copyGovAction(Governance.GovAction action) {
    return switch (action) {
      case Governance.GovAction.ParameterChange a ->
          new Governance.GovAction.ParameterChange(
              a.prevActionId().map(LedgerProjection::copyGovActionId),
              a.protocolParamUpdate(),
              a.guardrailScriptHash().map(byte[]::clone));
      case Governance.GovAction.HardForkInitiation a ->
          new Governance.GovAction.HardForkInitiation(
              a.prevActionId().map(LedgerProjection::copyGovActionId), a.protocolVersion());
      case Governance.GovAction.TreasuryWithdrawals a ->
          new Governance.GovAction.TreasuryWithdrawals(
              a.rewardAccounts().stream().map(byte[]::clone).toList(),
              new ArrayList<>(a.coins()),
              a.totalWithdrawal(),
              a.guardrailScriptHash().map(byte[]::clone));
      case Governance.GovAction.NoConfidence a ->
          new Governance.GovAction.NoConfidence(
              a.prevActionId().map(LedgerProjection::copyGovActionId));
      case Governance.GovAction.UpdateCommittee a ->
          new Governance.GovAction.UpdateCommittee(
              a.prevActionId().map(LedgerProjection::copyGovActionId),
              a.removed().stream().map(LedgerProjection::copyCredential).toList(),
              a.added().stream()
                  .map(
                      m ->
                          new Governance.CommitteeMember(
                              copyCredential(m.coldCredential()), m.epoch()))
                  .toList(),
              a.quorum());
      case Governance.GovAction.NewConstitution a ->
          new Governance.GovAction.NewConstitution(
              a.prevActionId().map(LedgerProjection::copyGovActionId),
              a.scriptHash().map(byte[]::clone),
              a.anchor().map(LedgerProjection::copyAnchor));
      case Governance.GovAction.InfoAction ignored -> new Governance.GovAction.InfoAction();
    };
  }

  private static Governance.GovActionId copyGovActionId(Governance.GovActionId id) {
    return new Governance.GovActionId(id.txId(), id.index());
  }

  private static Governance.Voter copyVoter(Governance.Voter voter) {
    return new Governance.Voter(voter.role(), voter.hash());
  }

  private static int compareGovActionId(Governance.GovActionId a, Governance.GovActionId b) {
    int tx = HEX.formatHex(a.txId()).compareTo(HEX.formatHex(b.txId()));
    return tx != 0 ? tx : Integer.compare(a.index(), b.index());
  }

  private static int compareVoter(Governance.Voter a, Governance.Voter b) {
    int role = a.role().compareTo(b.role());
    return role != 0 ? role : HEX.formatHex(a.hash()).compareTo(HEX.formatHex(b.hash()));
  }

  private static <K> void restore(Map<K, byte[]> map, K key, byte[] prev) {
    if (prev == null) {
      map.remove(key);
    } else {
      map.put(key, prev);
    }
  }

  private static <K, V> void putOrRemove(Map<K, V> map, K key, V prev) {
    if (prev == null) {
      map.remove(key);
    } else {
      map.put(key, prev);
    }
  }

  /** A block's inverse-op journal + the governance/tip to restore. */
  private static final class Undo {
    private final IndexPoint previousTip;
    private final GovState previousGov;
    private final Deque<Runnable> inverse = new ArrayDeque<>();

    Undo(IndexPoint previousTip, GovState previousGov) {
      this.previousTip = previousTip;
      this.previousGov = previousGov;
    }

    void add(Runnable r) {
      inverse.push(r);
    }

    void undoAll() {
      while (!inverse.isEmpty()) {
        inverse.pop().run();
      }
    }
  }
}
