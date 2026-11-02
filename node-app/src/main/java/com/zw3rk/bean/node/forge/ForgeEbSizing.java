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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * Which rule sizes the endorser blocks this node forges, and why (rc-2026w44).
 *
 * <p><b>The network decides by default.</b> The node configuration ({@code config.json} beside the
 * shelley genesis, or {@code -Dcardano.bean.nodeConfig=<file>}) carries {@code
 * LeiosAdaptiveEndorsements}; cardano-node reads it as: absent, {@code null} or {@code Enabled:
 * false} forges at the protocol capacity; any other object enables the controller, {@code Enabled}
 * defaulting to true and every other field to the consensus default ({@code cardano-node b004fe0c},
 * {@code cardano-node/src/Cardano/Node/Configuration/Leios.hs}). The w44 testnet config enables it
 * ({@code ouroboros-leios 12998e99}, {@code testnet/config/config.json:28-30}).
 *
 * <p><b>Explicit flags win</b>, and say so loudly when they contradict the network:
 *
 * <ul>
 *   <li>{@code -Dcardano.bean.forge.ebAdaptive=upstream}: the upstream controller applies whatever
 *       the network config says. Explicit fixed caps still bind on top (the smaller wins);
 *   <li>{@code -Dcardano.bean.forge.ebAdaptive=apply|shadow|off}: the E35 modes, unchanged. The
 *       upstream controller never applies; when the network enables it, it runs in SHADOW (samples
 *       and logs the scale it would apply);
 *   <li>absent or {@code auto}: the network config decides. When it enables the controller but the
 *       operator set fixed EB caps ({@code ebMaxTxs}, {@code ebMaxClosureBytes}, {@code
 *       ebClosureBytesRange}, {@code ebTxCountRange}), the caps win unchanged and the controller
 *       runs in SHADOW. Without the network key the forge is exactly today's (fixed caps if set,
 *       else the protocol capacity) and E35 observes in shadow.
 * </ul>
 *
 * <p>Shadow, not applied, when flags override: an operator who pinned the EB size asked for that
 * size, and a deploy must not silently change it; the shadow line counts what the network rule
 * would have done (count first, then flip).
 */
public final class ForgeEbSizing {

  private static final System.Logger LOG = System.getLogger(ForgeEbSizing.class.getName());

  /**
   * {@code -Dcardano.bean.nodeConfig=<file>}: the node configuration to read instead of the
   * sibling.
   */
  public static final String NODE_CONFIG_PROPERTY = "cardano.bean.nodeConfig";

  /** The sibling of the shelley genesis read when no property names a file. */
  public static final String NODE_CONFIG_FILE = "config.json";

  /** The node-configuration key (cardano-node {@code POM.hs}). */
  public static final String KEY = "LeiosAdaptiveEndorsements";

  /** The EB-size flags that count as an explicit operator cap. */
  public static final List<String> CAP_PROPERTIES =
      List.of(
          ForgeEbCap.MAX_TXS_PROPERTY,
          ForgeEbCap.MAX_BYTES_PROPERTY,
          ForgeEbSizeRange.RANGE_PROPERTY,
          ForgeEbComposition.COUNT_PROPERTY);

  private ForgeEbSizing() {}

  /**
   * What the node configuration says.
   *
   * @param source the file read, or a note why none was ({@code "none"})
   * @param keyPresent whether {@code LeiosAdaptiveEndorsements} is present (non-null)
   * @param enabled whether it enables the controller
   * @param config the controller constants it sets (defaults where it sets none)
   * @param problem a reason the file or the key could not be used, or null
   */
  public record NetworkConfig(
      String source,
      boolean keyPresent,
      boolean enabled,
      LeiosAdaptiveEndorsements.Config config,
      String problem) {

    /** No node configuration: the controller is off, as cardano-node without the key. */
    public static final NetworkConfig NONE =
        new NetworkConfig("none", false, false, LeiosAdaptiveEndorsements.Config.DEFAULT, null);

    /** The boot-line spelling. */
    public String text() {
      String key = !keyPresent ? "absent" : "Enabled=" + enabled;
      return KEY + " " + key + " (" + source + (problem == null ? "" : "; " + problem) + ")";
    }
  }

