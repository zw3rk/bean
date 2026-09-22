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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.HeaderMonitor;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression: <b>the signer must sign with the very key it registered</b>.
 *
 * <h2>The defect this pins</h2>
 *
 * {@link MithrilSignerLoop} <em>stores</em> each epoch's BLS key under the epoch it POSTs to the
 * aggregator (the recording epoch, one ahead of the aggregator's advertised epoch) but
 * <em>loaded</em> it for signing under a label two epochs below the signing epoch. Those two are
 * one apart, so the membership check compared the wrong key against the epoch's signer set and the
 * loop answered {@link MithrilSignerLoop.TickOutcome#NOT_ELIGIBLE} on every tick, forever: the live
 * mainnet producer registered at every epoch boundary from 2026-08-30 to 2026-09-22 and never once
 * signed.
 *
 * <p>An earlier revision of the same code had the mirror-image bug (no offset at all: it looked its
 * key up under the signing epoch's own label). Both bugs presented identically. This test exists so
 * a third variant cannot ship.
 *
 * <h2>Why it is shaped like this</h2>
 *
 * The obvious test — "assert the offset constant is N" — is worthless: it pins whatever number the
 * code happens to hold, and the whole defect was that two <em>different</em> numbers were both
 * plausible, three hundred lines apart. So this test states no bean-side offset at all. <b>No bean
 * offset constant, and no literal copied from one, appears anywhere below.</b> Every number here is
 * a rule of <em>Mithril's aggregator</em>, named as such:
 *
 * <ul>
 *   <li>{@link FirstPrinciplesAggregator#REGISTRATION_ROUND_AHEAD_OF_ADVERTISED} (+1) — a signer
 *       POSTing while the aggregator advertises {@code E} must carry {@code E + 1}; the live
 *       aggregator answers anything else with {@code HTTP 500 "unexpected signer registration round
 *       epoch"} (hit for real on 2026-07-20: {@code current_round_epoch: 645, received_epoch:
 *       643}), and the mock does the same.
 *   <li>{@link FirstPrinciplesAggregator#SIGNING_DELAY} (+2) — a round recorded during {@code E}
 *       becomes authoritative at {@code E + 2}; the aggregator states this outright as {@code
 *       registered_at + 2 == signing_at} on {@code /signers/registered/{E}}. Grounded against real
 *       mainnet data by {@link #liveMainnetRoundDataGroundsTheAggregatorsTwoEpochWarmUp()}.
 * </ul>
 *
 * The mock therefore does not know, and cannot encode, what bean calls anything: it simply
 * remembers <b>which party POSTed while it was advertising epoch {@code E}</b> and serves that
 * party back as {@code current_signers} at {@code E + 2}. Whatever labelling scheme bean uses
 * internally, the loop has to come back with the same key bytes it handed over two epochs earlier —
 * that is the invariant, and it survives any renaming or renumbering of bean's own constants.
 *
 * <h2>What is driven</h2>
 *
 * The <b>real</b> {@link MithrilSignerLoop} over the <b>real</b> {@link LiveSignerContext}, the
 * real {@link MithrilSignerKeyCustody} with a durable {@link MithrilSignerKeyStore} and random IKM,
 * and a real {@link BeanMithrilChainObserver} over a real {@link LedgerStateTracker} and {@link
 * ImmutableDb} — so the store side, the load side and the aggregator's round index are all
 * exercised through production code, in the one place they have to agree. Five aggregator epochs
 * (999–1003) are stepped through: one to register, one of legitimate warm-up, then three that must
 * sign. Three signing epochs rather than one rule out a constant-label coincidence.
 *
 * <h2>Which drifts this catches</h2>
 *
 * <ul>
 *   <li><b>Load label too low</b> (the 2026-08-30 defect) — no key was ever minted under it, so the
 *       lookup misses and the loop reports {@code NOT_ELIGIBLE}.
 *   <li><b>Load label = the signing epoch itself</b> (the pre-2026-08-30 defect) — a key
 *       <em>does</em> exist under that label (it was minted for a later round), so this is the
 *       stale-key branch: the loop finds a real key that is simply not the registered one, and is
 *       still not eligible. {@link #assertTheStaleKeyDecoyExists} pins that the decoy is genuinely
 *       present, so this branch is exercised and not accidentally degraded into the "no key at all"
 *       branch.
 *   <li><b>Store label drift</b> — the POST body's epoch stops matching the aggregator's open
 *       round, the mock answers {@code 500} exactly as the live aggregator does, and the very first
 *       tick fails.
 *   <li><b>Round index and key label fused</b> (the actual root cause) — any fusion collapses into
 *       one of the above, or trips {@link LiveSignerContext}'s own {@code signingAt() == epoch}
 *       guard.
 * </ul>
 *
 * <p>Further structural pins that read bean's own epoch helpers belong with those helpers and are
 * added alongside them; this class deliberately stays free of them so the guard above cannot be
 * weakened by the very code it is guarding.
 */
final class Regression_mithril_signs_with_the_key_it_registered {

  @TempDir Path tempDir;

  private static final HexFormat HEX = HexFormat.of();
  private static final long MAINNET = 764_824_073L;

  /** The stake the aggregator's recorded rounds attribute to bean — bean is the sole signer. */
  private static final long STAKE = 700L;

  /**
   * Sole full-stake signer at {@code phi_f = 0.99}: winning at least one of m=8 indices is certain.
   */
  private static final SignerAggregatorClient.ProtocolParams PARAMS =
      new SignerAggregatorClient.ProtocolParams(1, 8, 0.99);

  private static final String NEXT_AVK_HEX = "0102030405060708090a0b0c0d0e0f101112131415161718";
  private static final String NEXT_PARAMS_JSON = "{\"k\":1,\"m\":8,\"phi_f\":0.99}";

  private static final String KEY_PREFIX = "bls-epoch-";
  private static final String KEY_SUFFIX = ".key";

  /**
   * An aggregator modelled from Mithril's own rules rather than from bean's code.
   *
   * <p>It holds exactly one piece of state that matters: {@code vkHexByRegisteredDuring}, "which
   * verification key did a party hand me while I was advertising epoch {@code E}". Everything it
   * serves is derived from that map by the two aggregator-side offsets below. It never sees, and
   * never needs, bean's keystore labels.
   */
  private static final class FirstPrinciplesAggregator implements SignerAggregatorClient {

    /**
     * Mithril's registration rule: while the aggregator advertises {@code E} its open registration
     * round is {@code E + 1}, and a POST carrying any other epoch is rejected with {@code HTTP
     * 500}. This is an <em>aggregator</em> constant — it is what the wire demands of any signer,
     * not what bean chooses to do.
     */
    static final long REGISTRATION_ROUND_AHEAD_OF_ADVERTISED = 1;

    /**
     * Mithril's two-epoch signer warm-up: the round recorded during {@code E} is the one in force
     * at {@code E + 2}, which the aggregator publishes as {@code registered_at + 2 == signing_at}.
     * Also an <em>aggregator</em> constant, grounded against captured mainnet data by {@link
     * Regression_mithril_signs_with_the_key_it_registered#liveMainnetRoundDataGroundsTheAggregatorsTwoEpochWarmUp()}.
     */
    static final long SIGNING_DELAY = 2;

    private final String partyId;

    /** The aggregator's own current epoch, as {@code /epoch-settings.epoch} advertises it. */
    long advertisedEpoch;

    /** registered-during epoch → the {@code verification_key} hex that party POSTed, verbatim. */
    final Map<Long, String> vkHexByRegisteredDuring = new HashMap<>();

    String lastRegisterBody;
    String lastSignatureBody;

    FirstPrinciplesAggregator(String partyId) {
      this.partyId = partyId;
    }

    /** The registration round open while the aggregator advertises {@code advertised}. */
    long openRoundWhileAdvertising(long advertised) {
      return advertised + REGISTRATION_ROUND_AHEAD_OF_ADVERTISED;
    }

    /** The round whose registrations are authoritative at {@code signingEpoch}. */
    long roundThatSignsAt(long signingEpoch) {
      return signingEpoch - SIGNING_DELAY;
    }

    @Override
    public EpochSettings epochSettings() {
      // current_signers is the round in force NOW; next_signers the one in force one epoch on.
      return new EpochSettings(
          advertisedEpoch,
          PARAMS,
          signersOfRound(roundThatSignsAt(advertisedEpoch)),
          signersOfRound(roundThatSignsAt(advertisedEpoch + 1)));
    }

    private List<SignerEntry> signersOfRound(long round) {
      String vkHex = vkHexByRegisteredDuring.get(round);
      // The hex is served back EXACTLY as it was POSTed — it is already hex(vk‖pop), which is what
      // LiveSignerContext parses. A round nobody registered in is simply empty.
      return vkHex == null ? List.of() : List.of(new SignerEntry(partyId, vkHex));
    }

    @Override
    public AggregatorFeatures features() {
      // MithrilStakeDistribution only: its message is the seed parts alone, so no immutable digest
      // and no beacon is ever needed, and the CardanoDatabase path stays out of the way.
      return new AggregatorFeatures("0.1.61", List.of("MithrilStakeDistribution"), "Concatenation");
    }

    @Override
    public void registerSigner(String jsonBody) throws IOException {
      Map<?, ?> body = (Map<?, ?>) DiagnosticsJson.parse(jsonBody);
      long bodyEpoch = ((Long) body.get("epoch")).longValue();
      long openRound = openRoundWhileAdvertising(advertisedEpoch);
      if (bodyEpoch != openRound) {
        // Byte-for-byte the live aggregator's answer (2026-07-20, mainnet).
        throw new AggregatorHttpException(
            "unexpected signer registration round epoch: current_round_epoch: "
                + openRound
                + ", received_epoch: "
                + bodyEpoch,
            500);
      }
      lastRegisterBody = jsonBody;
      // "registered_at" means "recorded DURING this advertised epoch" — that, and only that, is
      // what the aggregator remembers about when a key was handed over.
      vkHexByRegisteredDuring.put(advertisedEpoch, (String) body.get("verification_key"));
    }

    @Override
    public RegistrationRound registeredSigners(long round) throws IOException {
      if (!vkHexByRegisteredDuring.containsKey(round)) {
        throw new IOException("no registration round recorded at epoch " + round); // the live 404
      }
      return new RegistrationRound(
          round, round + SIGNING_DELAY, List.of(new Registration(partyId, STAKE)));
    }

    @Override
    public Optional<ProtocolMessage> latestCertificateMessage(long epoch) {
      // A sealed certificate always exists here, so the loop takes the primary seed-parts path;
      // the locally-computed fallback is covered by its own tests.
      EnumMap<ProtocolMessage.PartKey, String> parts = new EnumMap<>(ProtocolMessage.PartKey.class);
      parts.put(ProtocolMessage.PartKey.NEXT_AGGREGATE_VERIFICATION_KEY, NEXT_AVK_HEX);
      parts.put(ProtocolMessage.PartKey.NEXT_PROTOCOL_PARAMETERS, NEXT_PARAMS_JSON);
      return Optional.of(new ProtocolMessage(parts));
    }

    @Override
    public SignatureOutcome registerSignatures(String jsonBody) {
      lastSignatureBody = jsonBody;
      return SignatureOutcome.ACCEPTED;
    }
  }

  /** A pool's forge material — the same block-production keys the signer reuses. */
  private record Pool(
      byte[] kesSeed, OperationalCert opcert, byte[] coldVk, byte[] poolId, String partyId) {}

  private static Pool pool(int kesSeedByte, int coldSeedByte) {
    byte[] kesSeed = filled(32, kesSeedByte);
    byte[] hotKesVkey = Sum6Kes.verificationKey(Sum6Kes.genKey(kesSeed));
    byte[] coldSk = filled(32, coldSeedByte);
    byte[] coldVk = Ed25519.derivePublicKey(coldSk);
    OperationalCert opcert = OperationalCert.issue(coldSk, hotKesVkey, 3L, 0L);
    byte[] poolId = Blake2b.hash224(coldVk);
    return new Pool(kesSeed, opcert, coldVk, poolId, PoolIdBech32.toBech32(HEX.formatHex(poolId)));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * Move bean's own ledger to {@code epoch}, crediting {@code poolId} with {@link #STAKE}. {@code
   * seedSnapshots} replaces the snapshot object outright, so {@code currentEpoch()} and the σ gate
   * both answer the new epoch on the next read — which is what lets one loop instance be driven
   * across five epochs the way the live node experiences them.
   */
  private static void advanceLedgerTo(LedgerState ledger, byte[] poolId, long epoch) {
    Credential delegator = Credential.keyHash(filled(28, 0x11));
    StakeSnapshot set =
        new StakeSnapshot(
            Map.of(delegator, STAKE),
            Map.of(delegator, poolId),
            Map.of(HEX.formatHex(poolId), filled(32, 0xCC)));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, set, empty, epoch);
  }

  /** The epoch labels the durable keystore currently holds on disk. */
  private static SortedSet<Long> keystoreLabels(Path keysDir) throws IOException {
    try (var files = Files.list(keysDir)) {
      return files
          .map(p -> p.getFileName().toString())
          .filter(n -> n.startsWith(KEY_PREFIX) && n.endsWith(KEY_SUFFIX))
          .map(
              n ->
                  Long.parseLong(
                      n.substring(KEY_PREFIX.length(), n.length() - KEY_SUFFIX.length())))
          .collect(Collectors.toCollection(TreeSet::new));
    }
  }

  @Test
  void signsAtEveryEpochWithTheKeyTheAggregatorRecordedTwoRoundsEarlier() throws IOException {
    Pool pool = pool(0x07, 0x09);
    Path keysDir = tempDir.resolve("keys");
    long kesSlot = 3L * HeaderMonitor.SLOTS_PER_KES_PERIOD; // KES period 3, opcert starts at 0

    try (ImmutableDb db = new ImmutableDb(tempDir.resolve("immutable"))) {
      db.append(0L, 1L, filled(32, 1), filled(90, 2), filled(10, 3));

      LedgerState ledger = new LedgerState();
      LedgerStateTracker tracker = new LedgerStateTracker(ledger);
      MithrilSignerKeyCustody custody =
          MithrilSignerKeyCustody.forForgeKeys(
              Sum6Kes.genKey(pool.kesSeed()),
              pool.opcert(),
              pool.coldVk(),
              pool.partyId(),
              new MithrilSignerKeyStore(keysDir));
      FirstPrinciplesAggregator agg = new FirstPrinciplesAggregator(pool.partyId());
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(tracker, db, MAINNET, () -> Era.CONWAY, Optional::empty);
      LiveSignerContext context =
          new LiveSignerContext(
              observer,
              agg,
              db,
              ImmutableChunkInfo.forNetwork("mainnet"),
              (LongSupplier) () -> kesSlot,
              HEX.formatHex(pool.poolId()));
      MithrilSignerLoop loop =
          new MithrilSignerLoop(
              observer,
              agg,
              custody,
              context,
              new MithrilSignerLoop.Config(Duration.ofSeconds(1), true));

      // ---- Aggregator epoch 999: the first registration ever. -------------------------------
      advanceLedgerTo(ledger, pool.poolId(), 999L);
      agg.advertisedEpoch = 999L;
      assertEquals(
          MithrilSignerLoop.TickOutcome.REGISTERED,
          loop.tick(),
          "epoch 999: the first tick must register with the aggregator's open round");

      // The aggregator ACCEPTED the POST, which means (by its own 500 rule) the body carried the
      // open round — this is the store side pinned by the wire, not by bean's own arithmetic.
      assertNotNull(agg.lastRegisterBody, "the registration was POSTed");
      Map<?, ?> registration = (Map<?, ?>) DiagnosticsJson.parse(agg.lastRegisterBody);
      assertEquals(
          agg.openRoundWhileAdvertising(999L),
          ((Long) registration.get("epoch")).longValue(),
          "the POST must carry the aggregator's open registration round");
      assertTrue(
          agg.vkHexByRegisteredDuring.containsKey(999L),
          "the aggregator records the key as registered DURING the epoch it was advertising");
      assertEquals(
          new TreeSet<>(List.of(agg.openRoundWhileAdvertising(999L))),
          keystoreLabels(keysDir),
          "the key is stored on disk under the very epoch the POST carried");

      // ---- Aggregator epoch 1000: legitimate warm-up, nothing to sign with yet. --------------
      advanceLedgerTo(ledger, pool.poolId(), 1000L);
      agg.advertisedEpoch = 1000L;
      assertEquals(
          MithrilSignerLoop.TickOutcome.REGISTERED,
          loop.tick(),
          "epoch 1000: the round advanced, so the loop re-registers");
      assertEquals(
          MithrilSignerLoop.TickOutcome.NOT_ELIGIBLE,
          loop.tick(),
          "epoch 1000: nobody registered during 998, so current_signers is empty and the two-epoch"
              + " warm-up has legitimately not elapsed");

      // ---- Aggregator epochs 1001-1003: the warm-up HAS elapsed; the loop must sign. ---------
      for (long epoch = 1001L; epoch <= 1003L; epoch++) {
        advanceLedgerTo(ledger, pool.poolId(), epoch);
        agg.advertisedEpoch = epoch;
        long round = agg.roundThatSignsAt(epoch);
        long label = agg.openRoundWhileAdvertising(round);

        assertEquals(
            MithrilSignerLoop.TickOutcome.REGISTERED,
            loop.tick(),
            "epoch " + epoch + ": the round advanced, so the loop re-registers");

        assertTheStaleKeyDecoyExists(custody, epoch);

        assertEquals(
            MithrilSignerLoop.TickOutcome.SIGNED,
            loop.tick(),
            "epoch "
                + epoch
                + ": the loop must sign with the key it POSTed while the aggregator advertised "
                + round
                + " (stored as label "
                + label
                + ")");

        assertTheSignatureIsUnderTheRegisteredKey(agg, epoch);
      }

      // ---- The on-disk labels are the store side, observed directly. -------------------------
      // 1000 was minted while the aggregator advertised 999 and has since been pruned (the custody
      // keeps only a short trailing window); 999 was NEVER minted, because the eligibility lookup
      // is load-only and must not persist a throwaway key for a round bean never registered in.
      assertEquals(
          new TreeSet<>(List.of(1001L, 1002L, 1003L, 1004L)),
          keystoreLabels(keysDir),
          "the keystore holds exactly the labels the five registrations wrote, less what retention"
              + " pruned — and nothing minted by a failed lookup");
    }
  }

  /**
   * The signature the aggregator received must verify under the <b>verification key bean itself
   * POSTed two aggregator epochs earlier</b>, byte-for-byte as the aggregator recorded it. This is
   * the "store meets load" proof, and it is stated entirely in the aggregator's terms: the expected
   * key is read back out of the registration body, never recomputed from a keystore label.
   */
  private static void assertTheSignatureIsUnderTheRegisteredKey(
      FirstPrinciplesAggregator agg, long epoch) {
    long round = agg.roundThatSignsAt(epoch);
    byte[] registeredVk =
        MithrilSignerWire.verificationKeyFromHex(agg.vkHexByRegisteredDuring.get(round))[0];

    // The neighbouring rounds' keys are genuinely different material, so "verifies under the
    // registered key" is a real discrimination and not a coincidence of a reused key.
    for (long other : new long[] {round + 1, round + 2}) {
      String otherHex = agg.vkHexByRegisteredDuring.get(other);
      if (otherHex != null) {
        assertFalse(
            Arrays.equals(registeredVk, MithrilSignerWire.verificationKeyFromHex(otherHex)[0]),
            "epoch "
                + epoch
                + ": the key registered during "
                + round
                + " must differ from the one registered during "
                + other);
      }
    }

    Map<?, ?> sigMsg = (Map<?, ?>) DiagnosticsJson.parse(agg.lastSignatureBody);
    assertEquals(
        epoch,
        ((Long) ((Map<?, ?>) sigMsg.get("entity_type")).get("MithrilStakeDistribution"))
            .longValue(),
        "epoch " + epoch + ": the signature is for this epoch's MithrilStakeDistribution");

    String signedMessage = (String) sigMsg.get("signed_message");
    MithrilAvk.Avk avk = MithrilAvk.build(List.of(new MithrilAvk.Party(registeredVk, STAKE)));
    byte[] msgp = concat(signedMessage.getBytes(StandardCharsets.US_ASCII), avk.root());
    byte[] sigma =
        toBytes(
            ((Map<?, ?>) MithrilSignerWire.parseHexJson((String) sigMsg.get("signature")))
                .get("sigma"));
    assertTrue(
        MithrilBls.verify(sigma, registeredVk, msgp),
        "epoch "
            + epoch
            + ": the single signature must verify under the exact verification key bean POSTed"
            + " while the aggregator advertised "
            + round);
  }

  /**
   * The stale-key branch has to stay reachable. A loop that looked its key up under the signing
   * epoch's own label — the pre-2026-08-30 bug — must find a key that <em>exists</em> (minted for a
   * later round) and is simply not the one in force, so the failure travels through the "found the
   * wrong key" path rather than the "found no key" path. If this stopped holding, the sequence
   * above would silently stop guarding that variant.
   */
  private static void assertTheStaleKeyDecoyExists(MithrilSignerKeyCustody custody, long epoch) {
    assertTrue(
        custody.loadedVerificationKey(epoch).isPresent(),
        "epoch "
            + epoch
            + ": a key labelled with the signing epoch itself must already exist, so the"
            + " no-offset lookup is caught by the wrong-key branch, not by an absent key");
  }

  /**
   * Grounds the mock's {@link FirstPrinciplesAggregator#SIGNING_DELAY} in real mainnet data rather
   * than in bean's beliefs: a round the release-mainnet aggregator actually recorded states its own
   * {@code signing_at} two epochs past its {@code registered_at}. This is the only reason the mock
   * is entitled to serve {@code current_signers} from the round two epochs back.
   */
  @Test
  void liveMainnetRoundDataGroundsTheAggregatorsTwoEpochWarmUp() throws IOException {
    SignerAggregatorClient.RegistrationRound round =
        SignerAggregatorClient.RegistrationRound.parse(
            DiagnosticsJson.parse(resourceAsString("/mithril/live-652/reg650.json")));
    assertEquals(650L, round.registeredAt(), "the captured round was recorded during epoch 650");
    assertEquals(652L, round.signingAt(), "and the aggregator itself says it signs at 652");
    assertEquals(
        FirstPrinciplesAggregator.SIGNING_DELAY,
        round.signingAt() - round.registeredAt(),
        "the mock's signing delay is the aggregator's own registered_at → signing_at distance");
  }

  private static String resourceAsString(String name) throws IOException {
    try (InputStream in =
        Regression_mithril_signs_with_the_key_it_registered.class.getResourceAsStream(name)) {
      if (in == null) {
        throw new IOException("missing test resource: " + name);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] out = new byte[a.length + b.length];
    System.arraycopy(a, 0, out, 0, a.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }

  private static byte[] toBytes(Object jsonIntArray) {
    List<?> list = (List<?>) jsonIntArray;
    byte[] out = new byte[list.size()];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) (long) (Long) list.get(i);
    }
    return out;
  }
}
