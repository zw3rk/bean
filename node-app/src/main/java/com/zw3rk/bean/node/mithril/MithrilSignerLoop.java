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
package com.zw3rk.bean.node.mithril;

import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * The in-JVM Mithril signer loop (design phase S4, {@code lode/plan/bean-native-mithril.md} §4) — a
 * virtual-thread tick loop mirroring the stock signer's state machine ({@code
 * mithril-signer/src/runtime/state_machine.rs}): per cycle it reads bean's own time point,
 * re-registers on an epoch change, and — for each signed-entity type the aggregator advertises, a
 * message is open, and this signer is eligible — runs the STM lottery and submits any won single
 * signatures. It aggregates nothing (the aggregator's job) and never destabilises forging: a tick
 * error is logged and retried next cycle ({@link TickOutcome#ERROR}), never fatal (the Rust {@code
 * RuntimeError::is_critical} discipline).
 *
 * <h2>Entity-type selection — sign whatever the node CAN</h2>
 *
 * Each cycle the loop attempts <b>every</b> entity type it supports, isolating each so one's
 * failure never blocks another (plan §6.5.4):
 *
 * <ul>
 *   <li><b>{@code MithrilStakeDistribution}</b> — <em>always attempted</em> when advertised + open.
 *       Its message is the seed parts only ({@link
 *       MithrilSingleSignature#mithrilStakeDistributionMessage}), needing σ (which bean always has)
 *       and <b>no</b> immutable digest, so a Mithril-snapshot-bootstrapped producer — like the
 *       ZW3RK mainnet node — can sign it natively.
 *   <li><b>{@code CardanoDatabase}</b> — attempted only when its from-genesis digest is available;
 *       {@link SignerContext#cardanoDatabaseMerkleRoot} throws on a snapshot store that cannot fold
 *       chunk 0, which the loop catches and reports as {@link
 *       TickOutcome#CARDANO_DATABASE_UNAVAILABLE} (never fatal, never blocking the MSD signature).
 * </ul>
 *
 * So a snapshot node signs {@code MithrilStakeDistribution} and gracefully skips {@code
 * CardanoDatabase}; a from-genesis node signs both.
 *
 * <h2>Collaborators</h2>
 *
 * <ul>
 *   <li>{@link MithrilChainObserver} (S3) — epoch + beacon, sourced from bean's own ledger/store.
 *   <li>{@link SignerAggregatorClient} — the aggregator POSTs + {@code /epoch-settings} params.
 *   <li>{@link MithrilSignerKeyCustody} (S1) — per-epoch BLS key + the forge KES signature at
 *       registration.
 *   <li>{@link SignerContext} — the remaining live inputs kept behind a seam so the whole loop is
 *       driven by a mock in the offline closed-loop gate and by the running node in production: the
 *       current KES period, the {@code CardanoDatabase} merkle root over the settled store (S2),
 *       the epoch's registered signer set with σ stakes (S3), and whether a message is open to
 *       sign.
 * </ul>
 *
 * <p><b>Warm-up / key continuity (live residual).</b> Mithril has a two-epoch warm-up (register in
 * {@code e} ⇒ sign from {@code e+2}, {@code SIGNER_SIGNING_OFFSET}); a signer must reuse the
 * <em>same</em> per-epoch BLS key it registered, so the stock signer persists it. This loop
 * registers every epoch (idempotent) and reuses {@link MithrilSignerKeyCustody}'s in-memory
 * per-epoch cache, which is sufficient within a process; a restart-durable per-epoch key store is
 * the documented live residual (research §2 / plan §4 {@code MithrilKeyStore}). The offline gate
 * drives a single coherent epoch, proving the crypto pipeline end-to-end.
 */
public final class MithrilSignerLoop {

  private static final System.Logger LOG = System.getLogger(MithrilSignerLoop.class.getName());

  /** The Mithril {@code CardanoDatabase} entity type (from-genesis digest; wire name). */
  private static final String CARDANO_DATABASE = "CardanoDatabase";

  /** The Mithril {@code MithrilStakeDistribution} entity type (snapshot-friendly; wire name). */
  private static final String MITHRIL_STAKE_DISTRIBUTION = "MithrilStakeDistribution";

  /** The remaining live inputs, behind a seam so the loop is mock-drivable offline. */
  public interface SignerContext {
    /** Current KES period = settled-tip slot / slotsPerKESPeriod (genesis params). */
    long currentKesPeriod();

    /** The {@code cardano_database_merkle_root} over the settled store up to the beacon (S2). */
    String cardanoDatabaseMerkleRoot(MithrilBeacon beacon);

    /** The epoch's full registered signer set (each party's {@code vk96} + σ stake), incl. self. */
    List<MithrilAvk.Party> registeredSignerSet(long epoch);

    /** The open {@code CardanoDatabase} message's seed parts, or empty if none is open to sign. */
    Optional<SeedParts> openCardanoDatabaseMessage(long epoch);

    /**
     * The open {@code MithrilStakeDistribution} message's seed parts, or empty if none is open to
     * sign. An MSD message is <b>only</b> the seed parts ({@link
     * MithrilSingleSignature#mithrilStakeDistributionMessage}), so these are all a signer needs —
     * no immutable digest. This is the <b>snapshot-friendly</b> entity: a
     * Mithril-snapshot-bootstrapped node (which has σ but not a from-genesis {@link
     * com.zw3rk.bean.storage.ImmutableDb}) can sign it while {@link
     * #openCardanoDatabaseMessage} fail-safes. The default is empty (the offline gate that only
     * exercises {@code CardanoDatabase} does not open an MSD message); {@link LiveSignerContext}
     * sources the seed parts from the aggregator's certificate, exactly as for {@code
     * CardanoDatabase}.
     */
    default Optional<SeedParts> openMithrilStakeDistributionMessage(long epoch) {
      return Optional.empty();
    }

    /**
     * The <b>σ-equivalence startup gate</b> (OQ-8, {@code lode/plan/bean-native-mithril.md} §3): a
     * reason to <b>refuse</b> registration for {@code epoch}, or empty to proceed. The live context
     * returns non-empty (fail-closed, loudly logged) when bean's own stake distribution does not
     * credit this pool with any stake for the signing epoch — registering then would be futile (the
     * aggregator's PoolID/stake check rejects it) and, worse, could submit a wrong-stake key whose
     * AVK diverges from every other signer's. The default proceeds (the offline gate models a
     * self-consistent σ), so this seam adds no behaviour to the offline path.
     */
    default Optional<String> registrationRejectionReason(long epoch) {
      return Optional.empty();
    }

    /**
     * Map bean's <em>observed</em> beacon (the chunk containing bean's settled tip, {@link
     * BeanMithrilChainObserver}) to the beacon this signer will actually sign + digest. The default
     * is identity (the offline gate signs the observed beacon against a mock root); the live
     * context returns the last <b>fully-sealed</b> chunk below the settled tip, because bean's own
     * {@link MithrilImmutableDigester} can only reproduce a complete chunk's bytes (the open tip
     * chunk is not yet digestible), so the signed {@code immutable_file_number} and the merkle root
     * stay coherent. Which sealed beacon the aggregator's open message actually wants (aggregator-
     * advertised vs signer-observed, OQ-6) is the documented live residual pinned on
     * release-preprod.
     */
    default MithrilBeacon signableBeacon(MithrilBeacon observed) {
      return observed;
    }
  }

  /**
   * The common message parts the aggregator's open message publishes (the seed builder's output).
   */
  public record SeedParts(
      String nextAggregateVerificationKeyHex, String nextProtocolParametersJson) {}

  /** Loop configuration. */
  public record Config(Duration tickInterval, boolean requireEntityAdvertised) {
    public Config {
      if (tickInterval.isNegative() || tickInterval.isZero()) {
        throw new IllegalArgumentException("tick interval must be positive");
      }
    }

    /**
     * Defaults: 30s tick, and require the aggregator to advertise CardanoDatabase before
     * registering.
     */
    public static Config defaults() {
      return new Config(Duration.ofSeconds(30), true);
    }
  }

  /** What a single {@link #tick()} did (for tests + observability). */
  public enum TickOutcome {
    /** No epoch known yet (pre-genesis / unseeded). */
    INIT,
    /** Registered (or re-registered) the epoch's key with the aggregator. */
    REGISTERED,
    /** Registered but the aggregator advertises none of the entity types bean can sign. */
    ENTITY_NOT_ADVERTISED,
    /** The σ-gate refused registration (bean's stake distribution does not credit this pool). */
    REGISTRATION_BLOCKED,
    /** Registered; no message of any supported entity type is open to sign this cycle. */
    NO_OPEN_MESSAGE,
    /**
     * A {@code CardanoDatabase} message is open but its from-genesis digest is unavailable on this
     * store (a Mithril-snapshot-bootstrapped node) — CardanoDatabase is skipped, never fatal, and
     * the {@code MithrilStakeDistribution} path is unaffected.
     */
    CARDANO_DATABASE_UNAVAILABLE,
    /** Already signed this beacon this epoch — nothing more to submit. */
    ALREADY_SIGNED,
    /** Registered but this signer is not (yet) in the epoch's signer set (warm-up not elapsed). */
    NOT_ELIGIBLE,
    /** Eligible and signed, but won no lottery index this round (mithril {@code LotteryLost}). */
    LOTTERY_LOST,
    /** Won the lottery and submitted a single signature. */
    SIGNED,
    /** A recoverable error this cycle — logged, retried next tick (never fatal). */
    ERROR
  }

  private final MithrilChainObserver observer;
  private final SignerAggregatorClient aggregator;
  private final MithrilSignerKeyCustody custody;
  private final SignerContext context;
  private final Config config;

  // Mutable loop state, confined to the single signer thread (never shared). registeredEpoch tracks
  // the last epoch we registered for; the two lastSigned* markers dedupe re-signing an entity's
  // beacon within an epoch (CardanoDatabase keys on the immutable file number;
  // MithrilStakeDistribution,
  // whose beacon is only the epoch, keys on the epoch itself).
  private long registeredEpoch = -1;
  private long lastSignedImmutableFile = -1;
  private long lastSignedMsdEpoch = -1;
  private volatile Thread thread;

  public MithrilSignerLoop(
      MithrilChainObserver observer,
      SignerAggregatorClient aggregator,
      MithrilSignerKeyCustody custody,
      SignerContext context,
      Config config) {
    this.observer = observer;
    this.aggregator = aggregator;
    this.custody = custody;
    this.context = context;
    this.config = config;
  }

  /** Start the loop on an isolated virtual thread. Idempotent; {@link #stop()} to end it. */
  public synchronized void start() {
    if (thread != null) {
      return;
    }
    thread =
        Thread.ofVirtual()
            .name("mithril-signer")
            .start(
                () -> {
                  while (!Thread.currentThread().isInterrupted()) {
                    tick(); // self-contained: never throws
                    try {
                      Thread.sleep(config.tickInterval());
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                      return;
                    }
                  }
                });
  }

  /** Stop the loop thread. */
  public synchronized void stop() {
    if (thread != null) {
      thread.interrupt();
      thread = null;
    }
  }

  /**
   * Run one cycle of the state machine. Fully self-contained: any exception is caught, logged, and
   * reported as {@link TickOutcome#ERROR} so neither the loop nor a test caller ever sees a throw —
   * the signer must never destabilise the node.
   */
  public TickOutcome tick() {
    try {
      long epoch = observer.currentEpoch();
      if (epoch < 0) {
        return TickOutcome.INIT;
      }

      // 1. Register (or re-register) on an epoch change.
      if (epoch != registeredEpoch) {
        return register(epoch);
      }

      // 2. Sign each supported entity type that is advertised, open, and eligible. The two attempts
      //    are independent: MithrilStakeDistribution is snapshot-safe (no immutable digest), while
      //    CardanoDatabase self-fail-safes on a snapshot store — so a snapshot node still signs
      // MSD.
      //    The aggregator params are read once and shared (same k/m/phi_f for every entity).
      SignerAggregatorClient.AggregatorFeatures features = aggregator.features();
      SignerAggregatorClient.ProtocolParams params = aggregator.epochSettings().params();
      TickOutcome msd = signMithrilStakeDistribution(epoch, features, params);
      TickOutcome cdb = signCardanoDatabase(epoch, features, params);
      return moreSignificant(msd, cdb);
    } catch (Exception e) {
      // Fail-safe: a signer error is never fatal to the node — log and retry next cycle.
      LOG.log(Level.WARNING, "mithril: signer tick failed (will retry next cycle)", e);
      return TickOutcome.ERROR;
    }
  }

  /**
   * Register (or re-register) this epoch's key. Gated by the aggregator advertising at least one
   * entity type bean can sign and by the σ-equivalence startup gate (OQ-8) — never register a key
   * the network's stake distribution would not back.
   */
  private TickOutcome register(long epoch) throws java.io.IOException {
    if (config.requireEntityAdvertised()) {
      SignerAggregatorClient.AggregatorFeatures features = aggregator.features();
      if (!features.signs(MITHRIL_STAKE_DISTRIBUTION) && !features.signs(CARDANO_DATABASE)) {
        return TickOutcome.ENTITY_NOT_ADVERTISED;
      }
    }
    // σ-equivalence startup gate (OQ-8): never register a key the network's stake distribution
    // would not back — fail closed and loudly, retry next cycle (the σ may fold into view).
    Optional<String> reject = context.registrationRejectionReason(epoch);
    if (reject.isPresent()) {
      LOG.log(
          Level.WARNING,
          () ->
              "mithril: NOT registering signer for epoch "
                  + epoch
                  + " — σ gate refused: "
                  + reject.get());
      return TickOutcome.REGISTRATION_BLOCKED;
    }
    aggregator.registerSigner(custody.registerSignerBody(epoch, context.currentKesPeriod()));
    registeredEpoch = epoch;
    lastSignedImmutableFile = -1;
    lastSignedMsdEpoch = -1;
    LOG.log(Level.INFO, () -> "mithril: registered signer for epoch " + epoch);
    return TickOutcome.REGISTERED;
  }

  /**
   * Attempt to sign the epoch's open {@code MithrilStakeDistribution} message — the snapshot-safe
   * entity. Its beacon is only the epoch and its message is the seed parts alone, so no immutable
   * digest is touched; the σ-derived AVK + lottery are the same as any other entity.
   */
  private TickOutcome signMithrilStakeDistribution(
      long epoch,
      SignerAggregatorClient.AggregatorFeatures features,
      SignerAggregatorClient.ProtocolParams params)
      throws java.io.IOException {
    if (config.requireEntityAdvertised() && !features.signs(MITHRIL_STAKE_DISTRIBUTION)) {
      return TickOutcome.ENTITY_NOT_ADVERTISED;
    }
    Optional<SeedParts> open = context.openMithrilStakeDistributionMessage(epoch);
    if (open.isEmpty()) {
      return TickOutcome.NO_OPEN_MESSAGE;
    }
    if (epoch == lastSignedMsdEpoch) {
      return TickOutcome.ALREADY_SIGNED;
    }
    List<MithrilAvk.Party> signerSet = context.registeredSignerSet(epoch);
    byte[] ownVk = custody.verificationKey(epoch);
    if (signerSet.stream().noneMatch(p -> Arrays.equals(p.vk96(), ownVk))) {
      return TickOutcome.NOT_ELIGIBLE; // warm-up not elapsed; our key is not in this epoch's set
    }

    ProtocolMessage message =
        MithrilSingleSignature.mithrilStakeDistributionMessage(
            epoch,
            open.get().nextAggregateVerificationKeyHex(),
            open.get().nextProtocolParametersJson());

    Optional<String> body =
        MithrilSingleSignature.build(
            MithrilSignerWire.entityTypeMithrilStakeDistributionJson(epoch),
            message,
            signerSet,
            ownVk,
            custody.blsSecretKey(epoch),
            params,
            custody.partyId());
    if (body.isEmpty()) {
      return TickOutcome.LOTTERY_LOST;
    }

    SignerAggregatorClient.SignatureOutcome outcome = aggregator.registerSignatures(body.get());
    lastSignedMsdEpoch = epoch;
    LOG.log(
        Level.INFO,
        () ->
            "mithril: submitted single signature for MithrilStakeDistribution beacon epoch="
                + epoch
                + " ("
                + outcome
                + ")");
    return TickOutcome.SIGNED;
  }

  /**
   * Attempt to sign the epoch's open {@code CardanoDatabase} message. Needs a from-genesis
   * immutable digest ({@link SignerContext#cardanoDatabaseMerkleRoot}); on a
   * Mithril-snapshot-bootstrapped store that cannot fold chunk 0 that call throws, which is caught
   * here and reported as {@link TickOutcome#CARDANO_DATABASE_UNAVAILABLE} — the CardanoDatabase
   * entity is skipped, never fatal, and never blocks the MithrilStakeDistribution path.
   */
  private TickOutcome signCardanoDatabase(
      long epoch,
      SignerAggregatorClient.AggregatorFeatures features,
      SignerAggregatorClient.ProtocolParams params)
      throws java.io.IOException {
    if (config.requireEntityAdvertised() && !features.signs(CARDANO_DATABASE)) {
      return TickOutcome.ENTITY_NOT_ADVERTISED;
    }
    Optional<SeedParts> open = context.openCardanoDatabaseMessage(epoch);
    if (open.isEmpty()) {
      return TickOutcome.NO_OPEN_MESSAGE;
    }
    // Sign the beacon bean can coherently digest (the last sealed chunk), not the open tip chunk.
    MithrilBeacon beacon = context.signableBeacon(observer.beacon());
    if (beacon.immutableFileNumber() == lastSignedImmutableFile) {
      return TickOutcome.ALREADY_SIGNED;
    }

    List<MithrilAvk.Party> signerSet = context.registeredSignerSet(epoch);
    byte[] ownVk = custody.verificationKey(epoch);
    if (signerSet.stream().noneMatch(p -> Arrays.equals(p.vk96(), ownVk))) {
      return TickOutcome.NOT_ELIGIBLE; // warm-up not elapsed; our key is not in this epoch's set
    }

    // The from-genesis digest is the only snapshot-sensitive step: a snapshot-bootstrapped store
    // cannot fold chunk 0, so cardanoDatabaseMerkleRoot throws. Isolate it so CardanoDatabase
    // degrades to a graceful skip rather than taking down the whole tick (and the MSD signature).
    String merkleRoot;
    try {
      merkleRoot = context.cardanoDatabaseMerkleRoot(beacon);
    } catch (RuntimeException digestUnavailable) {
      LOG.log(
          Level.DEBUG,
          () ->
              "mithril: CardanoDatabase digest unavailable for epoch "
                  + epoch
                  + " (snapshot-bootstrapped store cannot fold from genesis) — signing"
                  + " MithrilStakeDistribution only: "
                  + digestUnavailable.getMessage());
      return TickOutcome.CARDANO_DATABASE_UNAVAILABLE;
    }

    ProtocolMessage message =
        MithrilSingleSignature.cardanoDatabaseMessage(
            epoch,
            merkleRoot,
            open.get().nextAggregateVerificationKeyHex(),
            open.get().nextProtocolParametersJson());

    Optional<String> body =
        MithrilSingleSignature.build(
            MithrilSignerWire.entityTypeCardanoDatabaseJson(
                beacon.epoch(), beacon.immutableFileNumber()),
            message,
            signerSet,
            ownVk,
            custody.blsSecretKey(epoch),
            params,
            custody.partyId());
    if (body.isEmpty()) {
      return TickOutcome.LOTTERY_LOST;
    }

    SignerAggregatorClient.SignatureOutcome outcome = aggregator.registerSignatures(body.get());
    lastSignedImmutableFile = beacon.immutableFileNumber();
    LOG.log(
        Level.INFO,
        () ->
            "mithril: submitted single signature for CardanoDatabase beacon epoch="
                + beacon.epoch()
                + " immutable="
                + beacon.immutableFileNumber()
                + " ("
                + outcome
                + ")");
    return TickOutcome.SIGNED;
  }

  /**
   * Combine the two per-entity outcomes into the tick's summary: the one that did the most
   * significant work. The ranking (high → low) is {@code SIGNED} &gt; {@code LOTTERY_LOST} &gt;
   * {@code NOT_ELIGIBLE} &gt; {@code CARDANO_DATABASE_UNAVAILABLE} &gt; {@code ALREADY_SIGNED} &gt;
   * {@code NO_OPEN_MESSAGE} &gt; {@code ENTITY_NOT_ADVERTISED}, so e.g. an MSD {@code SIGNED} with
   * a CardanoDatabase {@code CARDANO_DATABASE_UNAVAILABLE} reports {@code SIGNED} for the cycle.
   */
  private static TickOutcome moreSignificant(TickOutcome a, TickOutcome b) {
    return rank(a) >= rank(b) ? a : b;
  }

  private static int rank(TickOutcome o) {
    return switch (o) {
      case SIGNED -> 6;
      case LOTTERY_LOST -> 5;
      case NOT_ELIGIBLE -> 4;
      case CARDANO_DATABASE_UNAVAILABLE -> 3;
      case ALREADY_SIGNED -> 2;
      case NO_OPEN_MESSAGE -> 1;
      default -> 0; // ENTITY_NOT_ADVERTISED and the pre-signing states (INIT/REGISTERED/…)
    };
  }
}
