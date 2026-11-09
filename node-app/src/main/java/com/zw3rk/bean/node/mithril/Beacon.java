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

import java.util.Map;
import java.util.Optional;

/**
 * A Mithril {@code SignedEntityType} beacon — the coordinate identifying one open message of one
 * {@link SignedEntityKind} (interface freeze S0, {@code
 * lode/plan/2026-10-04-mithril-full-signer-implementation.md} §4 I1/I4). One record per kind,
 * because each kind's beacon shape differs:
 *
 * <ul>
 *   <li>{@link MithrilStakeDistribution} / {@link CardanoStakeDistribution} — a bare epoch.
 *   <li>{@link CardanoDatabase} — {@code (epoch, immutableFileNumber)}, a JSON object.
 *   <li>{@link CardanoTransactions} — {@code (epoch, blockNumber)}, a 2-element JSON array.
 * </ul>
 *
 * <p>{@link #entityTypeJson()} produces the exact {@code entity_type} / {@code signed_entity_type}
 * wire value (serde external tagging, compact, no whitespace — matching {@link MithrilSignerWire}'s
 * existing {@code entityTypeMithrilStakeDistributionJson}/{@code entityTypeCardanoDatabaseJson};
 * CSD and CTx are new here). {@link #parse(Object)} is the inverse, used to read a beacon back out
 * of a certificate's or an open message's JSON. Both directions are pinned against four real shapes
 * observed on the mainnet aggregator, fetched read-only 2026-10-04 (REVIEW: corrected provenance —
 * {@code mainnet-certificates.json} carries zero {@code CardanoStakeDistribution} entries, only CDB
 * and CTx): CDB/CTx from {@code data/mithril/mainnet-certificates.json} (research draft §2 item 6),
 * CSD from {@code data/mithril/mainnet-cert-csd-658.json}, and MSD — absent from the certificates
 * listing entirely — from {@code GET /certificate/{hash}} for the hash the {@code
 * mainnet-artifact_mithril-stake-distributions.json} listing's epoch-659 entry names, saved at
 * {@code data/mithril/mainnet-cert-msd-659.json}:
 *
 * <pre>{@code
 * {"MithrilStakeDistribution":659}
 * {"CardanoStakeDistribution":658}
 * {"CardanoTransactions":[659,14022599]}
 * {"CardanoDatabase":{"epoch":659,"immutable_file_number":9233}}
 * }</pre>
 */
