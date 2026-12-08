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

import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.node.mithril.MithrilEntityFlags.Mode;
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
 *       and <b>no</b> immutable digest, so a Mithril-snapshot-bootstrapped producer — like the live
 *       mainnet producer — can sign it natively.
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
 * <h2>Epoch model — registration vs signing (source: mithril {@code entities/epoch.rs} @ {@code
 * e5f3c86b})</h2>
 *
 * The epoch a signer <b>registers</b> its key for is <b>authoritative from the aggregator</b>,
 * never bean's local ledger: it is the aggregator's advertised {@code /epoch-settings.epoch} plus
 * the fixed {@link #SIGNER_RECORDING_OFFSET recording offset} (+1). Both sides apply it — the
 * aggregator opens the registration round at {@code
 * new_time_point.epoch.offset_to_recording_epoch()} (mithril-aggregator {@code runtime/runner.rs}),
 * and the stock signer POSTs {@code epoch_of_current_data().offset_to_recording_epoch()}, keying
 * its per-epoch protocol initializer by that same recording epoch (mithril-signer {@code
 * runtime/runner.rs::register_signer_to_aggregator}). Deriving the registration epoch locally is
 * the first-mainnet-register bug this class was corrected for. The per-epoch BLS key is keyed by
 * the registration epoch, so a restart within the round reuses the identical registered key ({@link
 * MithrilSignerKeyStore}).
 *
 * <p><b>Signing.</b> Two different epochs are in play at signing epoch {@code C}, one apart, and
 * they must never be confused for one another. The <b>key</b> the loop signs with is the one it
 * stored under {@link #signingKeyLabel signingKeyLabel(C)} = {@code C−1} — the label it POSTed
 * while the aggregator was advertising {@code C−2}. The <b>round</b> whose recorded stakes build
 * the epoch's AVK is {@link #registeredDuring registeredDuring(C)} = {@code C−2}, the round {@code
 * /signers/registered} reports as signing at {@code C}. {@link #SIGNER_SIGNING_OFFSET} has the
 * derivation, the live proof of both halves, and the two historical bugs that came of reading one
 * of these numbers as the other — each of which failed the membership check on every tick and left
 * every epoch's registration silently un-signed.
 */
public final class MithrilSignerLoop {

  private static final System.Logger LOG = System.getLogger(MithrilSignerLoop.class.getName());

  /** The Mithril {@code CardanoDatabase} entity type (from-genesis digest; wire name). */
  private static final String CARDANO_DATABASE = "CardanoDatabase";

  /** The Mithril {@code MithrilStakeDistribution} entity type (snapshot-friendly; wire name). */
  private static final String MITHRIL_STAKE_DISTRIBUTION = "MithrilStakeDistribution";

  /**
   * Mithril's fixed <b>signer-registration recording offset</b> ({@code SIGNER_RECORDING_OFFSET =
   * 1}, mithril-common {@code entities/epoch.rs} @ {@code e5f3c86b}). A signer registers its
   * verification key for the aggregator's advertised <em>current</em> epoch <b>plus one</b> (the
   * "recording" epoch, {@code Epoch::offset_to_recording_epoch}) — never for its own local ledger
   * epoch. The aggregator opens the registration round at that epoch and rejects any other with
   * {@code HTTP 500 "unexpected signer registration round epoch"} — the first live mainnet register
   * hit exactly this ({@code current_round_epoch: 645, received_epoch: 643}; network epoch 644,
   * {@code /epoch-settings.epoch} = 644, round = 644 + 1 = 645).
   */
  private static final long SIGNER_RECORDING_OFFSET = 1;

  /**
   * Mithril's fixed <b>signer warm-up offset</b> ({@code SIGNER_SIGNING_OFFSET = 2}, mithril-common
   * {@code entities/epoch.rs} @ {@code e5f3c86b}): the registration round recorded <em>during</em>
   * aggregator epoch {@code E} is the round in force at {@code E + 2}. The aggregator states that
   * outright — {@code registered_at + 2 == signing_at} on {@code /signers/registered/E}.
   *
   * <p><b>Three epochs, two offsets, one composition.</b> Mithril time-points a signer with three
   * constants: {@code SIGNER_RECORDING_OFFSET = 1}, {@code SIGNER_SIGNING_OFFSET = 2} and {@code
   * SIGNER_RETRIEVAL_OFFSET = -1}. bean keeps the first two and <b>derives</b> the third, because
   * the third is exactly the difference of the first two:
   *
   * <ul>
   *   <li>A signer that POSTs while the aggregator advertises epoch {@code E} registers <b>as</b>
   *       {@code E + 1} ({@link #recordingEpoch}), and bean stores the BLS key under that label —
   *       the epoch carried in its own POST body.
   *   <li>The aggregator files that registration in round {@code registered_at = E} and reports
   *       {@code signing_at = E + 2} for it ({@link #registeredDuring}, inverted). The {@code E} in
   *       {@code /signers/registered/E} means "registered <em>during</em> {@code E}" — <b>not</b>
   *       the epoch the signer posted.
   *   <li>At signing epoch {@code C} the key in force is therefore the one posted during {@code C -
   *       2}, stored under {@code (C - 2) + 1 = C - 1} ({@link #signingKeyLabel}). That is
   *       mithril-common's {@code SIGNER_RETRIEVAL_OFFSET = -1} / {@code
   *       offset_to_signer_retrieval_epoch} — reached here by composition, so there is no third,
   *       independently settable number to drift.
   * </ul>
   *
   * <p><b>Two historical bugs, both {@code NOT_ELIGIBLE} on every tick.</b> Until 2026-08-30 the
   * loop looked its own key up at {@code C} (no offset at all). From 2026-08-30 ({@code da1caba8a})
   * until 2026-09-22 it looked it up at {@code C - 2}: {@code registered_at + 2 == signing_at} was
   * read as a rule about the <em>key label</em> when it is a rule about the <em>round index</em>,
   * and the value {@code 2} was then misnamed {@code SIGNER_RETRIEVAL_OFFSET}. The round index and
   * the key label are one apart by construction — <b>never use one number for both</b>, and never
   * settle the label by citing the round relationship.
   *
   * <p>Live proof of the round half (2026-08-30): {@code GET /signers/registered/650} reports
   * {@code registered_at: 650, signing_at: 652} and its 237 parties/stakes are byte-for-byte the
   * epoch-652 certificate's OWN {@code aggregate_verification_key} ({@code nr_leaves: 237,
   * total_stake: 4201704774311371}); that same round's party-id set is byte-for-byte {@code
   * epoch-settings-652.json}'s {@code current_signers} (never round 651's, which instead matches
   * {@code next_signers} — the set that will sign epoch 653). Live proof of the label half
   * (2026-09-22): the mainnet producer's keystore holds {@code bls-epoch-655.key} … {@code
   * bls-epoch-658.key}, written at aggregator epochs 654–657 ({@code E + 1}), and at signing epoch
   * 657 the key carried in {@code current_signers} is the label-656 one. Both halves are pinned by
   * {@code Regression_mithril_signs_with_the_key_it_registered}.
   */
  static final long SIGNER_SIGNING_OFFSET = 2;

  /**
   * The <b>recording epoch</b> of a key registered while the aggregator advertises {@code
   * aggregatorEpoch}: the {@code epoch} bean POSTs in the registration body, and the keystore label
   * it files the key under. See {@link #SIGNER_SIGNING_OFFSET} for how the three epochs compose.
   */
  static long recordingEpoch(long aggregatorEpoch) {
    return aggregatorEpoch + SIGNER_RECORDING_OFFSET;
  }

  /**
   * The aggregator epoch <b>during</b> which the round in force at {@code signingEpoch} was
   * recorded: the {@code E} of {@code /signers/registered/E}, and the round whose party set {@code
   * /epoch-settings.current_signers} reflects. A <b>round index</b> — never a keystore label; for
   * that see {@link #signingKeyLabel}, which is one higher.
   */
  static long registeredDuring(long signingEpoch) {
    return signingEpoch - SIGNER_SIGNING_OFFSET;
  }

  /**
   * The keystore label of the key in force at {@code signingEpoch}: the label bean gave the key it
   * POSTed {@link #registeredDuring registeredDuring(signingEpoch)}. A composition of the two
   * offsets bean already keeps, deliberately not a constant of its own — so the load side cannot
   * drift from the store side at {@link #recordingEpoch}.
   */
  static long signingKeyLabel(long signingEpoch) {
    return recordingEpoch(registeredDuring(signingEpoch));
  }

  /**
   * The node-shutdown bound for {@link #stopAndJoin(Duration)}: long enough for an interrupted tick
   * to unwind its store read (the HTTP calls abort on the interrupt; only the local digest/fold
   * tail remains), short enough that the seven shutdown steps after it — the final UTxO and settled
   * ledger checkpoints, then the store closes — still finish inside a SIGTERM grace window. Matches
   * the bound {@code AsyncForgeTelemetry.close} already uses for its drain join.
   */
  public static final Duration SHUTDOWN_JOIN_TIMEOUT = Duration.ofSeconds(5);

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
    ERROR,

    // --- Added at the S0 interface freeze
    // (lode/plan/2026-10-04-mithril-full-signer-implementation.md
    // §4 I1) for the three new entity types. Declared here only — S2 is what makes the loop ever
    // produce one of these; until then they exist so BeaconLedger/EntityMessageBuilder callers and
    // tests have a complete, stable TickOutcome vocabulary to compile and test against. ---

    /**
     * A {@code CardanoStakeDistribution} message is open but bean cannot compute it right now (e.g.
     * the required {@code mark} stake snapshot is not yet available) — never fatal, mirrors {@link
     * #CARDANO_DATABASE_UNAVAILABLE}'s contract for a different entity.
     */
    CARDANO_STAKE_DISTRIBUTION_UNAVAILABLE,
    /**
     * A {@code CardanoTransactions} message is open but bean cannot compute it right now (e.g. the
     * range-root store has not reached the beacon's block number) — never fatal.
     */
    CARDANO_TRANSACTIONS_UNAVAILABLE,
    /**
     * {@code CardanoStakeDistribution} is open and computable, but {@link MithrilEntityFlags} has
     * it at {@link MithrilEntityFlags.Mode#OFF} — nothing is computed or submitted for it this
     * tick.
     */
    CARDANO_STAKE_DISTRIBUTION_DISABLED,
    /** As {@link #CARDANO_STAKE_DISTRIBUTION_DISABLED}, for {@code CardanoTransactions}. */
    CARDANO_TRANSACTIONS_DISABLED,
    /** As {@link #CARDANO_STAKE_DISTRIBUTION_DISABLED}, for {@code CardanoDatabase}. */
    CARDANO_DATABASE_DISABLED,
    /**
     * An entity at {@link MithrilEntityFlags.Mode#SHADOW}: its message was computed and compared
     * against a sealed certificate (MATCH or MISMATCH logged separately by the shadow comparator,
     * MW1), but nothing was submitted to the aggregator — shadow mode never signs.
     */
    SHADOW_ONLY

    // --- REVIEW round-4 flagged two gaps here; both are now resolved (S0b, plan §8 item 8) ---
    //
    // 1) rank()/moreSignificant (below) now rank every one of the six values added above
    // explicitly, via an exhaustive enum switch expression (no `default`, so a future TickOutcome
    // addition fails to compile here until it too is given a rank): CARDANO_DATABASE_UNAVAILABLE /
    // CARDANO_STAKE_DISTRIBUTION_UNAVAILABLE / CARDANO_TRANSACTIONS_UNAVAILABLE all rank 3 (tied,
    // as CARDANO_DATABASE_UNAVAILABLE already did alone); SHADOW_ONLY ties NOT_ELIGIBLE at 4 (real
    // work — the message was computed and compared — above the *_UNAVAILABLE/ALREADY_SIGNED tier,
    // but never a lottery attempt, so below LOTTERY_LOST); the three *_DISABLED values rank 0
    // (deliberate non-participation, the same significance as ENTITY_NOT_ADVERTISED). See
    // TickOutcomeRankTest for the full pinned table.
    //
    // 2) This vocabulary has no MITHRIL_STAKE_DISTRIBUTION_DISABLED, by design — and that is now
    // the resolved answer, not an open question: MithrilEntityFlags#resolveOne never lets MSD's
    // mode resolve to OFF in the first place (an operator's `cardano.bean.mithril.msd.mode=off` is
    // logged and forced to SIGN — plan §2 decision 5, "MSD and forging are never affected"), so the
    // loop can only ever observe MSD at SIGN or SHADOW and no MSD-specific DISABLED ordinal is
    // needed here.
  }

  private final MithrilChainObserver observer;
  private final SignerAggregatorClient aggregator;
  private final MithrilSignerKeyCustody custody;
  private final SignerContext context;
  private final Config config;
  private final LotteryParamsSource lottery;

  /** The new entities' runtime, or null when every one is OFF (the default): no new code runs. */
  private final MithrilEntityRuntime entities;

  /**
   * The {@code --mithril-mode} signing scope, or null for the pre-mode behaviour (the registration
   * gate checks MSD-or-CardanoDatabase only). Set by {@link MithrilSignerService} from {@code
   * NodeConfig}; tests that drive the loop directly leave it null. Written once at construction,
   * read by the signer thread only.
   */
  private final MithrilMode mode;

  // Mutable loop state, confined to the single signer thread (never shared). registeredEpoch tracks
  // the last REGISTRATION (recording) epoch we posted for — the aggregator-advertised current epoch
  // + SIGNER_RECORDING_OFFSET — so re-registration fires when the aggregator's round advances, not
  // on bean's local ledger epoch. The two lastSigned* markers dedupe re-signing an entity's beacon
  // within a round (CardanoDatabase keys on the immutable file number; MithrilStakeDistribution,
  // whose beacon is only the epoch, keys on the signing epoch itself).
  // registeredEpoch is volatile only so the entity worker can read "has the loop registered this
  // round"; it is still written by the loop thread alone.
  private volatile long registeredEpoch = -1;
  private long lastSignedImmutableFile = -1;
  private long lastSignedMsdEpoch = -1;
  // ZD88: the last successfully computed CardanoDatabase root, keyed by its beacon. The root of a
  // sealed beacon never changes, so a submit outage (5xx, retried every tick) must not redo the
  // from-genesis digest on each 30 s tick. Written by the loop thread only.
  private MithrilBeacon memoRootBeacon;
  private String memoRoot;
  // The epoch whose CardanoDatabase digest-unavailable WARNING was logged (once per epoch).
  private long digestUnavailableWarnedEpoch = -1;
  private volatile Thread thread;

  // The last tick's outcome (+ the epoch it happened at), so tick() logs at INFO only on a STATE
  // TRANSITION rather than every 30s (2880 lines/day) — the observability gap that let 18 days of
  // NOT_ELIGIBLE ticks (B1) go unnoticed: nothing at INFO level ever announced the loop was stuck,
  // and nobody greps WARNING/DEBUG-only signer output as a matter of course.
  private TickOutcome lastLoggedOutcome;
  private long lastTickEpoch = -1;

  public MithrilSignerLoop(
      MithrilChainObserver observer,
      SignerAggregatorClient aggregator,
      MithrilSignerKeyCustody custody,
      SignerContext context,
      Config config) {
    this(observer, aggregator, custody, context, config, null, null);
  }

  /**
   * As the public constructor, with the S2b collaborators: the lottery-parameter source (shared
   * with the entity runtime; {@code null} builds the default over {@code aggregator}) and the
   * runtime of the new entities ({@code null} when all are OFF — the loop then behaves exactly as
   * before S2b).
   */
  MithrilSignerLoop(
      MithrilChainObserver observer,
      SignerAggregatorClient aggregator,
      MithrilSignerKeyCustody custody,
      SignerContext context,
      Config config,
      LotteryParamsSource lottery,
      MithrilEntityRuntime entities) {
    this(observer, aggregator, custody, context, config, lottery, entities, null);
  }

  /**
   * As the seven-argument constructor, with the {@code --mithril-mode} signing scope ({@code
   * lode/plan/2026-12-05-mithril-additive-signing.md} §2): the registration gate admits the round
   * when the aggregator advertises any of the mode's entity types (a null {@code mode} keeps the
   * pre-mode MSD-or-CardanoDatabase check verbatim). Per-entity signing itself stays flag-driven
   * in {@link MithrilEntityRuntime}; the mode only widens what counts as "advertised".
   */
  MithrilSignerLoop(
      MithrilChainObserver observer,
      SignerAggregatorClient aggregator,
      MithrilSignerKeyCustody custody,
      SignerContext context,
      Config config,
      LotteryParamsSource lottery,
      MithrilEntityRuntime entities,
      MithrilMode mode) {
    this.observer = observer;
    this.aggregator = aggregator;
    this.custody = custody;
    this.context = context;
    this.config = config;
    this.lottery =
        lottery != null ? lottery : new LotteryParamsSource(new SeedPartsProvider(aggregator));
    this.entities = entities;
    this.mode = mode;
  }

  /** Whether the loop has registered the aggregator's round whose recording epoch is given. */
  boolean registeredAt(long recordingEpoch) {
    return registeredEpoch == recordingEpoch;
  }

  /**
   * Start the loop on an isolated virtual thread. Idempotent; {@link #stopAndJoin(Duration)} to end
   * it.
   */
  public synchronized void start() {
    if (thread != null) {
      return;
    }
    if (entities != null) {
      entities.start();
    }
    thread =
        Thread.ofVirtual()
            .name("mithril-signer")
            // WS78: node-wide: tick() contains its own failures; anything else halts.
            .uncaughtExceptionHandler(NodeFatal.HANDLER)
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

  /**
   * Stop the loop thread and <b>wait</b>, bounded by {@code timeout}, for it to actually exit.
   *
   * <p>An interrupt only <em>requests</em> that the loop stop, and a bare interrupt returns while a
   * tick already inside {@link SignerContext#cardanoDatabaseMerkleRoot} is still reading the {@link
   * com.zw3rk.bean.storage.ImmutableDb}. This is step 1 of the node's ordered shutdown,
   * several steps ahead of the final checkpoints and the store closes, so the step has to join —
   * otherwise the very race the ordering was introduced to remove survives inside step 1.
   *
   * <p>The wait is <b>bounded</b>, never indefinite: the signer must not be able to hold shutdown
   * (the final UTxO/settled-ledger checkpoints still have to run inside the SIGTERM grace window).
   * A tick blocked in HTTP unwinds on the interrupt; only local work — a fold/digest — can outlast
   * it, and a tick that outlasts the bound is logged and abandoned, exactly the pre-join behaviour
   * plus visibility.
   *
   * @param timeout how long to wait for the tick thread to exit; must be positive.
   * @return {@code true} if no loop thread is running when this returns (it exited, or none was
   *     started); {@code false} if the bound elapsed with the tick still in flight — the caller's
   *     signal that a later store close may still race it.
   */
  public boolean stopAndJoin(Duration timeout) {
    long deadline = System.nanoTime() + timeout.toNanos(); // one bound for loop + entity worker
    Thread running;
    synchronized (this) {
      running = thread;
      if (running == null) {
        // No loop thread, but a runtime started on its own (or by a caller that never started the
        // loop) still owns a worker and a metrics section: stop it on the same bound.
        return entities == null || entities.stopAndJoin(timeout);
      }
      running.interrupt();
    }
    boolean exited;
    try {
      exited = running.join(timeout);
    } catch (InterruptedException e) {
      // The shutdown thread itself was interrupted: give up the wait, keep the flag, report truth.
      Thread.currentThread().interrupt();
      exited = !running.isAlive();
    }
    if (entities != null) {
      // The entity worker is separate from the tick thread; it stops on the same bound and closes
      // its stores only once it is gone, so a late store close can never race a digest read.
      exited &= entities.stopAndJoin(Duration.ofNanos(Math.max(0, deadline - System.nanoTime())));
    }
    if (exited) {
      // Only now is the loop really stopped; leaving the field set on a timeout keeps start() from
      // spawning a second signer alongside a tick that is still running.
      synchronized (this) {
        if (thread == running) {
          thread = null;
        }
      }
    } else {
      LOG.log(
          Level.WARNING,
          () ->
              "mithril: signer tick still in flight after "
                  + timeout
                  + " — abandoning the wait (a later store close may race it)");
    }
    return exited;
  }

  /**
   * Run one cycle of the state machine. Fully self-contained: any exception is caught, logged, and
   * reported as {@link TickOutcome#ERROR} so neither the loop nor a test caller ever sees a throw —
   * the signer must never destabilise the node.
   *
   * <p>Logs at INFO <b>only when the outcome changes</b> from the previous tick (never per tick —
   * 2880/day at the default 30s interval would drown any other signal): {@code "mithril: state
   * <OLD> -> <NEW> (epoch <E>)"}. This is the fix for why B1 (18 days of {@code NOT_ELIGIBLE}) went
   * unnoticed: the loop never announced it was stuck at any level anyone would routinely watch.
   */
  public TickOutcome tick() {
    TickOutcome outcome = tickInner();
    if (outcome != lastLoggedOutcome) {
      TickOutcome previous = lastLoggedOutcome;
      lastLoggedOutcome = outcome;
      long epoch = lastTickEpoch;
      LOG.log(
          Level.INFO,
          () -> "mithril: state " + previous + " -> " + outcome + " (epoch " + epoch + ")");
    }
    return outcome;
  }

  private TickOutcome tickInner() {
    try {
      long signingEpoch = observer.currentEpoch();
      lastTickEpoch = signingEpoch;
      if (signingEpoch < 0) {
        return TickOutcome.INIT;
      }

      // The REGISTRATION epoch is authoritative from the aggregator, never bean's local ledger:
      // read /epoch-settings once (it also carries the STM params) and apply Mithril's fixed
      // recording offset (+1). Deriving it locally — bean's own current epoch, or a current−1 — is
      // exactly the first-mainnet-register bug (bean sent 643; the aggregator's round was 645).
      SignerAggregatorClient.EpochSettings epochSettings;
      try {
        epochSettings = aggregator.epochSettings();
      } catch (java.io.IOException | RuntimeException unreachable) {
        // Store upkeep and shadow evidence must not stall for the length of an aggregator outage:
        // kick the entity worker (never blocks) before reporting the failure.
        if (entities != null) {
          entities.kick();
        }
        throw unreachable;
      }
      long registrationEpoch = recordingEpoch(epochSettings.epoch());

      // 1. Register (or re-register) when the aggregator's registration round advances.
      if (registrationEpoch != registeredEpoch) {
        // Store upkeep and shadow evidence must not stall while registration is refused or
        // failing. The runtime itself gates every POST on registration, so this only runs the
        // bounded maintenance and comparisons; the outcome of this tick stays the registration's.
        if (entities != null) {
          entities.kick();
        }
        return register(registrationEpoch, signingEpoch);
      }

      // 2. Sign each supported entity type that is advertised, open, and eligible, for bean's own
      //    (signing-side) epoch. The two attempts are independent: MithrilStakeDistribution is
      //    snapshot-safe (no immutable digest), while CardanoDatabase self-fail-safes on a snapshot
      //    store — so a snapshot node still signs MSD. The params come from the epoch-settings read
      //    above (same k/m/phi_f for every entity), so /epoch-settings is fetched once per tick.
      SignerAggregatorClient.AggregatorFeatures features = aggregator.features();
      // S2b (plan §3 M2, §9): the lottery parameters are protocol-configuration(E-1), the legacy
      // /epoch-settings value only when the aggregator has none (equal on mainnet, so unchanged).
      SignerAggregatorClient.ProtocolParams params =
          lottery.forEpoch(signingEpoch, epochSettings.params());
      TickOutcome msd = signMithrilStakeDistribution(signingEpoch, features, params);
      // CardanoDatabase: the legacy from-genesis path runs unless the new cache-backed entity is
      // switched on (SHADOW or SIGN); then the entity runtime owns it.
      TickOutcome cdb =
          entities != null && entities.mode(SignedEntityKind.CARDANO_DATABASE) != Mode.OFF
              ? TickOutcome.NO_OPEN_MESSAGE
              : signCardanoDatabase(signingEpoch, features, params);
      TickOutcome result = moreSignificant(msd, cdb);
      if (entities != null) {
        // Never blocks: the entity worker runs on its own thread, so nothing it does (a throw, a
        // hang) can delay this tick's MSD signing or the next one.
        entities.kick();
        Optional<TickOutcome> entity = entities.drain();
        if (entity.isPresent()) {
          result = moreSignificant(result, entity.get());
        }
      }
      return result;
    } catch (Exception e) {
      // Fail-safe: a signer error is never fatal to the node — log and retry next cycle.
      LOG.log(Level.WARNING, "mithril: signer tick failed (will retry next cycle)", e);
      return TickOutcome.ERROR;
    }
  }

  /**
   * Whether the aggregator advertises at least one entity type this signer may attempt. Without a
   * mode (null — every direct test driver and the pre-mode service path) this is the historical
   * MSD-or-CardanoDatabase check verbatim; with a mode it is the union of that mode's entity
   * types, so a {@code sigma-only} signer registers on a CSD advertisement and a {@code
   * full}/{@code additive} one on a CTx advertisement too. Per-entity flags still decide what is
   * actually signed — this only admits the registration round.
   */
  private boolean anyModeEntityAdvertised(SignerAggregatorClient.AggregatorFeatures features) {
    if (mode == null) {
      return features.signs(MITHRIL_STAKE_DISTRIBUTION) || features.signs(CARDANO_DATABASE);
    }
    for (SignedEntityKind kind : SignedEntityKind.values()) {
      if (mode.defaultFor(kind) != Mode.OFF && features.signs(kind.wireTag())) {
        return true;
      }
    }
    return false;
  }

  /**
   * Register (or re-register) the aggregator's registration round. {@code registrationEpoch} is the
   * aggregator-advertised {@code /epoch-settings.epoch} plus the recording offset (see {@link
   * #SIGNER_RECORDING_OFFSET}); {@code signingEpoch} is bean's own current ledger epoch (the one it
   * can answer σ for). Gated by the aggregator advertising at least one entity type bean can sign
   * and by the σ-equivalence startup gate (OQ-8) — never register a key the network's stake
   * distribution would not back.
   */
  private TickOutcome register(long registrationEpoch, long signingEpoch)
      throws java.io.IOException {
    if (config.requireEntityAdvertised()) {
      SignerAggregatorClient.AggregatorFeatures features = aggregator.features();
      if (!anyModeEntityAdvertised(features)) {
        return TickOutcome.ENTITY_NOT_ADVERTISED;
      }
    }
    // σ-equivalence startup gate (OQ-8): never register a key the network's stake distribution
    // would not back — fail closed and loudly, retry next cycle (the σ may fold into view). It is
    // checked on bean's own signing-side epoch (the one bean's ledger can answer σ for via its
    // set/mark snapshots), not the future registration epoch; it is an advisory "do we have any
    // stake at all" pre-check — the authoritative stake check is aggregator-side against the
    // recording epoch's stakes.
    Optional<String> reject = context.registrationRejectionReason(signingEpoch);
    if (reject.isPresent()) {
      LOG.log(
          Level.WARNING,
          () ->
              "mithril: NOT registering signer for epoch "
                  + registrationEpoch
                  + " — σ gate refused: "
                  + reject.get());
      return TickOutcome.REGISTRATION_BLOCKED;
    }
    // Register the per-epoch BLS key + KES-signed vk‖pop for the REGISTRATION (recording) epoch,
    // and key the durable keystore by it, so a restart within the round reuses the identical
    // registered key. The KES period is the current-slot evolution (independent of the Mithril
    // epoch); it authorizes the registration-epoch BLS vk under the forge opcert.
    try {
      aggregator.registerSigner(
          custody.registerSignerBody(registrationEpoch, context.currentKesPeriod()));
    } catch (AggregatorHttpException e) {
      // 409 Conflict is the standard REST signal for "this exact resource already exists" — the
      // durable keystore (MithrilSignerKeyStore) means a restart mid-round re-POSTs the IDENTICAL
      // registration it already submitted, and that must not be loud. Deliberately narrow: every
      // OTHER 4xx (and every 5xx) stays loud and propagates — that is how the 2026-07-20
      // wrong-epoch bug (aggregator: "unexpected signer registration round epoch") was caught, and
      // a broader "any 4xx means already-registered" rule would have silently swallowed it.
      if (e.statusCode() != 409) {
        throw e;
      }
      LOG.log(
          Level.INFO,
          () ->
              "mithril: registration for epoch "
                  + registrationEpoch
                  + " already recorded (HTTP 409) — treating as registered");
    }
    registeredEpoch = registrationEpoch;
    lastSignedImmutableFile = -1;
    lastSignedMsdEpoch = -1;
    LOG.log(Level.INFO, () -> "mithril: registered signer for epoch " + registrationEpoch);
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
    if (entities != null && !entities.msdSigns()) {
      return TickOutcome.SHADOW_ONLY; // msd.mode=shadow: the runtime compares, nothing is posted
    }
    Optional<SeedParts> open = context.openMithrilStakeDistributionMessage(epoch);
    if (open.isEmpty()) {
      return TickOutcome.NO_OPEN_MESSAGE;
    }
    if (epoch == lastSignedMsdEpoch) {
      return TickOutcome.ALREADY_SIGNED;
    }
    // bean signs with the key it REGISTERED for this epoch's round: the label it POSTed while the
    // aggregator advertised registeredDuring(epoch), i.e. signingKeyLabel(epoch) = epoch - 1. That
    // is one ABOVE the round index the AVK is built from — see SIGNER_SIGNING_OFFSET.
    // Load-only: a past epoch bean never actually registered under must never mint (and persist) a
    // throwaway key just to fail this membership check a moment later.
    long keyLabel = signingKeyLabel(epoch);
    Optional<byte[]> ownVkOpt = custody.loadedVerificationKey(keyLabel);
    if (ownVkOpt.isEmpty()) {
      return TickOutcome.NOT_ELIGIBLE; // nothing registered under that label — no key exists
    }
    byte[] ownVk = ownVkOpt.get();
    List<MithrilAvk.Party> signerSet = context.registeredSignerSet(epoch);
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
            custody.blsSecretKey(keyLabel),
            params,
            custody.partyId());
    if (body.isEmpty()) {
      return TickOutcome.LOTTERY_LOST;
    }

    return submitSignature(
        body.get(),
        "MithrilStakeDistribution beacon epoch=" + epoch,
        () -> lastSignedMsdEpoch = epoch);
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

    // bean signs with the key it REGISTERED for this epoch's round: the label it POSTed while the
    // aggregator advertised registeredDuring(epoch), i.e. signingKeyLabel(epoch) = epoch - 1. That
    // is one ABOVE the round index the AVK is built from — see SIGNER_SIGNING_OFFSET.
    // Load-only: a past epoch bean never actually registered under must never mint (and persist) a
    // throwaway key just to fail this membership check a moment later.
    long keyLabel = signingKeyLabel(epoch);
    Optional<byte[]> ownVkOpt = custody.loadedVerificationKey(keyLabel);
    if (ownVkOpt.isEmpty()) {
      return TickOutcome.NOT_ELIGIBLE; // nothing registered under that label — no key exists
    }
    byte[] ownVk = ownVkOpt.get();
    List<MithrilAvk.Party> signerSet = context.registeredSignerSet(epoch);
    if (signerSet.stream().noneMatch(p -> Arrays.equals(p.vk96(), ownVk))) {
      return TickOutcome.NOT_ELIGIBLE; // warm-up not elapsed; our key is not in this epoch's set
    }

    // The from-genesis digest is the only snapshot-sensitive step: a snapshot-bootstrapped store
    // cannot fold chunk 0, so cardanoDatabaseMerkleRoot throws. Isolate it so CardanoDatabase
    // degrades to a graceful skip rather than taking down the whole tick (and the MSD signature).
    String merkleRoot;
    try {
      if (beacon.equals(memoRootBeacon)) {
        merkleRoot = memoRoot;
      } else {
        merkleRoot = context.cardanoDatabaseMerkleRoot(beacon);
        memoRootBeacon = beacon;
        memoRoot = merkleRoot;
      }
    } catch (RuntimeException digestUnavailable) {
      warnCardanoDatabaseDigestUnavailable(epoch, digestUnavailable);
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
            custody.blsSecretKey(keyLabel),
            params,
            custody.partyId());
    if (body.isEmpty()) {
      return TickOutcome.LOTTERY_LOST;
    }

    return submitSignature(
        body.get(),
        "CardanoDatabase beacon epoch="
            + beacon.epoch()
            + " immutable="
            + beacon.immutableFileNumber(),
        () -> lastSignedImmutableFile = beacon.immutableFileNumber());
  }

  /**
   * The legacy CardanoDatabase path's skip, at WARNING once per epoch (rel-mithril 2026-11-22). The
   * tick runs every 30 s and a snapshot-bootstrapped store cannot gain the from-genesis digest
   * within an epoch, so a WARNING per tick (about 2,800 a day, seen on the mainnet producer) adds
   * nothing after the first and drowns the signer's state lines. Called on the loop thread only.
   */
  void warnCardanoDatabaseDigestUnavailable(long epoch, RuntimeException cause) {
    if (epoch == digestUnavailableWarnedEpoch) {
      return;
    }
    digestUnavailableWarnedEpoch = epoch;
    logCardanoDatabaseDigestUnavailable(epoch, cause);
  }

  /**
   * WS79 (WS77-REVIEW F6): the CardanoDatabase digest-unavailable skip is loud — WARNING, naming
   * the epoch, the remedy, and the decode failure's cause — not the DEBUG this used to be, which
   * sits below a node's default log level and left the degrade to MithrilStakeDistribution-only
   * signing invisible in practice. The common cause (a snapshot-bootstrapped store, which cannot
   * fold a from-genesis digest) is expected and not itself an error; a store that refused a settled
   * block elsewhere (WS77 F6) would also throw here, so the remedy covers both.
   */
  static void logCardanoDatabaseDigestUnavailable(long epoch, RuntimeException cause) {
    LOG.log(
        Level.WARNING,
        () ->
            "mithril: CardanoDatabase digest unavailable for epoch "
                + epoch
                + " — skipping CardanoDatabase signing this tick (MithrilStakeDistribution signing"
                + " is unaffected). Expected on a snapshot-bootstrapped store, which cannot fold a"
                + " digest from genesis; if this store should hold genesis data, re-sync it from"
                + " the network or a trusted snapshot. Cause: "
                + cause.getMessage());
  }

  /**
   * Submit a won single-signature body, classifying the aggregator's response (B4, {@code
   * lode/plan/bean-native-mithril.md} §6.6): success and a <b>terminal</b> {@code 4xx} both mark
   * the dedupe (via {@code markSubmitted}) and never re-POST an identical body — a {@code 4xx}
   * means the aggregator has definitively rejected this submission (the message is closed, or this
   * is a superseded duplicate), never something an identical retry could fix. A {@code 5xx} or
   * network failure is unclassified and propagates unchanged, so {@link #tick()}'s existing
   * catch-log-and-retry still applies. Before this method existed the dedupe marker was only set on
   * success, so a {@code 4xx} rejection re-POSTed the same doomed body every tick (every 30s) for
   * the rest of the epoch.
   */
  private TickOutcome submitSignature(String body, String entityDescription, Runnable markSubmitted)
      throws java.io.IOException {
    SignerAggregatorClient.SignatureOutcome outcome;
    try {
      outcome = aggregator.registerSignatures(body);
    } catch (AggregatorHttpException e) {
      if (!e.isClientError()) {
        throw e; // 5xx / network — unchanged: tick() logs and retries next cycle
      }
      markSubmitted.run();
      LOG.log(
          Level.INFO,
          () ->
              "mithril: "
                  + entityDescription
                  + " rejected by the aggregator (HTTP "
                  + e.statusCode()
                  + ") — treating the message as closed, not retrying");
      return TickOutcome.ALREADY_SIGNED;
    }
    markSubmitted.run();
    LOG.log(
        Level.INFO,
        () ->
            "mithril: submitted single signature for " + entityDescription + " (" + outcome + ")");
    return TickOutcome.SIGNED;
  }

  /**
   * Combine the two per-entity outcomes into the tick's summary: the one that did the most
   * significant work. The ranking (high → low; round-2 architect decision, plan §8 item 8 — {@link
   * #rank}'s exhaustive {@code switch} is the compiler-checked source of truth, this list must
   * match it) is {@code SIGNED}(6) &gt; {@code LOTTERY_LOST}(5) &gt; {@code NOT_ELIGIBLE}/{@code
   * SHADOW_ONLY}(4, tied — a shadow comparison computed and compared the message, real work above
   * an unavailable/disabled entity, but never attempted a lottery) &gt; {@code
   * CARDANO_DATABASE_UNAVAILABLE}/{@code CARDANO_STAKE_DISTRIBUTION_UNAVAILABLE}/{@code
   * CARDANO_TRANSACTIONS_UNAVAILABLE}(3, tied) &gt; {@code ALREADY_SIGNED}(2) &gt; {@code
   * NO_OPEN_MESSAGE}(1) &gt; everything else (0: {@code INIT}, {@code REGISTERED}, {@code
   * ENTITY_NOT_ADVERTISED}, {@code REGISTRATION_BLOCKED}, {@code ERROR}, and the three {@code
   * *_DISABLED} values — deliberate non-participation ranks with the pre-signing/not-advertised
   * states, not with an unavailable-but-attempted entity). So e.g. an MSD {@code SIGNED} with a
   * CardanoDatabase {@code CARDANO_DATABASE_UNAVAILABLE} reports {@code SIGNED} for the cycle, and
   * {@code moreSignificant(SHADOW_ONLY, CARDANO_TRANSACTIONS_UNAVAILABLE)} reports {@code
   * SHADOW_ONLY} (4 &gt; 3).
   */
  // Package-private (not private): visible for tests (TickOutcomeRankTest) — no behaviour change.
  static TickOutcome moreSignificant(TickOutcome a, TickOutcome b) {
    return rank(a) >= rank(b) ? a : b;
  }

  // Package-private (not private): visible for tests (TickOutcomeRankTest) — no behaviour change.
  // An EXHAUSTIVE enum switch expression (no `default`, round-2 architect decision, plan §8 item
  // 8): every one of the 17 TickOutcome values is ranked explicitly, so the compiler — not a
  // silent fallthrough — refuses to build this file the next time a TickOutcome value is added
  // without also giving it a rank here.
  static int rank(TickOutcome o) {
    return switch (o) {
      case SIGNED -> 6;
      case LOTTERY_LOST -> 5;
      case NOT_ELIGIBLE, SHADOW_ONLY -> 4;
      case CARDANO_DATABASE_UNAVAILABLE,
          CARDANO_STAKE_DISTRIBUTION_UNAVAILABLE,
          CARDANO_TRANSACTIONS_UNAVAILABLE ->
          3;
      case ALREADY_SIGNED -> 2;
      case NO_OPEN_MESSAGE -> 1;
      case INIT,
          REGISTERED,
          ENTITY_NOT_ADVERTISED,
          REGISTRATION_BLOCKED,
          ERROR,
          CARDANO_STAKE_DISTRIBUTION_DISABLED,
          CARDANO_TRANSACTIONS_DISABLED,
          CARDANO_DATABASE_DISABLED ->
          0;
    };
  }
}
