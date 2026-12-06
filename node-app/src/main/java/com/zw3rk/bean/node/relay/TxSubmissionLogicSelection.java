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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.node.NodeConfigFile;
import com.zw3rk.bean.network.protocols.txsubmission2.TxInboundLogic;
import com.zw3rk.bean.network.protocols.txsubmission2.TxInboundV2Policy;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmissionLogicVersion;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Which tx-submission inbound logic this node runs, and from where that came.
 *
 * <p>Precedence: {@code --txsub-logic}, then {@code -Dcardano.bean.txsub.logic}, then the node
 * config's {@code TxSubmissionLogicVersion}, then upstream's default when the key is absent, {@code
 * TxSubmissionLogicV1} (cardano-node {@code b004fe0c} {@code POM.hs:873}). The node config is
 * the one the boot reads once ({@link NodeConfigFile}: {@code --node-config}, else {@code
 * -Dcardano.bean.nodeConfig}, else the {@code config.json} next to {@code --shelley-genesis}, else
 * none). The V2 initial delay is {@code -Dcardano.bean.txsub.initDelay.seconds}, else the config's
 * {@code TxSubmissionInitDelay}, else upstream's 60 s ({@code POM.hs:438-441, 874};
 * ouroboros-network {@code 2f1c154f} {@code Inbound/V2/Types.hs:1164-1165}).
 */
public final class TxSubmissionLogicSelection {

  /** The override property for the logic version. */
  public static final String LOGIC_PROPERTY = "cardano.bean.txsub.logic";

  /** The override property for the V2 initial delay, in seconds. */
  public static final String INIT_DELAY_PROPERTY = "cardano.bean.txsub.initDelay.seconds";

  /** cardano-node's config key for the initial delay, in seconds. */
  public static final String INIT_DELAY_KEY = "TxSubmissionInitDelay";

  private static final System.Logger LOG =
      System.getLogger(TxSubmissionLogicSelection.class.getName());

  private TxSubmissionLogicSelection() {}

  /** The selection and its provenance. */
  public record Selection(
      TxSubmissionLogicVersion version,
      String versionSource,
      double initDelaySeconds,
      String initDelaySource) {

    /** The boot line. */
    public String logLine() {
      return "📨 tx-submission inbound logic: "
          + version.configValue()
          + " (source: "
          + versionSource
          + ")"
          + (version == TxSubmissionLogicVersion.V2
              ? " maxNumTxIdsToRequest="
                  + TxInboundV2Policy.defaults().maxNumTxIdsToRequest()
                  + " initDelay="
                  + initDelaySeconds
                  + "s (source: "
                  + initDelaySource
                  + ") pipeline="
                  + Boolean.getBoolean("cardano.bean.txsub2.ingest.pipeline")
              : "");
    }
  }

  /**
   * The node config file to read: {@code explicit}, else the {@code config.json} next to {@code
   * shelleyGenesis} when it exists ({@link NodeConfigFile#sibling}).
   */
  public static Optional<Path> nodeConfigFile(Path explicit, Path shelleyGenesis) {
    if (explicit != null) {
      return Optional.of(explicit);
    }
    Path sibling = NodeConfigFile.sibling(shelleyGenesis);
    if (sibling != null && Files.isRegularFile(sibling)) {
      return Optional.of(sibling);
    }
    return Optional.empty();
  }

  /**
   * Resolve the selection. Pure but for reading {@code configFile}.
   *
   * @param cliValue {@code --txsub-logic}, or {@code null}
   * @param propertyValue {@code -Dcardano.bean.txsub.logic}, or {@code null}
   * @param initDelayProperty {@code -Dcardano.bean.txsub.initDelay.seconds}, or {@code null}
   * @param configFile the node config, if any
   * @throws IllegalArgumentException when the config cannot be read or is not a JSON object, for an
   *     unknown version or a malformed delay
   */
  public static Selection resolve(
      String cliValue, String propertyValue, String initDelayProperty, Optional<Path> configFile) {
    return resolve(
        cliValue,
        propertyValue,
        initDelayProperty,
        configFile.map(p -> NodeConfigFile.read(p, null)).orElse(NodeConfigFile.NONE));
  }