public sealed interface Beacon
    permits Beacon.MithrilStakeDistribution,
        Beacon.CardanoStakeDistribution,
        Beacon.CardanoDatabase,
        Beacon.CardanoTransactions {

  /** Which {@link SignedEntityKind} this beacon identifies. */
  SignedEntityKind kind();

  /**
   * The {@code entity_type} / {@code signed_entity_type} wire value for this beacon: compact JSON,
   * serde external tagging, no whitespace (draft §2 item 6).
   */
  String entityTypeJson();

  /** {@code MithrilStakeDistribution(epoch)} — a bare epoch beacon. */
  record MithrilStakeDistribution(long epoch) implements Beacon {
    @Override
    public SignedEntityKind kind() {
      return SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION;
    }

    @Override
    public String entityTypeJson() {
      return "{\"" + SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION.wireTag() + "\":" + epoch + "}";
    }
  }

  /**
   * {@code CardanoStakeDistribution(epoch)} — a bare epoch beacon; {@code epoch} here is the
   * <b>signed</b> epoch, i.e. {@code currentEpoch - 1} (draft §3.1: "at current epoch C the signer
   * signs CSD(C-1)"). Callers compute that subtraction before constructing this record — this type
   * carries only the already-resolved beacon value, never a time-point-to-beacon offset.
   */
  record CardanoStakeDistribution(long epoch) implements Beacon {
    @Override
    public SignedEntityKind kind() {
      return SignedEntityKind.CARDANO_STAKE_DISTRIBUTION;
    }

    @Override
    public String entityTypeJson() {
      return "{\"" + SignedEntityKind.CARDANO_STAKE_DISTRIBUTION.wireTag() + "\":" + epoch + "}";
    }
  }

  /**
   * {@code CardanoDatabase{epoch, immutable_file_number}} — an object beacon (draft §3.3). Field
   * order in the emitted JSON matches the real wire shape ({@code epoch} before {@code
   * immutable_file_number}), mirroring {@link MithrilSignerWire#entityTypeCardanoDatabaseJson}.
   */
  record CardanoDatabase(long epoch, long immutableFileNumber) implements Beacon {
    @Override
    public SignedEntityKind kind() {
      return SignedEntityKind.CARDANO_DATABASE;
    }

    @Override
    public String entityTypeJson() {
      return "{\""
          + SignedEntityKind.CARDANO_DATABASE.wireTag()
          + "\":{\"epoch\":"
          + epoch
          + ",\"immutable_file_number\":"
          + immutableFileNumber
          + "}}";
    }
  }

  /**
   * {@code CardanoTransactions(epoch, blockNumber)} — a 2-element array beacon (draft §3.2), where
   * {@code blockNumber = bn}, the already-computed latest block number for the range root (not the
   * raw volatile tip). Callers apply the {@code bn} formula (draft §3.2: {@code floor((tip -
   * security_parameter) / step') * step' - 1}) before constructing this record.
   */
  record CardanoTransactions(long epoch, long blockNumber) implements Beacon {
    @Override
    public SignedEntityKind kind() {
      return SignedEntityKind.CARDANO_TRANSACTIONS;
    }

    @Override
    public String entityTypeJson() {
      return "{\""
          + SignedEntityKind.CARDANO_TRANSACTIONS.wireTag()
          + "\":["
          + epoch
          + ","
          + blockNumber
          + "]}";
    }
  }

  /**
   * Parse a beacon from an already-{@linkplain
   * com.zw3rk.bean.diagnostics.json.DiagnosticsJson#parse parsed} {@code signed_entity_type} /
   * {@code entity_type} JSON value — the inverse of every variant's {@link #entityTypeJson()}.
   * Returns empty for a value this interface freeze does not recognise (e.g. a future {@code
   * CardanoBlocksTransactions}, out of scope per plan §1) rather than throwing, so a caller
   * scanning a mixed certificate list (as {@link SignerAggregatorClient#certificates()} returns)
   * can skip entries it does not handle.
   */
  @SuppressWarnings("unchecked")
  static Optional<Beacon> parse(Object signedEntityTypeJson) {
    if (!(signedEntityTypeJson instanceof Map<?, ?> obj) || obj.size() != 1) {
      return Optional.empty();
    }
    Map<String, Object> m = (Map<String, Object>) obj;
    Map.Entry<String, Object> entry = m.entrySet().iterator().next();
    String tag = entry.getKey();
    Object value = entry.getValue();
    if (SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION.wireTag().equals(tag)) {
      return asEpoch(value).map(MithrilStakeDistribution::new);
    }
    if (SignedEntityKind.CARDANO_STAKE_DISTRIBUTION.wireTag().equals(tag)) {
      return asEpoch(value).map(CardanoStakeDistribution::new);
    }
    if (SignedEntityKind.CARDANO_DATABASE.wireTag().equals(tag)) {
      if (value instanceof Map<?, ?> cdb) {
        Map<String, Object> b = (Map<String, Object>) cdb;
        Optional<Long> epoch = asEpoch(b.get("epoch"));
        Optional<Long> ifn = asEpoch(b.get("immutable_file_number"));
        if (epoch.isPresent() && ifn.isPresent()) {
          return Optional.of(new CardanoDatabase(epoch.get(), ifn.get()));
        }
      }
      return Optional.empty();
    }
    if (SignedEntityKind.CARDANO_TRANSACTIONS.wireTag().equals(tag)) {
      if (value instanceof java.util.List<?> list && list.size() == 2) {
        Optional<Long> epoch = asEpoch(list.get(0));
        Optional<Long> bn = asEpoch(list.get(1));
        if (epoch.isPresent() && bn.isPresent()) {
          return Optional.of(new CardanoTransactions(epoch.get(), bn.get()));
        }
      }
      return Optional.empty();
    }
    return Optional.empty();
  }

  /**
   * A beacon number as an exact non-negative integer that fits a {@code long}; anything else
   * (fractional, negative, past 2^63-1, non-number) is empty, as the reference u64 codec fails
   * closed rather than truncating or saturating (ZD191).
   */
  private static Optional<Long> asEpoch(Object v) {
    long value;
    if (v instanceof Long || v instanceof Integer || v instanceof Short || v instanceof Byte) {
      value = ((Number) v).longValue();
    } else if (v instanceof java.math.BigInteger bi) {
      if (bi.bitLength() > 63) {
        return Optional.empty();
      }
      value = bi.longValue();
    } else if (v instanceof java.math.BigDecimal bd) {
      try {
        value = bd.longValueExact();
      } catch (ArithmeticException e) {
        return Optional.empty();
      }
    } else if (v instanceof Double d
        && Double.isFinite(d)
        && d == Math.floor(d)
        && d >= 0
        && d < 0x1p63) {
      value = d.longValue();
    } else {
      return Optional.empty();
    }
    return value < 0 ? Optional.empty() : Optional.of(value);
  }
}
