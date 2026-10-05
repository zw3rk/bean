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

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.diagnostics.mithril.MithrilCertificate;
import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.era.Era;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongPredicate;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Shared fixtures for the S2b entity tests: a real {@link MithrilSignerKeyCustody} that always wins
 * the lottery (sole party, full stake), a scripted fake aggregator, controllable builders and
 * clocks, and a {@link MithrilEntityRuntime.Wiring} factory. Real ledger and policy files live
 * under the caller's temp directory so restart behaviour is the production one.
 */
final class EntityRuntimeHarness {

  static final long EPOCH = 700;
  static final SignerAggregatorClient.ProtocolParams PARAMS =
      new SignerAggregatorClient.ProtocolParams(5, 256, 0.9);

  final MithrilSignerKeyCustody custody;
  final byte[] ownVk;
  final FakeAggregator aggregator = new FakeAggregator();
  final MutableClock policyClock = new MutableClock();
  final long[] nanos = {0};
  MithrilMetrics metrics = new MithrilMetrics(false);

  /** Calls of the context's registeredSignerSet (the runtime memoises it per epoch). */
  int signerSetCalls;

  final Map<SignedEntityKind, EntityMessageBuilder> builders =
      new EnumMap<>(SignedEntityKind.class);
  boolean csdGuardOpen = true;
  Path dir;

  EntityRuntimeHarness(Path dir) {
    this.dir = dir;
    byte[] kesSeed = new byte[32];
    Arrays.fill(kesSeed, (byte) 7);
    byte[] hotKesVkey = Sum6Kes.verificationKey(Sum6Kes.genKey(kesSeed));
    byte[] coldSk = new byte[32];
    Arrays.fill(coldSk, (byte) 9);
    OperationalCert opcert = OperationalCert.issue(coldSk, hotKesVkey, 2L, 0L);
    custody =
        new MithrilSignerKeyCustody(
            Sum6Kes.serialize(Sum6Kes.genKey(kesSeed)),
            opcert,
            Ed25519.derivePublicKey(coldSk),
            "pool1beanentityharness00000000000000000000000000000000",
            epoch -> {
              byte[] ikm = new byte[32];
              for (int i = 0; i < 32; i++) {
                ikm[i] = (byte) (epoch * 31 + i * 7 + 3);
              }
              return ikm;
            });
    ownVk = custody.verificationKey(MithrilSignerLoop.signingKeyLabel(EPOCH));
  }

  // ---------------------------------------------------------------------------------- fakes

  /** An observer fixed at {@link #EPOCH}. */
  static final class FixedObserver implements MithrilChainObserver {
    @Override
    public long currentEpoch() {
      return EPOCH;
    }

    @Override
    public MithrilBeacon beacon() {
      return new MithrilBeacon("mainnet", EPOCH, 100);
    }

    @Override
    public Era currentEra() {
      return Era.CONWAY;
    }

    @Override
    public Optional<Tip> tip() {
      return Optional.empty();
    }

    @Override
    public Map<String, Long> stakeDistribution(long epoch) {
      return Map.of();
    }
  }

  /** The loop-side context: the sole signer set and fixed seed parts. */
  MithrilSignerLoop.SignerContext context() {
    return new MithrilSignerLoop.SignerContext() {
      @Override
      public long currentKesPeriod() {
        return 5;
      }

      @Override
      public String cardanoDatabaseMerkleRoot(MithrilBeacon beacon) {
        throw new UnsupportedOperationException();
      }

      @Override
      public List<MithrilAvk.Party> registeredSignerSet(long epoch) {
        signerSetCalls++;
        if (aggregator.settingsEpoch != epoch) {
          // Like LiveSignerContext: current_signers is the aggregator's LIVE set, so a lagging
          // aggregator lists the previous epoch's signer (bean mints a fresh key per epoch).
          byte[] previous = custody.verificationKey(MithrilSignerLoop.signingKeyLabel(epoch - 1));
          return List.of(new MithrilAvk.Party(previous, 1000L));
        }
        return List.of(new MithrilAvk.Party(ownVk, 1000L));
      }

      @Override
      public Optional<MithrilSignerLoop.SeedParts> openCardanoDatabaseMessage(long epoch) {
        return Optional.of(new MithrilSignerLoop.SeedParts(SEED_AVK_HEX, SEED_PARAMS_JSON));
      }

      @Override
      public Optional<MithrilSignerLoop.SeedParts> openMithrilStakeDistributionMessage(long e) {
        return openCardanoDatabaseMessage(e);
      }
    };
  }

  /** Scripted aggregator: POST statuses, sealed artifacts/certificates, allowed entity types. */
  static final class FakeAggregator implements SignerAggregatorClient {
    final Deque<Integer> postStatuses = new ArrayDeque<>();
    final List<String> posts = new ArrayList<>();
    final Map<SignedEntityKind, List<ArtifactEntry>> artifacts =
        new EnumMap<>(SignedEntityKind.class);
    final Map<String, CertificateEntry> certificates = new HashMap<>();
    List<String> allowed =
        List.of(
            "MithrilStakeDistribution",
            "CardanoStakeDistribution",
            "CardanoDatabase",
            "CardanoTransactions");

