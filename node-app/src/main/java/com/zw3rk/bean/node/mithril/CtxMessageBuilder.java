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
import com.zw3rk.bean.storage.ChainDb;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * {@link EntityMessageBuilder} for {@link SignedEntityKind#CARDANO_TRANSACTIONS} (plan §5 MW3,
 * draft §3.2). The beacon is upstream's {@code bn} formula applied to the <b>volatile</b> tip
 * (draft §3.2, verified table in the review §1 "✓"; pinned source: {@code
 * mithril-common/src/entities/signed_entity_config.rs:149-157,190-197 @ 3f6cb73f} — {@code
 * CardanoTransactionsSigningConfig::compute_block_number_to_be_signed}'s {@code adjusted_step =
 * max(BlockRange::from_block_number(step).start, BlockRange::LENGTH)} then {@code
 * compute_block_number_to_be_signed(tip, security_parameter, adjusted_step) - 1}):
 *
 * <pre>{@code
 * step'      = max(floor(step / BLOCK_RANGE_LENGTH) * BLOCK_RANGE_LENGTH, BLOCK_RANGE_LENGTH)
 * bn         = floor((tip - security_parameter) / step') * step' - 1
 * }</pre>
 *
 * <p>{@code security_parameter}/{@code step} come from {@code GET /protocol-configuration/{E-1}}
 * (M2/M9 — the aggregation-epoch config, not the stale {@code /epoch-settings} fallback), cached
 * per aggregation epoch (H3: "cache the epoch's seed parts... instead of refetching... at every
 * attempt" — the same discipline applied to this config, which is likewise constant within an
 * epoch).
 *
 * <p>{@link #entityParts} never re-derives the beacon's {@code bn}: it trusts the {@link
 * Beacon.CardanoTransactions} it is given (built by {@link #beaconFor}, or replayed by the shadow
 * comparator for a past certificate). The two {@link ProtocolMessage} parts it emits ({@code
 * CardanoTransactionsMerkleRoot}, {@code LatestBlockNumber}) match upstream's own pair, pinned at
 * {@code mithril-common/src/signable_builder/cardano_transactions.rs:80-88 @ 3f6cb73f}.
 *
 * <h2>A past beacon uses {@code rebuildPeaksAt}, never the live peaks (round-2 findings, Medium)
 * </h2>
 *
 * <p>{@link VolatileTxTail#tail} returns an empty list whenever the beacon's range is already fully
 * settled (its own "the store already covers everything up to and including {@code bn}" shortcut) —
 * which is correct only when {@code bn} is the <em>most recently</em> settled range. For an OLDER
 * beacon (the store has since appended ranges past it — exactly the shadow comparator's own use
 * case, replaying a sealed certificate from before the live frontier), bagging the CURRENT peaks
 * with an empty tail would silently include ranges beyond {@code bn} and produce a wrong root with
 * no error. {@link #rootFor} therefore checks {@code bn} against {@link
 * TxRangeRootStore#settledEnd()} first: strictly below it, the root comes from {@link
 * TxRangeRootStore#rebuildPeaksAt} (M5) bagged via {@link TxRangeRootStoreFile#bag} instead of
 * {@link TxRangeRootStore#rootWithTail}.
 *
 * <h2>{@code rootFor} is optimistic and fully re-entrant (supervisor review, Low)</h2>
 *
 * <p>An earlier fix retried {@link TxRangeRootStore#rootWithTail} exactly once, only when it threw
 * {@link IllegalArgumentException} — but a concurrent {@link TxRangeRootStore#append} racing {@link
 * #rootFor} can also produce a silently WRONG root with <em>no</em> exception at all (an empty tail
 * has nothing of its own to validate), and the one bare retry never re-checked which branch above
 * was actually correct for the new {@code settledEnd()}. {@link #rootFor} now reads {@code
 * settledEnd()} before and after computing the whole branch decision and only trusts the result
 * when neither read nor a racing {@link IllegalArgumentException} shows the frontier moved
 * underneath it; otherwise it re-derives the entire decision, bounded to a few attempts, before
 * giving up with {@link IOException}. See {@link #rootFor}'s own Javadoc for the two concrete races
 * this closes.
 */
final class CtxMessageBuilder implements EntityMessageBuilder {

  private final ChainDb chainDb;
  private final TxRangeRootStore store;
  private final SignerAggregatorClient aggregator;

  /**
   * One aggregation epoch's cached signing config, published as a single immutable value (REVIEW
   * round 3, low) so a concurrent reader can never pair one epoch's key with a different epoch's
   * value — which two separate {@code volatile} fields (epoch written, then value; or value
   * written, then epoch) cannot guarantee under concurrent {@code beaconFor} calls.
   */
  private record SigningConfigCache(
      long aggregationEpoch, SignerAggregatorClient.ProtocolConfiguration.SigningConfig config) {}

  // Per-aggregation-epoch cache (H3): protocol-configuration is fetched at most once per epoch.
  private volatile SigningConfigCache cachedSigningConfig;

  /** How long a failed or empty signing-config fetch suppresses a re-ask for the same epoch. */
  static final long CONFIG_RETRY_BACKOFF_NANOS = 60_000_000_000L;

  private record FailedFetch(long aggregationEpoch, long atNanos) {}

  private volatile FailedFetch lastFailedFetch;
  private final LongSupplier nanoClock;

  CtxMessageBuilder(ChainDb chainDb, TxRangeRootStore store, SignerAggregatorClient aggregator) {
    this(chainDb, store, aggregator, System::nanoTime);
  }

  CtxMessageBuilder(
      ChainDb chainDb,
      TxRangeRootStore store,
      SignerAggregatorClient aggregator,
      LongSupplier nanoClock) {
    this.nanoClock = java.util.Objects.requireNonNull(nanoClock, "nanoClock");
    this.chainDb = java.util.Objects.requireNonNull(chainDb, "chainDb");
    this.store = java.util.Objects.requireNonNull(store, "store");
    this.aggregator = java.util.Objects.requireNonNull(aggregator, "aggregator");
  }

  @Override
  public SignedEntityKind kind() {
    return SignedEntityKind.CARDANO_TRANSACTIONS;
  }

  @Override
  public Optional<Beacon> beaconFor(TimePoint timePoint) {
    if (timePoint == null) {
      throw new IllegalArgumentException("timePoint must not be null");
    }
    Optional<Long> tipOpt = timePoint.volatileTipBlockNumber();
    if (tipOpt.isEmpty()) {
      return Optional.empty(); // no volatile-tip source wired yet (S2) — not ready, not an error
    }
    long tip = tipOpt.get();
    Optional<SignerAggregatorClient.ProtocolConfiguration.SigningConfig> cfg;
    try {
      cfg = signingConfig(timePoint.epoch());
    } catch (IOException e) {
      return Optional.empty(); // aggregator unreachable right now — not ready, not an error
    }
    if (cfg.isEmpty()) {
      return Optional.empty();
    }
    long securityParameter = cfg.get().securityParameter();
    long step = cfg.get().step();
    if (tip < securityParameter) {
      return Optional.empty(); // the chain has not yet reached the first possible beacon
    }
    long stepPrime =
        Math.max(
            (step / TxRangeRootStore.BLOCK_RANGE_LENGTH) * TxRangeRootStore.BLOCK_RANGE_LENGTH,
            TxRangeRootStore.BLOCK_RANGE_LENGTH);
    long bn = Math.floorDiv(tip - securityParameter, stepPrime) * stepPrime - 1;
    if (bn < 0) {
      return Optional.empty();
    }
    return Optional.of(new Beacon.CardanoTransactions(timePoint.epoch(), bn));
  }

  @Override
  public ProtocolMessage entityParts(Beacon beacon) {
    if (beacon == null) {
      throw new IllegalArgumentException("beacon must not be null");
    }
    if (!(beacon instanceof Beacon.CardanoTransactions ctx)) {
      throw new IllegalArgumentException(
          "CtxMessageBuilder only builds CardanoTransactions messages, got " + beacon);
    }
    try {
      byte[] root = rootFor(ctx.blockNumber());
      EnumMap<ProtocolMessage.PartKey, String> parts = new EnumMap<>(ProtocolMessage.PartKey.class);
      parts.put(
          ProtocolMessage.PartKey.CARDANO_TRANSACTIONS_MERKLE_ROOT, HexFormat.of().formatHex(root));
      parts.put(ProtocolMessage.PartKey.LATEST_BLOCK_NUMBER, Long.toString(ctx.blockNumber()));
      return new ProtocolMessage(parts);
    } catch (IOException e) {
      // entityParts is only called once beaconFor has already reported a ready beacon; a failure
      // here (e.g. a reorg deeper than this store retains, racing the two calls) is an exceptional
      // condition the per-entity tick isolation (MithrilSignerLoop, S2) catches — not a "not ready"
      // state this interface's contract asks beaconFor-callers to expect silently.
      throw new UncheckedIOException("CtxMessageBuilder: failed to build the CTx tail", e);
    }
  }

  /**
   * How many times {@link #rootFor} re-derives the whole root for a given {@code bn} against a
   * fresh {@link TxRangeRootStore#settledEnd()} before giving up (supervisor review — the prior
   * single retry was not enough: see {@link #rootFor}).
   */
  private static final int ROOT_FOR_MAX_ATTEMPTS = 3;

  /**
   * The CardanoTransactions map root for beacon block number {@code bn}, re-entrant against a
   * concurrently-advancing {@link TxRangeRootStore#settledEnd()} (supervisor review — the prior
   * "retry once on {@link IllegalArgumentException}" fix was incomplete and could still silently
   * return a WRONG root with no error):
   *
   * <ul>
   *   <li><b>Case A.</b> {@code bn + 1 == settledEnd()} takes the tail path with an <em>empty</em>
   *       tail ({@link VolatileTxTail#tail}'s own "already fully settled" shortcut). An empty tail
   *       has nothing of its own for {@link TxRangeRootStore#rootWithTail} to validate, so a
   *       concurrent {@link TxRangeRootStore#append} landing between reading {@code settledEnd()}
   *       and bagging that empty tail never throws — it silently bags one range too many.
   *   <li><b>Case B.</b> The old fix's catch block re-fetched the tail against a fresh {@code
   *       settledEnd()} and called {@link TxRangeRootStore#rootWithTail} exactly once more, without
   *       re-checking which branch ({@link TxRangeRootStore#rebuildPeaksAt} vs. the tail path) is
   *       now the correct one — if a SECOND concurrent append landed in the meantime (fresh {@code
   *       settledEnd()} now strictly greater than {@code bn + 1}), that retry gets an empty tail
   *       (the store "already covers" {@code bn}) and bags the same too-far-advanced peaks, again
   *       silently.
   * </ul>
   *
   * <p>Both cases share one root cause: neither ever re-derives the branch decision itself. The fix
   * is optimistic and fully re-entrant: read {@code settledEnd()} ({@code s1}), compute the root
   * through the <em>whole</em> branch ({@link TxRangeRootStore#rebuildPeaksAt} below the frontier,
   * the tail path at or above it) against that one value, read {@code settledEnd()} again ({@code
   * s2}), and return only if {@code s1 == s2} — otherwise {@code settledEnd()} moved during the
   * computation, so the branch taken may now be the wrong one and the whole decision is re-derived
   * from scratch, bounded to {@link #ROOT_FOR_MAX_ATTEMPTS} attempts. An {@link
   * IllegalArgumentException} or {@link IllegalStateException} (no peaks and an empty tail) is
   * retried only if {@code settledEnd()} moved since {@code s1} (for instance {@link
   * TxRangeRootStore#rootWithTail} rejecting a tail that fell below a concurrently-advanced
   * frontier); with {@code settledEnd()} unchanged it is a real failure and is thrown at once as an
   * {@link IOException} carrying the cause.
   */
  private byte[] rootFor(long bn) throws IOException {
    RuntimeException lastRace = null;
    for (int attempt = 0; attempt < ROOT_FOR_MAX_ATTEMPTS; attempt++) {
      long s1 = store.settledEnd();
      byte[] root;
      try {
        root = rootForSettledEnd(bn, s1);
      } catch (IllegalArgumentException | IllegalStateException failure) {
        // Only a moved settledEnd() makes this a race worth retrying. If it is unchanged the
        // failure is deterministic (e.g. bagging zero peaks over only-empty windows, or a
        // non-Conway block in the tail): report the real cause at once, not after three walks.
        if (store.settledEnd() == s1) {
          throw new IOException(
              "CtxMessageBuilder: cannot build the root for bn=" + bn + ": " + failure.getMessage(),
              failure);
        }
        lastRace = failure;
        continue; // settledEnd() moved mid-computation; the next iteration re-reads it fresh
      }
      long s2 = store.settledEnd();
      if (s1 == s2) {
        return root;
      }
      // settledEnd() advanced between s1 and s2: the branch taken above may now be the wrong one
      // for the NEW settledEnd() -- re-derive the whole decision rather than trust this result.
    }
    throw new IOException(
        "CtxMessageBuilder: settledEnd() kept advancing while building the root for bn="
            + bn
            + " ("
            + ROOT_FOR_MAX_ATTEMPTS
            + " attempts, concurrent appends) -- could not produce a stable root",
        lastRace);
  }

  /**
   * The root for beacon block number {@code bn} when {@code store} alone covers it, by the same
   * rule {@link #rootForSettledEnd} applies: below the frontier ({@code bn + 1 < settled}) the
   * bagged {@link TxRangeRootStore#rebuildPeaksAt}; at the frontier ({@code bn + 1 == settled}) the
   * bagged settled peaks with an empty tail. Empty when {@code bn + 1 > settled}: the volatile tail
   * is needed. {@link MithrilStoreVerifyMain} uses this, with no chain database.
   */
  static Optional<byte[]> rootCoveredBySettled(TxRangeRootStore store, long bn, long settled) {
    if (bn + 1 < settled) {
      return Optional.of(TxRangeRootStoreFile.bag(store.rebuildPeaksAt(bn)));
    }
    if (bn + 1 == settled) {
      return Optional.of(store.rootWithTail(List.of()));
    }
    return Optional.empty();
  }

  /** One attempt at {@link #rootFor}'s branch decision, fixed against the given {@code settled}. */
  private byte[] rootForSettledEnd(long bn, long settled) throws IOException {
    if (bn + 1 < settled) {
      return rootCoveredBySettled(store, bn, settled).orElseThrow();
    }
    List<TxRangeRootStore.RangeRoot> tail = VolatileTxTail.tail(chainDb, settled, bn);
    return store.rootWithTail(tail);
  }

  /**
   * {@code GET /protocol-configuration/{epoch-1}}'s CTx signing config, cached per epoch (H3); a
   * failed or empty fetch is not repeated for {@link #CONFIG_RETRY_BACKOFF_NANOS} (60 s), counted
   * from the moment the fetch failed.
   *
   * <p>The request epoch is {@code epoch - 1} (the signer-retrieval offset), upstream @ {@code
   * 3f6cb73f}: {@code internal/mithril-protocol-config/src/http.rs:67} ({@code aggregation_epoch =
   * epoch.offset_to_signer_retrieval_epoch_saturating()}), {@code
   * mithril-common/src/entities/epoch.rs:26} ({@code SIGNER_RETRIEVAL_OFFSET = -1}), and {@code
   * mithril-signer/src/services/epoch_service.rs:222-227} (the CardanoTransactions signing config
   * is taken from that configuration). Pinned by {@code CtxMessageBuilderSigningConfigEpochTest}.
   */
  private Optional<SignerAggregatorClient.ProtocolConfiguration.SigningConfig> signingConfig(
      long epoch) throws IOException {
    long aggregationEpoch = Math.max(0L, epoch - 1); // AD56: saturating, as upstream
    SigningConfigCache cached = cachedSigningConfig; // one read of the volatile — atomic snapshot
    if (cached != null && cached.aggregationEpoch() == aggregationEpoch) {
      return Optional.of(cached.config());
    }
    FailedFetch failed = lastFailedFetch;
    long now = nanoClock.getAsLong();
    if (failed != null
        && failed.aggregationEpoch() == aggregationEpoch
        && now - failed.atNanos() < CONFIG_RETRY_BACKOFF_NANOS) {
      return Optional.empty(); // asked and failed moments ago: do not hammer the aggregator
    }
    Optional<SignerAggregatorClient.ProtocolConfiguration> pc;
    try {
      pc = aggregator.protocolConfiguration(aggregationEpoch);
    } catch (IOException e) {
      lastFailedFetch = new FailedFetch(aggregationEpoch, nanoClock.getAsLong());
      throw e;
    }
    if (pc.isEmpty() || pc.get().cardanoTransactionsSigningConfig().isEmpty()) {
      lastFailedFetch = new FailedFetch(aggregationEpoch, nanoClock.getAsLong());
      return Optional.empty();
    }
    lastFailedFetch = null;
    SignerAggregatorClient.ProtocolConfiguration.SigningConfig sc =
        pc.get().cardanoTransactionsSigningConfig().get();
    cachedSigningConfig = new SigningConfigCache(aggregationEpoch, sc); // one atomic publish
    return Optional.of(sc);
  }
}