  /**
   * Resolve the selection from the node configuration read at boot. Pure.
   *
   * @param nodeConfig the node configuration ({@link NodeConfigFile#locate})
   * @throws IllegalArgumentException when the config could not be used ({@link
   *     NodeConfigFile#requireUsable}), for an unknown version or a malformed delay
   */
  public static Selection resolve(
      String cliValue, String propertyValue, String initDelayProperty, NodeConfigFile nodeConfig) {
    boolean present = nodeConfig.requireUsable().loaded();
    Map<?, ?> config = nodeConfig.keys();
    String where = present ? "node config " + nodeConfig.source() : "";
    // upstream parses the key with (.:?) into its enum: null is "absent", any other non-string
    // fails the config and the node refuses to start (POM.hs:437)
    Object configured = config.get(TxSubmissionLogicVersion.CONFIG_KEY);
    if (configured != null && !(configured instanceof String)) {
      throw new IllegalArgumentException(
          where
              + ": "
              + TxSubmissionLogicVersion.CONFIG_KEY
              + " must be a string (TxSubmissionLogicV1 or TxSubmissionLogicV2), got "
              + configured);
    }
    Object delayValue = config.get(INIT_DELAY_KEY);
    if (delayValue != null && !(delayValue instanceof Number)) {
      throw new IllegalArgumentException(
          where + ": " + INIT_DELAY_KEY + " must be a number of seconds, got " + delayValue);
    }
    TxSubmissionLogicVersion version;
    String versionSource;
    if (cliValue != null) {
      version = TxSubmissionLogicVersion.parse(cliValue);
      versionSource = "--txsub-logic";
    } else if (propertyValue != null) {
      version = TxSubmissionLogicVersion.parse(propertyValue);
      versionSource = "-D" + LOGIC_PROPERTY;
    } else if (config.get(TxSubmissionLogicVersion.CONFIG_KEY) instanceof String v) {
      version = TxSubmissionLogicVersion.parse(v);
      versionSource = where + " " + TxSubmissionLogicVersion.CONFIG_KEY;
    } else {
      version = TxSubmissionLogicVersion.UPSTREAM_DEFAULT;
      versionSource =
          "upstream default, key absent" + (present ? " in " + where : ", no node config");
    }
    double delay = TxInboundV2Policy.defaults().initDelayNanos() / 1e9;
    String delaySource = "upstream default";
    if (initDelayProperty != null) {
      delay = Double.parseDouble(initDelayProperty.trim());
      delaySource = "-D" + INIT_DELAY_PROPERTY;
    } else if (config.get(INIT_DELAY_KEY) instanceof Number n) {
      delay = n.doubleValue();
      delaySource = where + " " + INIT_DELAY_KEY;
      // CN42: cardano-node's config parser accepts a negative TxSubmissionInitDelay (POM.hs:421,
      // `TxSubmissionInitDelay (-5s)`), and a negative delay waits zero. Boot like upstream: clamp
      // to 0 (NaN / infinity stay refused below). The -D override is a bean-only knob and keeps
      // its strict range.
      if (delay < 0 && !Double.isInfinite(delay)) {
        LOG.log(
            System.Logger.Level.WARNING,
            "TxSubmissionInitDelay " + delay + " s in " + where + " is negative: treated as 0 s");
        delay = 0.0;
      }
    }
    if (!(delay >= 0) || Double.isInfinite(delay)) {
      throw new IllegalArgumentException("TxSubmissionInitDelay must be >= 0 s, got " + delay);
    }
    return new Selection(version, versionSource, delay, delaySource);
  }

  /**
   * Whether a responder's peer label names a local root: an outbound label {@code "out host:port"}
   * whose address is one of {@code roots} ({@code host:port}, compared case-insensitively).
   */
  public static Predicate<String> localRoots(Collection<String> roots) {
    Set<String> set = new HashSet<>();
    for (String r : roots) {
      if (r != null && !r.isBlank()) {
        String root = r.trim();
        int c = root.lastIndexOf(':');
        if (root.startsWith("[") && c > 0 && root.charAt(c - 1) == ']') {
          // a bracketed IPv6 --relay: the dialler labels the bearer without the brackets
          root = root.substring(1, c - 1) + root.substring(c);
        }
        set.add(root.toLowerCase(Locale.ROOT));
      }
    }
    return label -> {
      if (label == null) {
        return false;
      }
      String l = label.trim();
      if (l.startsWith("out ")) {
        l = l.substring("out ".length());
      } else if (l.startsWith("outbound:")) {
        l = l.substring("outbound:".length());
      }
      return set.contains(l.toLowerCase(Locale.ROOT));
    };
  }

  /**
   * Find the node config ({@code nodeConfig}, else the {@code config.json} next to {@code
   * shelleyGenesis}), then {@link #install(String, NodeConfigFile, Collection)}.
   */
  public static Selection install(
      String cliValue, Path nodeConfig, Path shelleyGenesis, Collection<String> localRoots) {
    return install(
        cliValue, NodeConfigFile.locate(nodeConfig, k -> null, shelleyGenesis), localRoots);
  }

  /**
   * Resolve, install the logic process-wide ({@link TxInboundLogic#install}) and log the boot line.
   *
   * @param nodeConfig the node configuration read at boot
   * @param localRoots the configured roots ({@code --peers}, {@code --target}, {@code --relay}),
   *     {@code host:port}
   */
  public static Selection install(
      String cliValue, NodeConfigFile nodeConfig, Collection<String> localRoots) {
    Selection s =
        resolve(
            cliValue,
            System.getProperty(LOGIC_PROPERTY),
            System.getProperty(INIT_DELAY_PROPERTY),
            nodeConfig);
    TxInboundV2Policy policy =
        TxInboundV2Policy.defaults()
            .withInitDelayNanos((long) Math.round(s.initDelaySeconds() * 1e9));
    TxInboundLogic.install(TxInboundLogic.of(s.version(), policy, localRoots(localRoots)));
    LOG.log(System.Logger.Level.WARNING, s.logLine());
    return s;
  }
}