    /** Per-epoch protocol-configuration allowed types; an absent epoch answers {@link #allowed}. */
    final Map<Long, List<String>> allowedByEpoch = new HashMap<>();

    /** The certificate hashes fetched, in order. */
    final List<String> certificatesAsked = new ArrayList<>();

    /** The epochs protocolConfiguration was asked for, in order. */
    final List<Long> configurationEpochsAsked = new ArrayList<>();

    /** The epoch /epoch-settings advertises (the aggregator's epoch_of_current_data). */
    long settingsEpoch = EPOCH;

    boolean configurationKnown = true;
    ProtocolParams settingsParams = PARAMS;
    int calls;

    @Override
    public EpochSettings epochSettings() {
      calls++;
      return new EpochSettings(settingsEpoch, settingsParams, List.of(), List.of());
    }

    @Override
    public AggregatorFeatures features() {
      calls++;
      return new AggregatorFeatures("0.1.71", allowed, "Concatenation");
    }

    @Override
    public void registerSigner(String jsonBody) {
      calls++;
    }

    @Override
    public SignatureOutcome registerSignatures(String jsonBody) throws IOException {
      calls++;
      posts.add(jsonBody);
      int status = postStatuses.isEmpty() ? 201 : postStatuses.poll();
      return switch (status) {
        case 201 -> SignatureOutcome.ACCEPTED;
        case 202 -> SignatureOutcome.QUEUED;
        default -> throw new AggregatorHttpException("HTTP " + status, status);
      };
    }

    @Override
    public RegistrationRound registeredSigners(long epoch) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Optional<ProtocolConfiguration> protocolConfiguration(long epoch) {
      calls++;
      configurationEpochsAsked.add(epoch);
      if (!configurationKnown) {
        return Optional.empty();
      }
      return Optional.of(
          new ProtocolConfiguration(
              PARAMS,
              Optional.of(new ProtocolConfiguration.SigningConfig(100, 30)),
              Optional.empty(),
              allowedByEpoch.getOrDefault(epoch, allowed)));
    }

    @Override
    public List<ArtifactEntry> artifacts(SignedEntityKind kind) {
      calls++;
      return artifacts.getOrDefault(kind, List.of());
    }

    @Override
    public Optional<CertificateEntry> certificate(String hash) {
      calls++;
      certificatesAsked.add(hash);
      return Optional.ofNullable(certificates.get(hash));
    }
  }

  /** A builder whose beacon and parts the test controls. */
  static final class FakeBuilder implements EntityMessageBuilder {
    final SignedEntityKind kind;
    Supplier<Optional<Beacon>> beacon;
    java.util.function.Function<Beacon, Map<ProtocolMessage.PartKey, String>> partsFor;
    RuntimeException throwFromBeacon;

    FakeBuilder(
        SignedEntityKind kind,
        Beacon beacon,
        java.util.function.Function<Beacon, Map<ProtocolMessage.PartKey, String>> partsFor) {
      this.kind = kind;
      this.beacon = () -> Optional.of(beacon);
      this.partsFor = partsFor;
    }

    @Override
    public SignedEntityKind kind() {
      return kind;
    }

    @Override
    public Optional<Beacon> beaconFor(TimePoint tp) {
      if (throwFromBeacon != null) {
        throw throwFromBeacon;
      }
      return beacon.get();
    }

    @Override
    public ProtocolMessage entityParts(Beacon b) {
      return new ProtocolMessage(new EnumMap<>(partsFor.apply(b)));
    }
  }

  /** A clock the test advances; {@link EntityPolicy} reads it for its backoff windows. */
  static final class MutableClock extends Clock {
    Instant now = Instant.parse("2026-10-05T00:00:00Z");

    void advanceSeconds(long s) {
      now = now.plusSeconds(s);
    }

    @Override
    public java.time.ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  // ---------------------------------------------------------------------------------- builders

  static Map<ProtocolMessage.PartKey, String> ctxParts(long blockNumber) {
    Map<ProtocolMessage.PartKey, String> p = new EnumMap<>(ProtocolMessage.PartKey.class);
    p.put(ProtocolMessage.PartKey.CARDANO_TRANSACTIONS_MERKLE_ROOT, "ab".repeat(32));
    p.put(ProtocolMessage.PartKey.LATEST_BLOCK_NUMBER, Long.toString(blockNumber));
    return p;
  }

  static Map<ProtocolMessage.PartKey, String> csdParts(long epoch) {
    Map<ProtocolMessage.PartKey, String> p = new EnumMap<>(ProtocolMessage.PartKey.class);
    p.put(ProtocolMessage.PartKey.CARDANO_STAKE_DISTRIBUTION_EPOCH, Long.toString(epoch));
    p.put(ProtocolMessage.PartKey.CARDANO_STAKE_DISTRIBUTION_MERKLE_ROOT, "cd".repeat(32));
    return p;
  }

