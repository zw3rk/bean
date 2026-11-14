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

import com.zw3rk.bean.network.mux.EgressScheduling;
import com.zw3rk.bean.node.NodeConfigFile;
import java.nio.file.Path;
import java.util.Locale;
import java.util.function.UnaryOperator;

/**
 * The effective N2N egress settings, resolved once at boot.
 *
 * <p>The budget follows the network's published node config, as a w44 cardano-node does: {@code
 * EgressBudgetMbps} from the node config ({@link NodeConfigFile}: {@code --node-config}, {@code
 * -Dcardano.bean.nodeConfig}, else the {@code config.json} beside {@code --shelley-genesis}, where
 * the supervisor installs the pinned set); when the key is absent, upstream's node default of 250
 * Mb/s, which applies even without the key ({@code
 * cardano-node/src/Cardano/Node/Configuration/POM.hs:828} at {@code b004fe0c}); a value {@code <=
 * 0} turns scheduled egress off, as upstream ({@code
 * cardano-node/src/Cardano/Node/Run.hs:1078-1086}). {@value #BUDGET_PROPERTY} overrides all of it:
 * a number of Mb/s, or {@code off} / {@code 0} for unscheduled egress, today's behaviour. A node
 * config bean cannot use, or a non-number key, refuses boot unless the override is set.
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
        "egress scheduling %s (budget %s from %s; localRootExpress=%s; meter=%s; per-bearer %s,"
            + " -D%s)",
        scheduled() ? "ON" : "OFF (unscheduled, every write unthrottled)",
        scheduled() ? String.format(Locale.ROOT, "%.1f Mb/s", budgetMbps) : "none",
        source,
        localRootExpress,
        meter ? "every " + meterIntervalSeconds + " s" : "off",
        EgressScheduling.configured().propertyValue(),
        EgressScheduling.PROPERTY);
  }

  /**
   * Resolve from the live system properties and the node configuration read at boot ({@link
   * NodeConfigFile}).
   */
  public static EgressSettings resolve(NodeConfigFile nodeConfig) {
    return resolve(nodeConfig, System::getProperty);
  }

  /**
   * Resolve with an explicit property lookup, finding the node configuration as the boot does
   * ({@code -Dcardano.bean.nodeConfig}, else the {@code config.json} beside {@code
   * shelleyGenesisFile}).
   */
  public static EgressSettings resolve(Path shelleyGenesisFile, UnaryOperator<String> props) {
    return resolve(NodeConfigFile.locate(null, props, shelleyGenesisFile), props);
  }

  /**
   * Resolve with an explicit property lookup (the testable form). With the override set the node
   * configuration is not consulted, so a config bean cannot use does not refuse an override.
   *
   * @throws IllegalArgumentException for a malformed override, a node configuration that could not
   *     be used, or a non-number {@value #CONFIG_KEY}
   */
  public static EgressSettings resolve(NodeConfigFile nodeConfig, UnaryOperator<String> props) {
    // HC59: a malformed per-bearer scheduling override refuses boot here, like a malformed budget;
    // each Mux reads the (then valid) property when it is built (EgressScheduling.configured).
    EgressScheduling.parse(props.apply(EgressScheduling.PROPERTY));
    boolean meter = Boolean.parseBoolean(props.apply(METER_PROPERTY));
    long interval = parseInterval(props.apply(METER_INTERVAL_PROPERTY));
    String expressRaw = props.apply(EXPRESS_PROPERTY);
    boolean express = expressRaw == null || Boolean.parseBoolean(expressRaw.trim());
    String override = props.apply(BUDGET_PROPERTY);
    if (override != null && !override.isBlank()) {
      return new EgressSettings(
          parseOverride(override), "-D" + BUDGET_PROPERTY, meter, interval, express);
    }
    if (nodeConfig.requireUsable().loaded()) {
      Double fromConfig = readConfigKey(nodeConfig);
      if (fromConfig != null) {
        return new EgressSettings(
            Math.max(0.0, fromConfig),
            nodeConfig.source() + " " + CONFIG_KEY,
            meter,
            interval,
            express);
      }
      return new EgressSettings(
          DEFAULT_BUDGET_MBPS,
          "upstream default (" + nodeConfig.source() + " has no " + CONFIG_KEY + ")",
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
  static Double readConfigKey(NodeConfigFile config) {
    Object v = config.get(CONFIG_KEY);
    if (v == null) {
      return null;
    }
    if (!(v instanceof Number n)) {
      throw new IllegalArgumentException(
          config.source() + ": " + CONFIG_KEY + " is not a number: " + v);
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
