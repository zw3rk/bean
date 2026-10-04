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
import com.zw3rk.bean.node.HeaderMonitor;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.System.Logger.Level;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * The live {@link MithrilSignerLoop.SignerContext} — the S4 residual the offline gate deferred
 * ({@code lode/plan/bean-native-mithril.md} §6.4 item 1). It feeds the loop the four inputs that
 * only a <b>running node</b> can supply, each sourced from state bean already maintains for its own
 * consensus/forge duties (no cardano-node socket, no external oracle):
 *
 * <ul>
 *   <li><b>{@link #currentKesPeriod()}</b> — {@code currentSlot / slotsPerKESPeriod}, the same
 *       derivation the forge uses (the KES evolution the opcert must cover). Slot is the node's own
 *       clock/tip via the injected supplier.
 *   <li><b>{@link #cardanoDatabaseMerkleRoot(MithrilBeacon)}</b> — the S2 {@link
 *       MithrilImmutableDigester} folds bean's <em>settled</em> {@link ImmutableDb} over {@code [0,
 *       immutable_file_number]} into the {@code CardanoDatabaseMerkleRoot}. Byte-exact with the
 *       verify side that already live-reproduced a real preview root.
 *   <li><b>{@link #registeredSignerSet(long)}</b> — the AVK's parties: the aggregator's {@code
 *       /epoch-settings} registered signers (party_id, vk) joined with bean's own σ ({@link
 *       BeanMithrilChainObserver#stakeDistribution}) by pool id. Same σ the Praos leader election
 *       consumes — never a second stake pipeline. (Exact value-for-value agreement with the
 *       aggregator's stakes is OQ-8, the documented live cross-check.)
 *   <li><b>{@link #openCardanoDatabaseMessage(long)} / {@link
 *       #openMithrilStakeDistributionMessage(long)}</b> — the epoch's seed parts ({@code
 *       next_aggregate_verification_key}, {@code next_protocol_parameters}) read verbatim from the
 *       aggregator's newest certificate for the epoch, so bean signs the identical {@code
 *       ProtocolMessage} every other signer does (no recomputation drift). Both entities share the
 *       seed-parts source; MithrilStakeDistribution's message is the seed parts <b>alone</b> (no
 *       immutable digest), which is why a snapshot-bootstrapped node can sign it.
 * </ul>
 *
 * <h2>σ-equivalence startup gate (OQ-8)</h2>
 *
 * {@link #registrationRejectionReason(long)} is the fail-closed gate the loop consults
 * <b>before</b> every registration: it logs bean's per-pool σ for the signing epoch and <b>refuses
 * to register</b> (loudly) if bean's stake distribution does not credit this pool with positive
 * stake — so a wrong-σ node never submits a registration the aggregator would reject or, worse, a
 * key whose AVK {@code total_stake} diverges from the rest of the signer set. The full
 * value-for-value cross-check against {@code cardano-cli query stake-distribution} is documented in
 * the plan §6.5.
 *
 * <h2>Signable beacon (OQ-6)</h2>
 *
 * {@link #signableBeacon(MithrilBeacon)} maps bean's <em>observed</em> beacon (the chunk containing
 * the settled tip — still open, so not yet digestible) to the last <b>fully-sealed</b> chunk, which
 * bean's digester can reproduce byte-for-byte. Whether the aggregator's open message wants exactly
 * that sealed beacon (aggregator-advertised vs signer-observed) is the live residual pinned on
 * release-preprod.
 *
 * <p>All methods are read-only and fail-safe by construction: a network/observer error surfaces as
 * an unchecked exception the loop catches and retries (never fatal to forging).
 */
final class LiveSignerContext implements MithrilSignerLoop.SignerContext {

  private static final System.Logger LOG = System.getLogger(LiveSignerContext.class.getName());

  /** The epoch whose protocol-configuration 404 fallback was already logged (once per epoch). */
  private volatile long warnedFallbackEpoch = Long.MIN_VALUE;

  private final BeanMithrilChainObserver observer;
  private final SignerAggregatorClient aggregator;
  private final ImmutableDb immutableDb;
  private final ImmutableChunkInfo chunkInfo;
  private final LongSupplier currentSlot;
  private final String signingPoolIdHex;
  private final SeedPartsProvider seedPartsProvider;

  /**
   * @param observer bean's σ + epoch + beacon source (S3).
   * @param aggregator the signer-facing aggregator API (epoch-settings + certificate seed parts).
   * @param immutableDb bean's settled-block store (S2 digest source).
   * @param chunkInfo the ImmutableDB chunk geometry for this network.
   * @param currentSlot the node's current slot (wall-clock / tip) — drives the KES period.
   * @param signingPoolIdHex {@code hex(Blake2b-224(coldVerificationKey))}, the σ-gate join key (the
   *     authoritative pool id derived from the opcert's cold key — never spoofable).
   */
  LiveSignerContext(
      BeanMithrilChainObserver observer,
      SignerAggregatorClient aggregator,
      ImmutableDb immutableDb,
      ImmutableChunkInfo chunkInfo,
      LongSupplier currentSlot,
      String signingPoolIdHex) {
    this.observer = observer;
    this.aggregator = aggregator;
    this.immutableDb = immutableDb;
    this.chunkInfo = chunkInfo;
    this.currentSlot = currentSlot;
    this.signingPoolIdHex = signingPoolIdHex;
    this.seedPartsProvider = new SeedPartsProvider(aggregator);
  }

  @Override
  public long currentKesPeriod() {
    long slot = currentSlot.getAsLong();
    if (slot < 0) {
      throw new IllegalStateException("no current slot known — cannot derive the KES period");
    }
    return slot / HeaderMonitor.SLOTS_PER_KES_PERIOD;
  }

  @Override
  public String cardanoDatabaseMerkleRoot(MithrilBeacon beacon) {
    // The signed root is the MMR fold over per-immutable-file SHA-256 digests of chunks
    // [0, immutable_file_number], reconstructed byte-exactly from bean's settled store (S2). Throws
    // (⇒ fail-safe ERROR, retried) if the store cannot cover the range — e.g. a
    // snapshot-bootstrapped
    // store that does not hold genesis: CardanoDatabase signing needs a from-genesis store (M8).
    return new MithrilImmutableDigester(chunkInfo)
        .digest(immutableDb, 0, beacon.immutableFileNumber())
        .rootHex();
  }

  @Override
  public MithrilBeacon signableBeacon(MithrilBeacon observed) {
    // The observed beacon names the chunk containing the settled tip — still being written, so not
    // digestible. Sign the last fully-sealed chunk below it (every earlier chunk is complete).
    long sealed = Math.max(0, observed.immutableFileNumber() - 1);
    return new MithrilBeacon(observed.network(), observed.epoch(), sealed);
  }

  /**
   * Builds the epoch's AVK parties by joining {@code /epoch-settings.current_signers} (the vkeys)
   * with the STAKES a closed registration round actually recorded (never bean's own locally
   * observed σ, which can differ from the aggregator's recorded stakes at the ppm level — B2,
   * {@code lode/plan/bean-native-mithril.md} §6.6, proven live: the epoch-652 certificate's own AVK
   * — {@code nr_leaves 237}, {@code total_stake 4201704774311371} — is byte-for-byte {@code
   * /signers/registered/650}'s party set + stakes, not bean's σ). The round retrieved is {@link
   * MithrilSignerLoop#registeredDuring registeredDuring(epoch)} — the aggregator epoch the round
   * was recorded DURING, which is one BELOW the keystore label of bean's own key for this same
   * epoch ({@link MithrilSignerLoop#signingKeyLabel signingKeyLabel(epoch)}). Those two must never
   * be fused; {@link MithrilSignerLoop#SIGNER_SIGNING_OFFSET}'s javadoc has the byte-exact proof
   * that this is the round {@code current_signers} itself reflects.
   *
   * <p>{@code registeredSigners} is asserted to actually {@code signingAt() == epoch}: a mismatch
   * (an aggregator time-point drift, or a wrong round retrieved) must never silently sign the wrong
   * epoch's AVK. A current signer with no entry in that round is likewise never defaulted to a
   * silent stake of {@code 0} — either would build an AVK that diverges from every other signer's,
   * so both are a loud {@link IllegalStateException}, retried next tick.
   */
  @Override
  public List<MithrilAvk.Party> registeredSignerSet(long epoch) {
    SignerAggregatorClient.EpochSettings settings = epochSettings();
    long registeredDuring = MithrilSignerLoop.registeredDuring(epoch);
    SignerAggregatorClient.RegistrationRound round = registeredRound(registeredDuring);
    if (round.signingAt() != epoch) {
      throw new IllegalStateException(
          "mithril: recorded round "
              + registeredDuring
              + " signs at epoch "
              + round.signingAt()
              + ", not the requested signing epoch "
              + epoch
              + " — refusing to build a divergent AVK");
    }
    Map<String, Long> stakeByParty = new HashMap<>();
    for (SignerAggregatorClient.Registration r : round.registrations()) {
      stakeByParty.put(r.partyId(), r.stake());
    }
    List<MithrilAvk.Party> parties = new ArrayList<>();
    for (SignerAggregatorClient.SignerEntry entry : settings.currentSigners()) {
      byte[] vk96 = MithrilSignerWire.verificationKeyFromHex(entry.verificationKeyHex())[0];
      Long stake = stakeByParty.get(entry.partyId());
      if (stake == null) {
        throw new IllegalStateException(
            "mithril: current signer "
                + entry.partyId()
                + " is missing from the recorded round "
                + registeredDuring
                + " — refusing to build a divergent AVK");
      }
      parties.add(new MithrilAvk.Party(vk96, stake));
    }
    return parties;
  }

  private SignerAggregatorClient.RegistrationRound registeredRound(long epoch) {
    try {
      return aggregator.registeredSigners(epoch);
    } catch (IOException e) {
      throw new UncheckedIOException("mithril: fetching the recorded round for epoch " + epoch, e);
    }
  }

  @Override
  public Optional<MithrilSignerLoop.SeedParts> openCardanoDatabaseMessage(long epoch) {
    return openSeedParts(epoch);
  }

  @Override
  public Optional<MithrilSignerLoop.SeedParts> openMithrilStakeDistributionMessage(long epoch) {
    // MithrilStakeDistribution's message is only the seed parts (empty entity part upstream), so
    // the
    // same certificate seed parts are all a signer needs — and, crucially, no immutable digest, so
    // a
    // snapshot-bootstrapped store signs this entity while CardanoDatabase fail-safes. Source is
    // identical to openCardanoDatabaseMessage; both certify the epoch's next-AVK link.
    return openSeedParts(epoch);
  }

  /**
   * The epoch's seed parts. <b>Primary source</b>: read verbatim from the aggregator's newest
   * certificate for {@code epoch} — the one source guaranteed to carry the exact {@code
   * next_aggregate_verification_key} + {@code next_protocol_parameters} every signer's message must
   * include (recomputing them risks a mismatch that signs the wrong {@link ProtocolMessage}).
   *
   * <p><b>Fallback</b> (B3, {@code lode/plan/bean-native-mithril.md} §6.6): when no certificate for
   * {@code epoch} exists yet — the epoch's first certificate is not sealed until roughly two
   * minutes after the epoch opens, a window the aggregator-round tick interval almost always misses
   * — {@link #computeSeedParts} builds the same two parts locally, byte-exact against a real
   * certificate (see {@link MithrilSeedParts}). Never recomputed once a certificate exists (the
   * primary source stays authoritative), and never cached across epochs (each tick re-derives it,
   * cheaply, from state already fetched this cycle).
   */
  private Optional<MithrilSignerLoop.SeedParts> openSeedParts(long epoch) {
    Optional<ProtocolMessage> message;
    try {
      message = aggregator.latestCertificateMessage(epoch);
    } catch (IOException e) {
      throw new UncheckedIOException("mithril: fetching the epoch's certificate seed parts", e);
    }
    if (message.isPresent()) {
      ProtocolMessage m = message.get();
      Optional<String> nextAvk = m.part(ProtocolMessage.PartKey.NEXT_AGGREGATE_VERIFICATION_KEY);
      Optional<String> nextParams = m.part(ProtocolMessage.PartKey.NEXT_PROTOCOL_PARAMETERS);
      if (nextAvk.isPresent() && nextParams.isPresent()) {
        return Optional.of(new MithrilSignerLoop.SeedParts(nextAvk.get(), nextParams.get()));
      }
    }
    return computeSeedParts(epoch);
  }

  /**
   * Computes {@code epoch}'s seed parts locally from {@code /epoch-settings.next_signers} joined
   * with the stakes the round that will sign {@code epoch + 1} recorded ({@link
   * MithrilSignerLoop#registeredDuring registeredDuring(epoch + 1)} {@code = epoch - 1}) and {@code
   * (k, m, phi_f)} from {@code /epoch-settings.signer_registration_protocol}. Any join gap (a
   * {@code next_signers} party absent from that round, or the round not actually signing {@code
   * epoch + 1}) fails safe to {@link Optional#empty()} — this cycle simply has nothing to sign,
   * retried next tick — rather than risk a mismatched {@link ProtocolMessage}.
   */
  private Optional<MithrilSignerLoop.SeedParts> computeSeedParts(long epoch) {
    SignerAggregatorClient.EpochSettings settings = epochSettings();
    long nextRoundEpoch = MithrilSignerLoop.registeredDuring(epoch + 1);
    SignerAggregatorClient.RegistrationRound round;
    try {
      round = aggregator.registeredSigners(nextRoundEpoch);
    } catch (IOException notYetRecorded) {
      return Optional.empty();
    }
    if (round.signingAt() != epoch + 1) {
      return Optional.empty();
    }
    Map<String, Long> stakeByParty = new HashMap<>();
    for (SignerAggregatorClient.Registration r : round.registrations()) {
      stakeByParty.put(r.partyId(), r.stake());
    }
    List<MithrilAvk.Party> parties = new ArrayList<>();
    for (SignerAggregatorClient.SignerEntry entry : settings.nextSigners()) {
      byte[] vk96 = MithrilSignerWire.verificationKeyFromHex(entry.verificationKeyHex())[0];
      Long stake = stakeByParty.get(entry.partyId());
      if (stake == null) {
        return Optional.empty(); // join gap — fail-safe skip, never a silent stake 0
      }
      parties.add(new MithrilAvk.Party(vk96, stake));
    }
    if (parties.isEmpty()) {
      return Optional.empty();
    }
    String nextAvkHex = MithrilSeedParts.nextAggregateVerificationKeyHex(parties);
    String nextParamsHex = nextProtocolParametersHex(epoch, settings);
    LOG.log(
        Level.INFO,
        () ->
            "mithril: computed epoch "
                + epoch
                + "'s seed parts locally (no certificate sealed yet)");
    return Optional.of(new MithrilSignerLoop.SeedParts(nextAvkHex, nextParamsHex));
  }

  /**
   * The local {@code next_protocol_parameters} seed part: {@link SeedPartsProvider} is the one
   * source (plan §3 M2, §9 — {@code protocol-configuration(epoch)}, one epoch past the lottery
   * index), the legacy {@code /epoch-settings} value only when the aggregator has none. They are
   * equal on mainnet; they differ only when a parameter change is scheduled, when the legacy source
   * is the wrong one.
   */
  private String nextProtocolParametersHex(
      long epoch, SignerAggregatorClient.EpochSettings settings) {
    try {
      Optional<String> fromConfiguration = seedPartsProvider.nextProtocolParametersHex(epoch);
      if (fromConfiguration.isPresent()) {
        return fromConfiguration.get();
      }
      if (warnedFallbackEpoch != epoch) {
        warnedFallbackEpoch = epoch;
        LOG.log(
            Level.WARNING,
            () ->
                "mithril: no protocol-configuration("
                    + epoch
                    + ") (404) — seed part from /epoch-settings");
      }
    } catch (RuntimeException unavailable) {
      LOG.log(
          Level.WARNING,
          () ->
              "mithril: protocol-configuration("
                  + epoch
                  + ") unavailable ("
                  + unavailable
                  + ") — seed part from /epoch-settings");
    }
    SignerAggregatorClient.ProtocolParams params = settings.params();
    return MithrilSeedParts.protocolParametersHashHex(params.k(), params.m(), params.phiF());
  }

  @Override
  public Optional<String> registrationRejectionReason(long epoch) {
    Map<String, Long> sigma;
    try {
      sigma = observer.stakeDistribution(epoch);
    } catch (RuntimeException notReady) {
      // The σ snapshot for the signing epoch is not available yet (pre-genesis / rolled back / too
      // far ahead) — refuse for now, retry next cycle once the ledger folds it into view.
      return Optional.of(
          "σ for epoch " + epoch + " is not available yet: " + notReady.getMessage());
    }
    long ownStake = sigma.getOrDefault(signingPoolIdHex, 0L);
    long totalStake = sigma.values().stream().mapToLong(Long::longValue).sum();
    // Deliverable: log bean's per-pool σ for the signing epoch (the value the aggregator will
    // check).
    LOG.log(
        Level.INFO,
        () ->
            "mithril: σ gate for epoch "
                + epoch
                + " — pool "
                + signingPoolIdHex
                + " stake="
                + ownStake
                + " of total="
                + totalStake
                + " across "
                + sigma.size()
                + " pools");
    if (ownStake <= 0) {
      return Optional.of(
          "pool "
              + signingPoolIdHex
              + " has no stake in bean's σ for epoch "
              + epoch
              + " (the aggregator would reject the registration; the node may still be catching up"
              + " — cross-check against `cardano-cli query stake-distribution`)");
    }
    return Optional.empty();
  }

  private SignerAggregatorClient.EpochSettings epochSettings() {
    try {
      return aggregator.epochSettings();
    } catch (IOException e) {
      throw new UncheckedIOException("mithril: fetching /epoch-settings for the signer set", e);
    }
  }
}
