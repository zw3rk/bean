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
 * re-registers on an epoch change, and — when a {@code CardanoDatabase} message is open and this
 * signer is eligible — runs the STM lottery and submits any won single signatures. It aggregates
 * nothing (the aggregator's job) and never destabilises forging: a tick error is logged and retried
 * next cycle ({@link TickOutcome#ERROR}), never fatal (the Rust {@code RuntimeError::is_critical}
 * discipline).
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

  /** The Mithril {@code CardanoDatabase} entity type the loop targets. */
  private static final String CARDANO_DATABASE = "CardanoDatabase";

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
     * is identity (the offline gate signs the observed beacon against a mock root); the live context
     * returns the last <b>fully-sealed</b> chunk below the settled tip, because bean's own {@link
     * MithrilImmutableDigester} can only reproduce a complete chunk's bytes (the open tip chunk is
     * not yet digestible), so the signed {@code immutable_file_number} and the merkle root stay
     * coherent. Which sealed beacon the aggregator's open message actually wants (aggregator-
     * advertised vs signer-observed, OQ-6) is the documented live residual pinned on release-preprod.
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
    /** Registered but the aggregator advertises no CardanoDatabase signing — nothing to do. */
    ENTITY_NOT_ADVERTISED,
    /** The σ-gate refused registration (bean's stake distribution does not credit this pool). */
    REGISTRATION_BLOCKED,
    /** Registered; no CardanoDatabase message is open to sign this cycle. */
    NO_OPEN_MESSAGE,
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
  // the last epoch we registered for; lastSignedImmutableFile dedupes signing a beacon twice.
  private long registeredEpoch = -1;
  private long lastSignedImmutableFile = -1;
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
        if (config.requireEntityAdvertised() && !aggregator.features().signs(CARDANO_DATABASE)) {
          return TickOutcome.ENTITY_NOT_ADVERTISED;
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
        LOG.log(Level.INFO, () -> "mithril: registered signer for epoch " + epoch);
        return TickOutcome.REGISTERED;
      }

      // 2. Sign if a CardanoDatabase message is open and we are eligible.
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

      ProtocolMessage message =
          MithrilSingleSignature.cardanoDatabaseMessage(
              epoch,
              context.cardanoDatabaseMerkleRoot(beacon),
              open.get().nextAggregateVerificationKeyHex(),
              open.get().nextProtocolParametersJson());

      Optional<String> body =
          MithrilSingleSignature.build(
              beacon,
              message,
              signerSet,
              ownVk,
              custody.blsSecretKey(epoch),
              aggregator.epochSettings().params(),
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
    } catch (Exception e) {
      // Fail-safe: a signer error is never fatal to the node — log and retry next cycle.
      LOG.log(Level.WARNING, "mithril: signer tick failed (will retry next cycle)", e);
      return TickOutcome.ERROR;
    }
  }
}