  FakeBuilder ctx(long blockNumber) {
    FakeBuilder b =
        new FakeBuilder(
            SignedEntityKind.CARDANO_TRANSACTIONS,
            new Beacon.CardanoTransactions(EPOCH, blockNumber),
            beacon -> ctxParts(((Beacon.CardanoTransactions) beacon).blockNumber()));
    builders.put(SignedEntityKind.CARDANO_TRANSACTIONS, b);
    return b;
  }

  FakeBuilder csd() {
    FakeBuilder b =
        new FakeBuilder(
            SignedEntityKind.CARDANO_STAKE_DISTRIBUTION,
            new Beacon.CardanoStakeDistribution(EPOCH - 1),
            beacon -> csdParts(((Beacon.CardanoStakeDistribution) beacon).epoch()));
    builders.put(SignedEntityKind.CARDANO_STAKE_DISTRIBUTION, b);
    return b;
  }

  /** A sealed CTx artifact whose certificate message is exactly the builder's parts plus seeds. */
  void sealedCtx(long blockNumber, String hash) {
    sealedCtx(blockNumber, hash, "ab".repeat(32));
  }

  /** As above with the sealed certificate carrying {@code merkleRoot} (a differing one = wrong). */
  void sealedCtx(long blockNumber, String hash, String merkleRoot) {
    sealedCtx(blockNumber, hash, merkleRoot, SEED_PARAMS_JSON);
  }

  static final String SEED_AVK_HEX = "0102030405060708090a0b0c0d0e0f10";
  static final String SEED_PARAMS_JSON = "{\"k\":5,\"m\":256,\"phi_f\":0.9}";

  /** As above with the sealed certificate carrying {@code nextProtocolParameters} (seed part). */
  void sealedCtx(long blockNumber, String hash, String merkleRoot, String nextProtocolParameters) {
    Beacon beacon = new Beacon.CardanoTransactions(EPOCH, blockNumber);
    EnumMap<ProtocolMessage.PartKey, String> parts = new EnumMap<>(ProtocolMessage.PartKey.class);
    parts.putAll(ctxParts(blockNumber));
    parts.put(ProtocolMessage.PartKey.CARDANO_TRANSACTIONS_MERKLE_ROOT, merkleRoot);
    parts.put(ProtocolMessage.PartKey.NEXT_AGGREGATE_VERIFICATION_KEY, SEED_AVK_HEX);
    parts.put(ProtocolMessage.PartKey.NEXT_PROTOCOL_PARAMETERS, nextProtocolParameters);
    parts.put(ProtocolMessage.PartKey.CURRENT_EPOCH, Long.toString(EPOCH));
    ProtocolMessage pm = new ProtocolMessage(parts);
    MithrilCertificate cert =
        new MithrilCertificate(
            hash,
            "prev",
            EPOCH,
            pm,
            pm.computeHash(),
            "avk",
            "sig",
            "",
            new MithrilCertificate.Parameters(5, 256, 0.9),
            null);
    aggregator.certificates.put(
        hash, new SignerAggregatorClient.CertificateEntry(cert, Optional.of(beacon)));
    aggregator
        .artifacts
        .computeIfAbsent(SignedEntityKind.CARDANO_TRANSACTIONS, k -> new ArrayList<>())
        .add(0, new SignerAggregatorClient.ArtifactEntry(beacon, hash));
  }

  // ---------------------------------------------------------------------------------- runtime

  /** Everything the runtime was built over, so a test can restart on the same directory. */
  record Parts(BeaconLedger ledger, EntityPolicy policy, MithrilEntityRuntime runtime) {}

  Parts runtime(MithrilEntityFlags flags) {
    BeaconLedger ledger = new FileBeaconLedger(dir.resolve("ledger"));
    // One schedule for every kind (the CTx 5 s step) with the production persistence directory.
    EntityPolicy policy =
        new EntityPolicy(ledger, policyClock, attempt -> 5, 3, dir.resolve("policy"));
    return new Parts(ledger, policy, runtime(flags, ledger, policy, true));
  }

  MithrilEntityRuntime runtime(
      MithrilEntityFlags flags, BeaconLedger ledger, EntityPolicy policy, boolean inline) {
    LongPredicate guard = epoch -> csdGuardOpen;
    LongSupplier tip = () -> 14_022_700L;
    return new MithrilEntityRuntime(
        new MithrilEntityRuntime.Wiring(
            flags,
            builders,
            ledger,
            policy,
            metrics,
            new FixedObserver(),
            aggregator,
            custody,
            context(),
            new LotteryParamsSource(new SeedPartsProvider(aggregator)),
            recordingEpoch -> true,
            tip,
            guard,
            true,
            null,
            null,
            null,
            null,
            inline,
            () -> nanos[0],
            dir.resolve("held"),
            () -> policyClock.now.toEpochMilli()));
  }
}
