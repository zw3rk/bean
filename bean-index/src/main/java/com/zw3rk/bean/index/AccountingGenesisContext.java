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
package com.zw3rk.bean.index;

import com.zw3rk.bean.index.http.JsonParser;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.ChainIdentity;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.Configuration;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.EpochSchedule;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.GenesisInputs;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.SlotClock;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Exact, owner-neutral inputs shared by every accounting-provider construction path.
 *
 * <p>The provider cannot safely combine partial genesis knowledge with a checkpoint or node
 * snapshot: its chain identity, pre-Conway update state, governance seed, reward constants, epoch
 * schedule, and wall clock must all describe the same chain. Consequently this loader accepts
 * either all four genesis documents or none. A partial set fails closed and names every missing
 * option.
 */
record AccountingGenesisContext(
    GenesisInputs genesis,
    ChainIdentity identity,
    Configuration configuration,
    EpochTime epochTime) {

  private static final long MAINNET_SHELLEY_EPOCH = 208L;
  private static final long MAINNET_SHELLEY_SLOT = 4_492_800L;
  private static final long MAINNET_BYRON_EPOCH_SLOTS = 21_600L;
  private static final long MAINNET_SHELLEY_EPOCH_SLOTS = 432_000L;
  private static final long MAINNET_BYRON_SLOT_MILLIS = 20_000L;

  AccountingGenesisContext {
    Objects.requireNonNull(genesis, "genesis");
    Objects.requireNonNull(identity, "identity");
    Objects.requireNonNull(configuration, "configuration");
    Objects.requireNonNull(epochTime, "epochTime");
  }

  static Optional<AccountingGenesisContext> load(
      Map<String, String> options, String network, int maxRollbackDepth) throws IOException {
    Objects.requireNonNull(options, "options");
    Objects.requireNonNull(network, "network");
    List<String> keys =
        List.of("--byron-genesis", "--shelley-genesis", "--alonzo-genesis", "--conway-genesis");
    long supplied =
        keys.stream().map(options::get).filter(value -> value != null && !value.isBlank()).count();
    if (supplied == 0L) {
      return Optional.empty();
    }
    if (supplied != keys.size()) {
      List<String> missing = new ArrayList<>();
      for (String key : keys) {
        String value = options.get(key);
        if (value == null || value.isBlank()) {
          missing.add(key);
        }
      }
      throw new IllegalArgumentException(
          "provider accounting requires all four genesis documents; missing "
              + String.join(", ", missing));
    }

    String byron = Files.readString(Path.of(options.get("--byron-genesis")));
    String shelley = Files.readString(Path.of(options.get("--shelley-genesis")));
    String alonzo = Files.readString(Path.of(options.get("--alonzo-genesis")));
    String conway = Files.readString(Path.of(options.get("--conway-genesis")));
    Map<String, Object> byronObject = object(JsonParser.parse(byron), "byron genesis");
    Map<String, Object> shelleyObject = object(JsonParser.parse(shelley), "shelley genesis");

    long epochLength = exactLong(shelleyObject, "epochLength");
    EpochSchedule schedule =
        "mainnet".equalsIgnoreCase(network)
            ? new EpochSchedule(
                MAINNET_SHELLEY_EPOCH,
                MAINNET_SHELLEY_SLOT,
                MAINNET_BYRON_EPOCH_SLOTS,
                MAINNET_SHELLEY_EPOCH_SLOTS)
            : new EpochSchedule(0L, 0L, epochLength, epochLength);
    GenesisInputs genesisInputs = new GenesisInputs(byron, shelley, alonzo, conway, schedule);

    long networkMagic =
        exactLong(
            object(required(byronObject, "protocolConsts"), "protocolConsts"), "protocolMagic");
    int networkId = "mainnet".equalsIgnoreCase(network) ? 1 : 0;
    ChainIdentity identity =
        ChainIdentity.fromGenesis(network, networkId, networkMagic, genesisInputs);

    long maxLovelaceSupply = exactLong(shelleyObject, "maxLovelaceSupply");
    long slotCoefficientInverse =
        reciprocalInteger(exactDecimal(required(shelleyObject, "activeSlotsCoeff")));
    Configuration configuration =
        new Configuration(maxLovelaceSupply, slotCoefficientInverse, epochLength, maxRollbackDepth);

    Instant systemStart =
        Instant.parse(requireString(shelleyObject, "systemStart", "shelley genesis"));
    long shelleySlotMillis =
        exactDecimal(required(shelleyObject, "slotLength")).movePointRight(3).longValueExact();
    SlotClock clock =
        "mainnet".equalsIgnoreCase(network)
            ? new SlotClock(
                systemStart.toEpochMilli(),
                MAINNET_SHELLEY_SLOT,
                MAINNET_BYRON_SLOT_MILLIS,
                shelleySlotMillis)
            : new SlotClock(systemStart.toEpochMilli(), 0L, shelleySlotMillis, shelleySlotMillis);
    EpochTime epochTime = new EpochTime(clock, epoch -> firstSlotOf(schedule, epoch));

    return Optional.of(
        new AccountingGenesisContext(genesisInputs, identity, configuration, epochTime));
  }

  LedgerAccountingProvider fromGenesis() {
    return LedgerAccountingProvider.fromGenesis(identity, configuration, genesis);
  }

  long epochOf(long slot) {
    if (slot < 0) {
      throw new IllegalArgumentException("slot must be non-negative");
    }
    EpochSchedule schedule = genesis.epochSchedule();
    if (slot < schedule.transitionSlot()) {
      return slot / schedule.beforeEpochSlots();
    }
    return Math.addExact(
        schedule.transitionEpoch(),
        (slot - schedule.transitionSlot()) / schedule.afterEpochSlots());
  }

  private static long firstSlotOf(EpochSchedule schedule, long epoch) {
    if (epoch < 0) {
      throw new IllegalArgumentException("epoch must be non-negative");
    }
    if (epoch < schedule.transitionEpoch()) {
      return Math.multiplyExact(epoch, schedule.beforeEpochSlots());
    }
    return Math.addExact(
        schedule.transitionSlot(),
        Math.multiplyExact(epoch - schedule.transitionEpoch(), schedule.afterEpochSlots()));
  }

  private static long reciprocalInteger(BigDecimal value) {
    if (value.signum() <= 0) {
      throw new IllegalArgumentException("activeSlotsCoeff must be positive");
    }
    BigInteger numerator = value.unscaledValue();
    BigInteger denominator = BigInteger.TEN.pow(Math.max(0, value.scale()));
    BigInteger[] quotient = denominator.divideAndRemainder(numerator);
    if (quotient[1].signum() != 0) {
      throw new IllegalArgumentException(
          "activeSlotsCoeff must have an integral reciprocal: " + value);
    }
    return quotient[0].longValueExact();
  }

  private static long exactLong(Map<String, Object> object, String key) {
    return exactDecimal(required(object, key)).longValueExact();
  }

  private static BigDecimal exactDecimal(Object value) {
    if (value instanceof BigDecimal decimal) {
      return decimal;
    }
    if (value instanceof BigInteger integer) {
      return new BigDecimal(integer);
    }
    if (value instanceof Byte
        || value instanceof Short
        || value instanceof Integer
        || value instanceof Long) {
      return BigDecimal.valueOf(((Number) value).longValue());
    }
    if (value instanceof Number number) {
      return new BigDecimal(number.toString());
    }
    if (value instanceof String text) {
      return new BigDecimal(text);
    }
    throw new IllegalArgumentException("expected a JSON number, found " + value);
  }

  private static String requireString(Map<String, Object> object, String key, String description) {
    Object value = required(object, key);
    if (value instanceof String text && !text.isBlank()) {
      return text;
    }
    throw new IllegalArgumentException(description + ": '" + key + "' must be a string");
  }

  private static Object required(Map<String, Object> object, String key) {
    Object value = object.get(key);
    if (value == null) {
      throw new IllegalArgumentException("genesis: missing required field '" + key + "'");
    }
    return value;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> object(Object value, String description) {
    if (value instanceof Map<?, ?> object) {
      return (Map<String, Object>) object;
    }
    throw new IllegalArgumentException(description + " must be a JSON object");
  }
}