  /**
   * Parse a node configuration document. Never throws: a malformed one reads as off with a problem.
   */
  public static NetworkConfig parse(String json, String source) {
    Object root;
    try {
      root = DiagnosticsJson.parse(json);
    } catch (RuntimeException e) {
      return new NetworkConfig(
          source, false, false, LeiosAdaptiveEndorsements.Config.DEFAULT, "unparseable: " + e);
    }
    if (!(root instanceof Map<?, ?> top)) {
      return new NetworkConfig(
          source, false, false, LeiosAdaptiveEndorsements.Config.DEFAULT, "not a JSON object");
    }
    Object section = top.get(KEY);
    if (section == null) {
      return new NetworkConfig(
          source, false, false, LeiosAdaptiveEndorsements.Config.DEFAULT, null);
    }
    if (!(section instanceof Map<?, ?> m)) {
      // cardano-node refuses to start on this; bean forges at the protocol capacity and says why.
      return new NetworkConfig(
          source, true, false, LeiosAdaptiveEndorsements.Config.DEFAULT, KEY + " is not an object");
    }
    Object enabled = m.get("Enabled");
    boolean on = enabled == null || Boolean.TRUE.equals(enabled);
    try {
      return new NetworkConfig(
          source, true, on, LeiosAdaptiveEndorsements.Config.fromSection(m), null);
    } catch (IllegalArgumentException e) {
      return new NetworkConfig(
          source, true, false, LeiosAdaptiveEndorsements.Config.DEFAULT, e.getMessage());
    }
  }

  /**
   * Read the node configuration: {@code -Dcardano.bean.nodeConfig}, else {@code config.json} beside
   * {@code shelleyGenesisFile}. A missing file is {@link NetworkConfig#NONE} (with the path noted).
   */
  public static NetworkConfig readNodeConfig(
      Path shelleyGenesisFile, Function<String, String> props) {
    String named = props.apply(NODE_CONFIG_PROPERTY);
    Path file =
        named != null && !named.isBlank()
            ? Path.of(named.trim())
            : shelleyGenesisFile == null
                ? null
                : shelleyGenesisFile.resolveSibling(NODE_CONFIG_FILE);
    if (file == null) {
      return NetworkConfig.NONE;
    }
    if (!Files.isReadable(file)) {
      return new NetworkConfig(
          file + " not found", false, false, LeiosAdaptiveEndorsements.Config.DEFAULT, null);
    }
    try {
      return parse(Files.readString(file), file.toString());
    } catch (IOException e) {
      return new NetworkConfig(
          file.toString(),
          false,
          false,
          LeiosAdaptiveEndorsements.Config.DEFAULT,
          "unreadable: " + e);
    }
  }

  private static volatile NetworkConfig installed = NetworkConfig.NONE;

  /** Remember the node configuration read at boot (null resets to none). */
  public static void installNetworkConfig(NetworkConfig config) {
    installed = config == null ? NetworkConfig.NONE : config;
    if (config != null && config.problem() != null) {
      LOG.log(System.Logger.Level.WARNING, "📐 eb-sizing: node config " + config.text());
    }
  }

  /** The node configuration read at boot ({@link NetworkConfig#NONE} when none was). */
  public static NetworkConfig networkConfig() {
    return installed;
  }

  /** The explicit EB-size flags set, as {@code name=value}, in {@link #CAP_PROPERTIES} order. */
  public static List<String> explicitCaps(Function<String, String> props) {
    List<String> out = new ArrayList<>();
    for (String p : CAP_PROPERTIES) {
      String v = props.apply(p);
      if (v == null || v.isBlank()) {
        continue;
      }
      String t = v.trim();
      if (t.equals("0")) {
        continue; // ebMaxTxs=0 / ebMaxClosureBytes=0 is the documented "off"
      }
      out.add(p.substring(p.lastIndexOf('.') + 1) + "=" + t);
    }
    return out;
  }

  /** How the upstream controller runs. */
  public enum Upstream {
    /** Not started. */
    OFF,
    /** Samples and logs the scale it would apply; the forge is not scaled. */
    SHADOW,
    /** Its scale is applied to the EB capacity. */
    APPLY;

