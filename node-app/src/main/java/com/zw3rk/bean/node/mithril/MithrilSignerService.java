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

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.forge.PoolKeys;
import com.zw3rk.bean.node.localclient.LedgerReadGate;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.lang.System.Logger.Level;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * The in-package factory that wires the S4 signer's package-private collaborators into a running
 * {@link MithrilSignerLoop} and starts it on its own virtual thread — the last S4 residual ({@code
 * lode/plan/bean-native-mithril.md} §6.4 item 4). {@link FullNodeMain} calls {@link
 * #startIfEnabled} once, with only the handful of running-node inputs it already holds; everything
 * else (the key custody, the durable keystore, the {@link LiveSignerContext}, the HTTP aggregator
 * client) is assembled here so the node's main path stays free of Mithril detail.
 *
 * <h2>Fail-safe by construction</h2>
 *
 * The signer must <b>never</b> destabilise forging/follow ({@code RuntimeError::is_critical}
 * discipline). Two layers guarantee it: (1) any misconfiguration or key-load failure at startup is
 * <b>logged and swallowed</b> — {@link #startIfEnabled} returns {@link Optional#empty()} and the
 * node runs exactly as if {@code --mithril-sign} were off; (2) once running, every loop tick
 * catches its own errors ({@link MithrilSignerLoop.TickOutcome#ERROR}). The loop is opt-in ({@code
 * --mithril-sign} defaults off) and owner-gated like the forge-enforce flip.
 */
public final class MithrilSignerService {

  private static final System.Logger LOG = System.getLogger(MithrilSignerService.class.getName());

  private MithrilSignerService() {}

  /**
   * Assemble and start the signer loop iff {@code enabled}. On any missing/invalid configuration
   * (blank aggregator/party-id, no pool keys, a party-id that does not match the loaded opcert's
   * cold key) this <b>logs the reason and returns empty</b> without starting anything — the node is
   * unaffected. The returned loop, if present, should be {@link
   * MithrilSignerLoop#stopAndJoin(java.time.Duration) stopped and joined} on shutdown, before
   * anything closes the stores a tick reads.
   *
   * @param enabled the {@code --mithril-sign} flag.
   * @param aggregatorBaseUrl {@code --mithril-aggregator} (e.g. {@code
   *     https://aggregator.release-preprod.api.mithril.network/aggregator}).
   * @param partyId {@code --mithril-party-id} (the pool's registered bech32 {@code pool1…} id).
   * @param stakeSource bean's σ source (the live {@code LedgerStateTracker}); must be non-null.
   * @param immutableDb bean's settled-block store ({@code chainDb.immutable()}).
   * @param networkMagic the Cardano network magic (era config + ImmutableDB chunk geometry).
   * @param poolKeysDirs the forge pool-key dirs; the signer reuses the forge KES/opcert (never a
   *     separate key). The dir matching {@code partyId}'s pool id is used (else the first).
   * @param currentSlot the node's current slot (drives the KES period) — typically {@code () ->
   *     slotClock.currentSlot(systemUTC)}.
   * @param dbDir the node's {@code --db-dir}; the durable per-epoch keystore lives under {@code
   *     <db-dir>/mithril-signer}.
   */
  public static Optional<MithrilSignerLoop> startIfEnabled(
      boolean enabled,
      String aggregatorBaseUrl,
      String partyId,
      PoolDistributionSource stakeSource,
      ImmutableDb immutableDb,
      long networkMagic,
      List<Path> poolKeysDirs,
      LongSupplier currentSlot,
      Path dbDir) {
    return startIfEnabled(
        enabled,
        aggregatorBaseUrl,
        partyId,
        stakeSource,
        immutableDb,
        networkMagic,
        poolKeysDirs,
        currentSlot,
        dbDir,
        null,
        MithrilEntityFlags.fromSystemProperties());
  }

  /**
   * The node parts the new entities read beyond what MSD needs (plan section 9): the {@link
   * ChainDb} (volatile tip for CTx and the CSD guard, ancestor walks) and the {@link
   * LedgerReadGate} over the live ledger (the CSD mark). Both are read-only.
   */
  public record EntityInputs(ChainDb chainDb, LedgerReadGate ledgerGate) {}

  /**
   * As the nine-argument form, plus the S2b entity wiring: {@code entityInputs} and the per-entity
   * {@code flags}. With every new entity OFF and MSD at SIGN (the defaults) nothing new is built
   * and no new store is opened. A flag asking for an entity whose inputs are missing is logged at
   * ERROR and that entity reports UNAVAILABLE; MSD is never affected.
   */
  public static Optional<MithrilSignerLoop> startIfEnabled(
      boolean enabled,
      String aggregatorBaseUrl,
      String partyId,
      PoolDistributionSource stakeSource,
      ImmutableDb immutableDb,
      long networkMagic,
      List<Path> poolKeysDirs,
      LongSupplier currentSlot,
      Path dbDir,
      EntityInputs entityInputs,
      MithrilEntityFlags flags) {
    return startIfEnabled(
        enabled,
        aggregatorBaseUrl,
        partyId,
        stakeSource,
        immutableDb,
        networkMagic,
        poolKeysDirs,
        currentSlot,
        dbDir,
        entityInputs,
        flags,
        null);
  }

  /**
   * As the eleven-argument form, plus the {@code --mithril-mode} signing scope ({@code
   * lode/plan/2026-12-05-mithril-additive-signing.md} §2). A non-null {@code mode} re-resolves the
   * per-entity flags from the live system properties with the mode's defaults ({@link
   * MithrilEntityFlags#resolve(java.util.function.Function, MithrilMode)}), so an explicit {@code
   * cardano.bean.mithril.<entity>.mode} still wins for its entity while every unset one follows
   * the mode; a null {@code mode} keeps the given {@code flags} verbatim (the pre-mode behaviour
   * every existing caller and test relies on). The active mode and the enabled entities are logged
   * once at boot.
   */
  public static Optional<MithrilSignerLoop> startIfEnabled(
      boolean enabled,
      String aggregatorBaseUrl,
      String partyId,
      PoolDistributionSource stakeSource,
      ImmutableDb immutableDb,
      long networkMagic,
      List<Path> poolKeysDirs,
      LongSupplier currentSlot,
      Path dbDir,
      EntityInputs entityInputs,
      MithrilEntityFlags flags,
      MithrilMode mode) {
    if (!enabled) {
      return Optional.empty();
    }
    if (isBlank(aggregatorBaseUrl) || isBlank(partyId)) {
      LOG.log(
          Level.ERROR,
          "mithril: --mithril-sign set but --mithril-aggregator/--mithril-party-id missing —"
              + " NOT starting the signer (the node runs normally)");
      return Optional.empty();
    }
    if (stakeSource == null) {
      LOG.log(
          Level.ERROR,
          "mithril: --mithril-sign set but no live stake source (σ) is available — NOT starting the"
              + " signer (the node runs normally)");
      return Optional.empty();
    }
    if (poolKeysDirs == null || poolKeysDirs.isEmpty()) {
      LOG.log(
          Level.ERROR,
          "mithril: --mithril-sign set but no --pool-keys given — the signer reuses the forge KES"
              + " key, so pool keys are required; NOT starting the signer");
      return Optional.empty();
    }
    // With a --mithril-mode the unset per-entity flags follow the mode (an explicit
    // cardano.bean.mithril.<entity>.mode still wins for its entity); without one the given flags
    // stand as resolved by the caller.
    MithrilEntityFlags effectiveFlags =
        mode == null ? flags : MithrilEntityFlags.resolve(System::getProperty, mode);
    // ImmutableChunkInfo.forNetwork only has a verified chunk size for mainnet/preprod/preview —
    // but EpochSchedule.networkName maps EVERY OTHER magic (e.g. 164, the Leios proto-devnet) to
    // "preview" (many non-mithril callers rely on that fallback), so without this guard bean would
    // silently ADOPT preview's chunk geometry for a network that is not preview at all, corrupting
    // every CardanoDatabase digest it signs. Refuse before that mapping is ever consulted.
    if (networkMagic != 764_824_073L && networkMagic != 1L && networkMagic != 2L) {
      LOG.log(
          Level.ERROR,
          () ->
              "mithril: no verified ImmutableDB chunk geometry for network magic "
                  + networkMagic
                  + " — NOT starting the signer (it would silently adopt preview's geometry)");
      return Optional.empty();
    }

    Optional<String> expectedPoolIdHex = PoolIdBech32.toPoolIdHex(partyId);
    if (expectedPoolIdHex.isEmpty()) {
      LOG.log(
          Level.ERROR,
          () ->
              "mithril: --mithril-party-id '"
                  + partyId
                  + "' is not a valid pool1… bech32 id — NOT starting the signer");
      return Optional.empty();
    }

    PoolKeys keys = loadPoolKeysFor(poolKeysDirs, expectedPoolIdHex.get());
    if (keys == null) {
      LOG.log(
          Level.ERROR,
          () ->
              "mithril: no --pool-keys dir holds the cold key for party-id "
                  + partyId
                  + " (expected pool id "
                  + expectedPoolIdHex.get()
                  + ") — NOT starting the signer (refusing to register a mismatched identity)");
      return Optional.empty();
    }

    String signingPoolIdHex = HexFormat.of().formatHex(Blake2b.hash224(keys.coldVerificationKey()));

    try {
      MithrilSignerKeyStore keyStore = new MithrilSignerKeyStore(dbDir.resolve("mithril-signer"));
      MithrilSignerKeyCustody custody =
          MithrilSignerKeyCustody.forForgeKeys(
              keys.kes(), keys.opcert(), keys.coldVerificationKey(), partyId, keyStore);
      ImmutableChunkInfo chunkInfo =
          ImmutableChunkInfo.forNetwork(EpochSchedule.networkName(networkMagic));
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(
              stakeSource, immutableDb, networkMagic, () -> Era.CONWAY, Optional::empty);
      SignerAggregatorClient aggregator = new HttpSignerAggregatorClient(aggregatorBaseUrl);
      LiveSignerContext context =
          new LiveSignerContext(
              observer, aggregator, immutableDb, chunkInfo, currentSlot, signingPoolIdHex);
      // The new entities, built inside this isolation and only if a flag asks for one. The loop
      // does not exist yet when the runtime is built, so it asks the holder who has registered.
      MithrilSignerLoop.Config loopConfig = MithrilSignerLoop.Config.defaults();
      LotteryParamsSource lottery = new LotteryParamsSource(new SeedPartsProvider(aggregator));
      java.util.concurrent.atomic.AtomicReference<MithrilSignerLoop> loopRef =
          new java.util.concurrent.atomic.AtomicReference<>();
      Optional<MithrilEntityRuntime> entities =
          MithrilEntityWiring.build(
              new MithrilEntityWiring.Inputs(
                  effectiveFlags,
                  aggregator,
                  observer,
                  custody,
                  context,
                  lottery,
                  recordingEpoch -> {
                    MithrilSignerLoop l = loopRef.get();
                    return l != null && l.registeredAt(recordingEpoch);
                  },
                  entityInputs == null ? null : entityInputs.chainDb(),
                  entityInputs == null ? null : entityInputs.ledgerGate(),
                  immutableDb,
                  chunkInfo,
                  networkMagic,
                  dbDir.resolve("mithril"),
                  loopConfig.requireEntityAdvertised(),
                  mode));
      MithrilSignerLoop loop =
          new MithrilSignerLoop(
              observer,
              aggregator,
              custody,
              context,
              loopConfig,
              lottery,
              entities.orElse(null),
              mode);
      loopRef.set(loop);
      loop.start();
      // The --mithril-mode boot line: the active mode plus every entity's resolved posture, so an
      // operator (or a log grep) sees what this signer will attempt without guessing defaults.
      MithrilEntityFlags loggedFlags = effectiveFlags;
      LOG.log(
          Level.INFO,
          () ->
              "mithril: signer started — mode="
                  + (mode == null ? "(flags only)" : mode.wireName())
                  + " entities=[MSD:"
                  + loggedFlags.msd()
                  + ",CSD:"
                  + loggedFlags.csd()
                  + ",CDB:"
                  + loggedFlags.cdb()
                  + ",CTx:"
                  + loggedFlags.ctx()
                  + "] aggregator="
                  + aggregatorBaseUrl
                  + " party_id="
                  + partyId
                  + " keystore="
                  + dbDir.resolve("mithril-signer")
                  + " (σ gate active; a signer error never disturbs forging)");
      return Optional.of(loop);
    } catch (RuntimeException e) {
      // Never let signer wiring take down the node — log and run without it.
      LOG.log(Level.ERROR, "mithril: signer failed to start (node runs normally)", e);
      return Optional.empty();
    }
  }

  /**
   * The pool-keys dir whose cold verification key hashes to {@code expectedPoolIdHex} (the
   * party-id's pool id). A <b>strict</b> match is required — a producer running several pools never
   * signs Mithril for the wrong one, and a single-pool producer that passed the wrong party-id is
   * refused rather than silently signing as a mismatched identity. Returns null if none matches /
   * none loads.
   */
  private static PoolKeys loadPoolKeysFor(List<Path> poolKeysDirs, String expectedPoolIdHex) {
    HexFormat hex = HexFormat.of();
    for (Path dir : poolKeysDirs) {
      PoolKeys keys;
      try {
        keys = PoolKeys.loadFrom(dir);
      } catch (Exception e) {
        LOG.log(Level.WARNING, () -> "mithril: cannot load pool keys from " + dir + ": " + e);
        continue;
      }
      String poolIdHex = hex.formatHex(Blake2b.hash224(keys.coldVerificationKey()));
      if (poolIdHex.equals(expectedPoolIdHex)) {
        return keys;
      }
    }
    return null;
  }

  private static boolean isBlank(String s) {
    return s == null || s.isBlank();
  }
}
