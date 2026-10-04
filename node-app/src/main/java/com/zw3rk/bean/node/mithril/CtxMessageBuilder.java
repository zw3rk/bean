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
 * <h2>A past beacon uses {@code rebuildPeaksAt}, never the live peaks (round-2 findings, Medium)</h2>
 *
 * <p>{@link VolatileTxTail#tail} returns an empty list whenever the beacon's range is already fully
 * settled (its own "the store already covers everything up to and including {@code bn}" shortcut) —
 * which is correct only when {@code bn} is the <em>most recently</em> settled range. For an OLDER
 * beacon (the store has since appended ranges past it — exactly the shadow comparator's own use case,
 * replaying a sealed certificate from before the live frontier), bagging the CURRENT peaks with an
 * empty tail would silently include ranges beyond {@code bn} and produce a wrong root with no error.
 * {@link #entityParts} therefore checks {@code bn} against {@link TxRangeRootStore#settledEnd()}
 * first: strictly below it, the root comes from {@link TxRangeRootStore#rebuildPeaksAt} (M5) bagged
 * via {@link TxRangeRootStoreFile#bag} instead of {@link TxRangeRootStore#rootWithTail}.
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

  CtxMessageBuilder(ChainDb chainDb, TxRangeRootStore store, SignerAggregatorClient aggregator) {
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
   * The CardanoTransactions map root for beacon block number {@code bn} (round-2 findings, Medium):
   * below the live settled frontier, re-fold the exact historical prefix via {@link
   * TxRangeRootStore#rebuildPeaksAt} rather than bag today's (too-far-advanced) {@link
   * TxRangeRootStore#peaks()}; otherwise the normal settled-peaks-plus-volatile-tail path. {@code
   * bn + 1 == settledEnd()} (the boundary) takes the tail path deliberately: {@link
   * VolatileTxTail#tail} returns an empty tail for it, and the store's current peaks ARE exactly the
   * ranges up to {@code bn} in that exact case — equivalent to, not merely close to, {@code
   * rebuildPeaksAt(bn)}.
   */
  private byte[] rootFor(long bn) throws IOException {
    long settled = store.settledEnd();
    if (bn + 1 < settled) {
      return TxRangeRootStoreFile.bag(store.rebuildPeaksAt(bn));
    }
    List<TxRangeRootStore.RangeRoot> tail = VolatileTxTail.tail(chainDb, settled, bn);
    try {
      return store.rootWithTail(tail);
    } catch (IllegalArgumentException racingAppend) {
      // Low finding: settledEnd() and rootWithTail() are two separate synchronized calls: a
      // concurrent append between them can make the tail's own start fall below the NEW
      // settledEnd(), which rootWithTail rejects as "already appended, would double-count" (a
      // caller-bug signal, by the interface's own contract). Retry once against a fresh
      // settledEnd() rather than letting a benign race surface as a thrown tick failure.
      long freshSettled = store.settledEnd();
      List<TxRangeRootStore.RangeRoot> freshTail = VolatileTxTail.tail(chainDb, freshSettled, bn);
      return store.rootWithTail(freshTail);
    }
  }

  /** {@code GET /protocol-configuration/{epoch-1}}'s CTx signing config, cached per epoch (H3). */
  private Optional<SignerAggregatorClient.ProtocolConfiguration.SigningConfig> signingConfig(
      long epoch) throws IOException {
    long aggregationEpoch = epoch - 1;
    SigningConfigCache cached = cachedSigningConfig; // one read of the volatile — atomic snapshot
    if (cached != null && cached.aggregationEpoch() == aggregationEpoch) {
      return Optional.of(cached.config());
    }
    Optional<SignerAggregatorClient.ProtocolConfiguration> pc =
        aggregator.protocolConfiguration(aggregationEpoch);
    if (pc.isEmpty() || pc.get().cardanoTransactionsSigningConfig().isEmpty()) {
      return Optional.empty();
    }
    SignerAggregatorClient.ProtocolConfiguration.SigningConfig sc =
        pc.get().cardanoTransactionsSigningConfig().get();
    cachedSigningConfig = new SigningConfigCache(aggregationEpoch, sc); // one atomic publish
    return Optional.of(sc);
  }
}