    public String label() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /**
   * The effective EB sizing.
   *
   * @param upstream how the upstream controller runs
   * @param config its constants (node config, then {@code -D} overrides)
   * @param sizing a short name for the boot line ({@code upstream}, {@code upstream+caps}, {@code
   *     fixed-caps}, {@code e35-apply}, {@code protocol})
   * @param why the reason, for the boot line
   * @param overridesNetwork whether explicit flags override a network config that enables the
   *     controller (the boot line is then a WARNING)
   */
  public record Resolution(
      Upstream upstream,
      LeiosAdaptiveEndorsements.Config config,
      String sizing,
      String why,
      boolean overridesNetwork) {

    /** The boot line. */
    public String bootLine() {
      return "📐 eb-sizing: effective="
          + sizing
          + " upstream="
          + upstream.label()
          + (upstream == Upstream.OFF ? "" : " [" + config.text() + "]")
          + " — "
          + why;
    }
  }

  /**
   * Resolve the effective EB sizing from the {@code ebAdaptive} flag ({@code null} = absent), the
   * node configuration and the explicit cap flags. Pure.
   */
  public static Resolution resolve(
      String ebAdaptive, NetworkConfig net, List<String> caps, Function<String, String> props) {
    String mode = ebAdaptive == null ? "auto" : ebAdaptive.trim().toLowerCase(Locale.ROOT);
    if (mode.isEmpty()) {
      mode = "auto";
    }
    LeiosAdaptiveEndorsements.Config cfg = net.config().withOverrides(props);
    String capText = String.join(" ", caps);
    String netText = "network config " + net.text();
    if (mode.equals("upstream")) {
      String why =
          "-Dcardano.bean.forge.ebAdaptive=upstream forces the upstream controller on ("
              + netText
              + ")";
      if (!caps.isEmpty()) {
        return new Resolution(
            Upstream.APPLY,
            cfg,
            "upstream+caps",
            why + "; the explicit caps [" + capText + "] still bind on top (the smaller wins)",
            false);
      }
      return new Resolution(Upstream.APPLY, cfg, "upstream", why, false);
    }
    if (!mode.equals("auto")) {
      // An E35 mode (apply / shadow / off), exactly as before.
      ForgeEbAdaptive.Mode e35 = ForgeEbAdaptive.Mode.parse(mode);
      String sizing =
          e35 == ForgeEbAdaptive.Mode.APPLY
              ? "e35-apply"
              : caps.isEmpty() ? "protocol" : "fixed-caps";
      String flag = "-Dcardano.bean.forge.ebAdaptive=" + mode;
      if (net.enabled()) {
        return new Resolution(
            Upstream.SHADOW,
            cfg,
            sizing,
            flag
                + " OVERRIDES the "
                + netText
                + ": the upstream controller runs in SHADOW only"
                + (caps.isEmpty() ? "" : "; explicit caps [" + capText + "]"),
            true);
      }
      return new Resolution(
          Upstream.OFF,
          cfg,
          sizing,
          flag + " (" + netText + ")" + (caps.isEmpty() ? "" : "; explicit caps [" + capText + "]"),
          false);
    }
    if (net.enabled()) {
      if (!caps.isEmpty()) {
        return new Resolution(
            Upstream.SHADOW,
            cfg,
            "fixed-caps",
            "explicit EB caps ["
                + capText
                + "] OVERRIDE the "
                + netText
                + ": the forge keeps the caps unchanged and the upstream controller runs in SHADOW"
                + " only (drop the caps, or pass -Dcardano.bean.forge.ebAdaptive=upstream, to"
                + " follow the network)",
            true);
      }
      return new Resolution(Upstream.APPLY, cfg, "upstream", "following the " + netText, false);
    }
    return new Resolution(
        Upstream.OFF,
        cfg,
        caps.isEmpty() ? "protocol" : "fixed-caps",
        netText
            + (caps.isEmpty()
                ? ": forging at the protocol capacity"
                : ": forging under the explicit caps [" + capText + "]"),
        false);
  }
}
