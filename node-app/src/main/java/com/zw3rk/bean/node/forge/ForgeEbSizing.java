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

import com.zw3rk.bean.node.NodeConfigFile;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * Which rule sizes the endorser blocks this node forges, and why (rc-2026w45 controller).
 *
 * <p><b>The network decides whether the controller runs.</b> The node configuration ({@link
 * NodeConfigFile}: {@code --node-config}, {@code -Dcardano.bean.nodeConfig=<file>}, else the
 * {@code config.json} beside the shelley genesis) carries {@code LeiosAdaptiveEndorsements};
 * cardano-node reads it as: absent, {@code null} or {@code Enabled: false} forges at the protocol
 * capacity; any other object enables the controller, {@code Enabled} defaulting to true and every
 * other field to the consensus default ({@code cardano-node b004fe0c}, {@code
 * cardano-node/src/Cardano/Node/Configuration/Leios.hs}). The w44 testnet config enables it
 * ({@code ouroboros-leios 12998e99}, {@code testnet/config/config.json:28-30}). rc-2026w45 reads
 * {@code Enabled}, {@code Decrease}, {@code Increase} and {@code MinScale}; the w44 fields are
 * ignored (logged once).
 *
 * <p><b>Explicit flags win</b>, and say so loudly when they contradict the network:
 *
 * <ul>
 *   <li>{@code -Dcardano.bean.forge.ebAdaptive=upstream}: the upstream controller applies whatever
 *       the network config says. Explicit fixed caps still bind on top (the smaller wins);
 *   <li>{@code -Dcardano.bean.forge.ebAdaptive=apply|shadow|off}: the E35 modes, unchanged. The
 *       upstream controller never applies; when the network enables it, it runs in SHADOW (samples
 *       and logs the scale it would apply);
 *   <li>absent or {@code auto}: the network config decides whether the controller runs, but bean
 *       runs it in SHADOW (samples and logs the scale it would apply, never scales), with a WARNING
 *       boot line. This is a deliberate deviation (count first, then flip): bean hears votes from
 *       far fewer peers than a Haskell node, and a Haskell certificate names only the votes that
 *       first crossed τ, so bean's participation reads low and applying it would forge EBs smaller
 *       than upstream does. With fixed EB caps set ({@code ebMaxTxs}, {@code ebMaxClosureBytes},
 *       {@code ebClosureBytesRange}, {@code ebTxCountRange}) the caps also stay unchanged. Without
 *       the network key the forge is exactly today's (fixed caps if set, else the protocol
 *       capacity) and E35 observes in shadow.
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
  public static final String NODE_CONFIG_PROPERTY = NodeConfigFile.PROPERTY;

  /** The sibling of the shelley genesis read when no property names a file. */
  public static final String NODE_CONFIG_FILE = NodeConfigFile.FILE_NAME;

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
   * Parse a node configuration document ({@link #fromNodeConfig}).
   *
   * @throws IllegalArgumentException for a malformed section (the boot refuses)
   */
  public static NetworkConfig parse(String json, String source) {
    return fromNodeConfig(NodeConfigFile.parse(json, source));
  }

  /**
   * What the node configuration read at boot says.
   *
   * <p>A malformed {@code LeiosAdaptiveEndorsements} section refuses, as cardano-node refuses to
   * start on it: a non-object section, a non-boolean {@code Enabled}, or a field of the wrong type
   * ({@link LeiosAdaptiveEndorsements.Config#fromSection}). A file bean cannot use at all (bean
   * reads JSON only, and owns nothing else in this file; or a named file that is not a readable
   * file) reads as off, with the problem logged as a WARNING. A missing sibling is off, noted in
   * the source.
   *
   * @throws IllegalArgumentException for a malformed section (the boot refuses)
   */
  public static NetworkConfig fromNodeConfig(NodeConfigFile file) {
    if (!file.loaded()) {
      return switch (file.state()) {
        case ABSENT ->
            new NetworkConfig(
                file.source() + " not found",
                false,
                false,
                LeiosAdaptiveEndorsements.Config.DEFAULT,
                null);
        case FAILED ->
            new NetworkConfig(
                file.source(),
                false,
                false,
                LeiosAdaptiveEndorsements.Config.DEFAULT,
                file.problem());
        default -> NetworkConfig.NONE;
      };
    }
    String source = file.source();
    Object section = file.get(KEY);
    if (section == null) {
      return new NetworkConfig(
          source, false, false, LeiosAdaptiveEndorsements.Config.DEFAULT, null);
    }
    if (!(section instanceof Map<?, ?> m)) {
      throw refused(source, KEY + " must be an object, not " + section);
    }
    Object enabled = m.get("Enabled");
    if (enabled != null && !(enabled instanceof Boolean)) {
      throw refused(source, KEY + ".Enabled must be true or false, not " + enabled);
    }
    LeiosAdaptiveEndorsements.Config config;
    try {
      config = LeiosAdaptiveEndorsements.Config.fromSection(m);
    } catch (IllegalArgumentException e) {
      throw refused(source, KEY + "." + e.getMessage());
    }
    logIgnoredKeysOnce(source, LeiosAdaptiveEndorsements.Config.ignoredKeys(m));
    return new NetworkConfig(source, true, enabled == null || (Boolean) enabled, config, null);
  }

  private static final java.util.concurrent.atomic.AtomicBoolean IGNORED_KEYS_LOGGED =
      new java.util.concurrent.atomic.AtomicBoolean();

  private static final java.util.concurrent.atomic.AtomicBoolean IGNORED_OVERRIDES_LOGGED =
      new java.util.concurrent.atomic.AtomicBoolean();

  /**
   * Say once that the w44 fields of the section are ignored: rc-2026w45 reads only {@code
   * Enabled}, {@code Decrease}, {@code Increase} and {@code MinScale} (cardano-node {@code
   * Leios.hs:83-99}).
   */
  private static void logIgnoredKeysOnce(String source, List<String> ignored) {
    if (!ignored.isEmpty() && IGNORED_KEYS_LOGGED.compareAndSet(false, true)) {
      LOG.log(
          System.Logger.Level.WARNING,
          "📐 eb-sizing: node config "
              + source
              + " sets the rc-2026w44 fields "
              + ignored
              + " of "
              + KEY
              + ", which rc-2026w45 no longer reads; ignored (it reads Decrease, Increase and"
              + " MinScale)");
    }
  }

  private static void logIgnoredOverridesOnce(List<String> ignored) {
    if (!ignored.isEmpty() && IGNORED_OVERRIDES_LOGGED.compareAndSet(false, true)) {
      LOG.log(
          System.Logger.Level.WARNING,
          "📐 eb-sizing: the rc-2026w44 overrides "
              + ignored
              + " are ignored (rc-2026w45 reads decrease, increase and minScale)");
    }
  }

  private static IllegalArgumentException refused(String source, String why) {
    return new IllegalArgumentException(
        "node config " + source + ": " + why + " (cardano-node refuses this configuration too)");
  }

  /**
   * Read the node configuration: {@code -Dcardano.bean.nodeConfig}, else {@code config.json} beside
   * {@code shelleyGenesisFile} ({@link NodeConfigFile#locate}, without a {@code --node-config}).
   * The boot reads the file once and uses {@link #fromNodeConfig}.
   *
   * @throws IllegalArgumentException for a malformed section ({@link #fromNodeConfig})
   */
  public static NetworkConfig readNodeConfig(
      Path shelleyGenesisFile, Function<String, String> props) {
    return fromNodeConfig(NodeConfigFile.locate(null, props, shelleyGenesisFile));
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
    logIgnoredOverridesOnce(LeiosAdaptiveEndorsements.Config.ignoredOverrides(props));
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
      // Count first, then flip: bean's participation signal (its own votes plus certificate
      // signers) under-reads what a Haskell node's vote state holds, so applying it would cut EBs
      // well below what upstream forges on the same network. Shadow until the shadow counts agree
      // and the operator opts in.
      return new Resolution(
          Upstream.SHADOW,
          cfg,
          "protocol",
          "the "
              + netText
              + " asks for the upstream controller, but bean runs it in SHADOW only: bean hears"
              + " fewer votes than a Haskell node, so its participation reads low and applying it"
              + " would forge EBs smaller than upstream does. Pass"
              + " -Dcardano.bean.forge.ebAdaptive=upstream to apply it",
          true);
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
