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
package com.zw3rk.bean.node.egress;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * The effective N2N egress settings, resolved once at boot.
 *
 * <p>The budget follows the network's published node config, as a w44 cardano-node does: {@code
 * EgressBudgetMbps} from the {@code config.json} beside {@code --shelley-genesis} (the supervisor
 * installs the pinned set there); when the key is absent, upstream's node default of 250 Mb/s,
 * which applies even without the key ({@code cardano-node/src/Cardano/Node/Configuration/POM.hs:
 * 828} at {@code b004fe0c}); a value {@code <= 0} turns scheduled egress off, as upstream ({@code
 * cardano-node/src/Cardano/Node/Run.hs:1078-1086}). {@value #BUDGET_PROPERTY} overrides all of it:
 * a number of Mb/s, or {@code off} / {@code 0} for unscheduled egress, today's behaviour.
 */
public record EgressSettings(
    double budgetMbps,
    String source,
    boolean meter,
    long meterIntervalSeconds,
    boolean localRootExpress) {

  /** Override: Mb/s, or {@code off}/{@code 0} to leave egress unscheduled. */
  public static final String BUDGET_PROPERTY = "cardano.bean.egress.budgetMbps";

  /**
   * Instrumentation: per-tier/lane/protocol bytes, queueing delay and utilisation (default off).
   */
  public static final String METER_PROPERTY = "cardano.bean.egress.meter";

  /** Seconds between two meter lines (default 60). */
  public static final String METER_INTERVAL_PROPERTY = "cardano.bean.egress.meterIntervalSeconds";

  /**
   * bean's local-root express (default on): a local root's scheduled bytes never wait for the
   * budget, so our own blocks and EBs to our relays and configured upstreams are never delayed.
   * {@code false} queues them at the head of the cascade exactly as upstream.
   */
  public static final String EXPRESS_PROPERTY = "cardano.bean.egress.localRootExpress";

  /** Upstream's node default when the config has no {@value #CONFIG_KEY} (POM.hs:828). */
  public static final double DEFAULT_BUDGET_MBPS = 250.0;

  /** The key in the network's node config. */
  public static final String CONFIG_KEY = "EgressBudgetMbps";

  /** The node config's file name beside the shelley genesis. */
  public static final String CONFIG_FILE = "config.json";

  /** Whether egress is scheduled. */
  public boolean scheduled() {
    return budgetMbps > 0;
  }

  /** The budget in bytes/s (0 when unscheduled). */
  public double bytesPerSecond() {
    return budgetMbps * 1e6 / 8;
  }

  /** One line for the boot log. */
  public String describe() {
    return String.format(
        Locale.ROOT,
        "egress scheduling %s (budget %s from %s; localRootExpress=%s; meter=%s)",
        scheduled() ? "ON" : "OFF (unscheduled, every write unthrottled)",
        scheduled() ? String.format(Locale.ROOT, "%.1f Mb/s", budgetMbps) : "none",
        source,
        localRootExpress,
        meter ? "every " + meterIntervalSeconds + " s" : "off");
  }

  /** One line for the boot log while the budget is only the meter's reference (not enforced). */
  public String describeReference() {
    return String.format(
        Locale.ROOT,
        "egress meter=%s, reference budget %.1f Mb/s from %s (measured against, not enforced)",
        meter ? "every " + meterIntervalSeconds + " s" : "off",
        budgetMbps,
        source);
  }

  /** Resolve from the live system properties. */
  public static EgressSettings resolve(Path shelleyGenesisFile) {
    return resolve(shelleyGenesisFile, System::getProperty);
  }

  /** Resolve with an explicit property lookup (the testable form). */
  public static EgressSettings resolve(Path shelleyGenesisFile, UnaryOperator<String> props) {
    boolean meter = Boolean.parseBoolean(props.apply(METER_PROPERTY));
    long interval = parseInterval(props.apply(METER_INTERVAL_PROPERTY));
    String expressRaw = props.apply(EXPRESS_PROPERTY);
    boolean express = expressRaw == null || Boolean.parseBoolean(expressRaw.trim());
    String override = props.apply(BUDGET_PROPERTY);
    if (override != null && !override.isBlank()) {
      return new EgressSettings(
          parseOverride(override), "-D" + BUDGET_PROPERTY, meter, interval, express);
    }
    Path config =
        shelleyGenesisFile == null ? null : shelleyGenesisFile.resolveSibling(CONFIG_FILE);
    if (config != null && Files.isReadable(config)) {
      Double fromConfig = readConfigKey(config);
      if (fromConfig != null) {
        return new EgressSettings(
            Math.max(0.0, fromConfig), config + " " + CONFIG_KEY, meter, interval, express);
      }
      return new EgressSettings(
          DEFAULT_BUDGET_MBPS,
          "upstream default (" + config + " has no " + CONFIG_KEY + ")",
          meter,
          interval,
          express);
    }
    return new EgressSettings(
        DEFAULT_BUDGET_MBPS,
        "upstream default (no " + CONFIG_FILE + " beside the shelley genesis)",
        meter,
        interval,
        express);
  }

  /** {@code EgressBudgetMbps} in the node config, or null when absent. Throws when malformed. */
  static Double readConfigKey(Path config) {
    String json;
    try {
      json = Files.readString(config);
    } catch (IOException e) {
      throw new IllegalArgumentException("unreadable " + config + ": " + e.getMessage(), e);
    }
    Object root = DiagnosticsJson.parse(json);
    if (!(root instanceof Map<?, ?> m)) {
      throw new IllegalArgumentException(config + " is not a JSON object");
    }
    Object v = m.get(CONFIG_KEY);
    if (v == null) {
      return null;
    }
    if (!(v instanceof Number n)) {
      throw new IllegalArgumentException(config + ": " + CONFIG_KEY + " is not a number: " + v);
    }
    return n.doubleValue();
  }

  static double parseOverride(String raw) {
    String v = raw.trim().toLowerCase(Locale.ROOT);
    if (v.equals("off") || v.equals("none") || v.equals("unlimited") || v.equals("disabled")) {
      return 0.0;
    }
    double d;
    try {
      d = Double.parseDouble(v);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(
          BUDGET_PROPERTY + " must be Mb/s or off, not '" + raw + "'", e);
    }
    if (!(d >= 0) || Double.isInfinite(d)) {
      throw new IllegalArgumentException(
          BUDGET_PROPERTY + " must be a finite non-negative Mb/s or off, not '" + raw + "'");
    }
    return d;
  }

  static long parseInterval(String raw) {
    if (raw == null || raw.isBlank()) {
      return 60;
    }
    long s = Long.parseLong(raw.trim());
    if (s < 1) {
      throw new IllegalArgumentException(METER_INTERVAL_PROPERTY + " must be >= 1, not " + raw);
    }
    return s;
  }
}
