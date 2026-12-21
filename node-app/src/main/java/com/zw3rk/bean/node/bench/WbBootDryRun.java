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
package com.zw3rk.bean.node.bench;

import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.genesis.BirthEra;
import com.zw3rk.bean.node.genesis.ConwayGenesis;
import com.zw3rk.bean.node.genesis.DijkstraGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesisInjection;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Workbench-substitution boot smoke (step 0): translate workbench-style inputs into the resolved
 * {@code FullNodeMain} argv, and validate the genesis layout the real boot would read.
 *
 * <p>The translation is pure and side-effect free except for reading the genesis files it
 * validates: {@link #dryRun} never starts the node, opens no socket, and creates no directories
 * (unlike the real {@code BootConfigStage}, which creates the db dir and the socket parent).
 *
 * <p>Fail-closed posture: anything the real boot requires but this check cannot confirm is an error
 * that suppresses the argv (no argv is emitted while {@link Report#errors} is non-empty). Anything
 * suspicious but tolerated by the real boot is a warning; warnings still emit the argv but clear
 * {@link Report#argvPlausible}, so a {@code --boot} launch must not proceed.
 */
public final class WbBootDryRun {

  private WbBootDryRun() {}

  /**
   * Workbench-style launch inputs. {@code keysDir} is the parent of the per-pool key directories
   * (each holding {@code kes.skey} / {@code vrf.skey} / {@code opcert.cert}, see {@code
   * PoolKeys.loadFrom}); null selects relay/follower mode (no {@code --producer}). {@code dbDir}
   * null keeps the node's historical {@code db/&lt;network&gt;} default. {@code nodeConfig} is the
   * node configuration file carrying the {@code Test*HardForkAtEpoch} schedule (null: the legacy
   * rule judges the shelley genesis major alone).
   */
  public record Inputs(
      Path genesisDir,
      Path keysDir,
      List<String> peers,
      int listenPort,
      Path socketPath,
      String network,
      boolean leios,
      Path dbDir,
      Path nodeConfig,
      // Peras Wave P0: --peras (default off). Like --leios, it requires the Dijkstra sibling
      // (fail-closed error here, suppressing the argv); the emitted argv carries --peras.
      boolean peras) {

    /** The pre-Peras constructor: {@code peras} off. Kept intact for existing launchers. */
    public Inputs(
        Path genesisDir,
        Path keysDir,
        List<String> peers,
        int listenPort,
        Path socketPath,
        String network,
        boolean leios,
        Path dbDir,
        Path nodeConfig) {
      this(genesisDir, keysDir, peers, listenPort, socketPath, network, leios, dbDir, nodeConfig,
          false);
    }
  }

  /**
   * The dry-run outcome: the resolved argv (empty when errors block it), and the findings.
   *
   * <p>{@code argvPlausible} (no errors and no warnings) is deliberately NOT named {@code
   * bootable}: the check is heuristic — it never opens a socket, binds a port, or resolves the
   * network, so it cannot promise {@code FullNodeMain.main(argv)} would actually boot. It only says
   * the argv is plausible and no finding blocks a {@code --boot} launch. The real resolve semantics
   * live in {@code BootConfigStage}/{@code NetworkTarget} and are pinned by the shim selftest
   * ({@code scripts/cardano-node-compat/selftest.sh}), which always emits {@code --target}: {@code
   * peerless:<genesis-magic>} when peerless, else the first peer as {@code host:port:magic}. This
   * dry-run's own peered argv omits {@code --target} and relies on the genesis-magic fallback while
   * following {@code --peers}; that shape is pinned by the dry-run contract tests, not by the shim
   * selftest. Note the asymmetry: a keyless peered dry-run still reports plausible here (heuristic
   * only), while the shim refuses the same shape up front and a real boot of it fails closed at the
   * multi-peer seed guard — relay roles belong on cardano-node (see the Role policy in {@code
   * lode/runbooks/wb-boot-smoke.md}).
   */
  public record Report(
      List<String> argv, List<String> errors, List<String> warnings, boolean argvPlausible) {}

  /** Resolve {@code inputs} to the {@code FullNodeMain} argv, validating the genesis layout. */
  public static Report dryRun(Inputs inputs) {
    List<String> errors = new ArrayList<>();
    List<String> warnings = new ArrayList<>();

    if (inputs.network() == null || inputs.network().isBlank()) {
      errors.add("network name is blank — the node needs --network (e.g. devnet)");
    }
    if (inputs.listenPort() < 1 || inputs.listenPort() > 65535) {
      errors.add("listen port out of range: " + inputs.listenPort());
    }
    if (inputs.socketPath() == null) {
      errors.add("socket path is missing — the node needs --socket");
    }
    if (inputs.genesisDir() == null) {
      errors.add("genesis dir is missing");
    }

    Path shelleyFile =
        inputs.genesisDir() == null ? null : inputs.genesisDir().resolve("shelley-genesis.json");
    ShelleyGenesis shelley = null;
    if (shelleyFile != null) {
      if (!Files.isRegularFile(shelleyFile)) {
        errors.add("shelley genesis absent: " + shelleyFile + " is not a regular file");
      } else {
        String json;
        try {
          json = Files.readString(shelleyFile);
        } catch (IOException e) {
          errors.add("shelley genesis unreadable: " + shelleyFile + " (" + e + ")");
          json = null;
        }
        if (json != null) {
          try {
            shelley = ShelleyGenesis.parse(json);
          } catch (RuntimeException e) {
            errors.add("shelley genesis unparsable: " + shelleyFile + " (" + e.getMessage() + ")");
          }
          if (shelley == null) {
            // Parse failed above; the staking/era checks below need the parsed form, so they
            // are unreachable — but the injection layout check still runs on the raw JSON so a
            // layout problem is reported as its own finding rather than masked by the parse
            // failure.
          }
          checkStakingLayout(json, warnings, errors);
        }
      }
      checkConwaySibling(shelleyFile, warnings, errors);
      if (inputs.leios() || inputs.peras()) {
        // Fail-closed, mirroring --leios/--peras and BootConfigStage.requirePerasGenesis:
        // without the Dijkstra sibling the real boot refuses, so the dry-run suppresses the
        // argv. Reported once even when both flags are passed (no duplicate errors).
        String flag =
            inputs.leios() && inputs.peras()
                ? "--leios and --peras"
                : inputs.leios() ? "--leios" : "--peras";
        checkDijkstraSibling(shelleyFile, errors, flag);
      }
    }
    if (shelley != null) {
      checkEraAtEpochZero(
          shelley, inputs.leios(), shelleyFile, inputs.nodeConfig(), warnings, errors);
    }

    List<Path> poolDirs = resolvePoolDirs(inputs.keysDir(), errors);

    List<String> argv = new ArrayList<>();
    if (errors.isEmpty()) {
      argv.add("--network");
      argv.add(inputs.network().trim());
      argv.add("--shelley-genesis");
      argv.add(shelleyFile.toString());
      argv.add("--socket");
      argv.add(inputs.socketPath().toString());
      argv.add("--listen");
      argv.add(Integer.toString(inputs.listenPort()));
      if (!inputs.peers().isEmpty()) {
        argv.add("--peers");
        argv.add(String.join(",", inputs.peers()));
      } else if (shelley != null) {
        // Peerless (no --peers): carry the genesis magic as an explicit magic-only target, so the
        // emitted argv boots instead of throwing unknown-network in BootConfigStage (a null shelley
        // always coincides with errors above, which suppress the argv anyway).
        argv.add("--target");
        argv.add("peerless:" + shelley.networkMagic());
      }
      if (!poolDirs.isEmpty()) {
        argv.add("--pool-keys");
        argv.add(poolDirs.stream().map(Path::toString).reduce((a, b) -> a + "," + b).orElse(""));
        argv.add("--producer");
      }
      if (inputs.leios()) {
        argv.add("--leios");
      }
      if (inputs.peras()) {
        argv.add("--peras");
      }
      if (inputs.dbDir() != null) {
        argv.add("--db-dir");
        argv.add(inputs.dbDir().toString());
      }
    }
    boolean argvPlausible = errors.isEmpty() && warnings.isEmpty();
    return new Report(List.copyOf(argv), List.copyOf(errors), List.copyOf(warnings), argvPlausible);
  }

  /**
   * Conway-sibling check: {@code BootConfigStage} resolves the governance seed from {@code
   * conway-genesis.json} beside the shelley genesis (the musashi / {@code create-testnet-data}
   * convention). Absent only warns: {@code GovernanceBoot.loadConwayGenesis} treats an absent
   * sibling as {@code Optional.empty()} (governance seed unseeded, proposal-deposit tracking off)
   * and boots anyway — this check mirrors that, warning rather than blocking, so the dry-run never
   * refuses an argv the real boot would accept. Present-but-unparsable likewise warns, mirroring
   * {@code loadConwayGenesis}, which logs and continues with tracking disabled.
   */
  static void checkConwaySibling(Path shelleyFile, List<String> warnings, List<String> errors) {
    Path sibling = shelleyFile.resolveSibling(ConwayGenesis.FILE_NAME);
    if (!Files.isReadable(sibling)) {
      warnings.add(
          "conway sibling absent: "
              + sibling
              + " is not readable beside the shelley "
              + "genesis (governance seed unseeded; the node boots with proposal-deposit "
              + "tracking off)");
      return;
    }
    try {
      ConwayGenesis.readSibling(shelleyFile);
    } catch (IOException | RuntimeException e) {
      warnings.add(
          "conway sibling unparsable: "
              + sibling
              + " ("
              + e.getMessage()
              + ") — the node would boot with proposal-deposit tracking off");
    }
  }

  /**
   * Dijkstra-sibling check, only under {@code --leios} or {@code --peras} (Wave P0): {@code
   * BootConfigStage} refuses either boot without {@code dijkstra-genesis.json} beside the shelley
   * genesis.
   */
  static void checkDijkstraSibling(Path shelleyFile, List<String> errors, String flag) {
    Path sibling = shelleyFile.resolveSibling(DijkstraGenesis.FILE_NAME);
    if (!Files.isReadable(sibling)) {
      errors.add(
          flag
              + " requires dijkstra-genesis.json beside the shelley genesis: "
              + sibling
              + " is not readable");
    }
  }

  /**
   * Staking-layout check: pools registered with no funding behind them (a staking-only genesis)
   * seed an empty σ distribution — every pool leads nothing. The real boot accepts it (an empty
   * distribution is valid), so this warns rather than blocks.
   */
  static void checkStakingLayout(String shelleyJson, List<String> warnings, List<String> errors) {
    ShelleyGenesisInjection injection;
    try {
      injection = ShelleyGenesisInjection.parse(shelleyJson);
    } catch (RuntimeException e) {
      errors.add(
          "genesis matches neither the legacy staking layout nor the extraConfig "
              + "injection layout ("
              + e.getMessage()
              + ") — refusing fail-closed");
      return;
    }
    if (!injection.stakePoolVrfKeyHashes().isEmpty() && injection.initialFunds().isEmpty()) {
      warnings.add(
          "staking-only genesis: "
              + injection.stakePoolVrfKeyHashes().size()
              + " pool(s) registered but initialFunds is empty — genesis σ is zero, no pool leads");
    }
  }

  /**
   * Era-at-epoch-zero guard. This launcher only boots devnets <em>born</em> in the running era
   * (Conway, or Dijkstra under {@code --leios}). The birth era comes from the node config's {@code
   * Test*HardForkAtEpoch} schedule ({@code nodeConfigFile}, else the {@code
   * cardano.bean.nodeConfig} property, else the {@code config.json} sibling) judged against the
   * genesis major ({@link BirthEra} — the same rule the wrapper and the real boot enforce); with no
   * schedule the legacy rule judges the genesis major alone. A combination the boot cannot model is
   * an error; a Dijkstra birth without {@code --leios} warns (per {@link Era}, a chain enacting
   * major 12 halts the follow of a Conway-ceiling node — the wrapper passes {@code --leios} for
   * it).
   */
  static void checkEraAtEpochZero(
      ShelleyGenesis shelley,
      boolean leios,
      Path shelleyGenesisFile,
      Path nodeConfigFile,
      List<String> warnings,
      List<String> errors) {
    com.zw3rk.bean.node.NodeConfigFile nodeConfig =
        com.zw3rk.bean.node.NodeConfigFile.locate(
            nodeConfigFile, System::getProperty, shelleyGenesisFile);
    BirthEra.Verdict birth =
        BirthEra.infer(nodeConfig.loaded() ? nodeConfig.keys() : null, shelley.protocolMajor());
    if (birth.birth().isEmpty()) {
      if (birth.malformed()) {
        errors.add("birth era: " + birth.refusal());
        return;
      }
      warnings.add("birth era: " + birth.refusal());
      return;
    }
    Era e = birth.birth().get();
    if (e == Era.DIJKSTRA && !leios) {
      warnings.add(
          "era not at epoch 0 for this flag set: the schedule is born in Dijkstra but "
              + "--leios is off — the node would run a Conway ceiling and halt at the fork");
    }
  }

  /**
   * Resolve the workbench keys dir to per-pool key directories. Each entry is loaded by the real
   * boot via {@code PoolKeys.loadForForging}, which requires {@code kes.skey}, {@code vrf.skey} and
   * {@code opcert.cert} ({@code vrf.vkey} / {@code cold.vkey} are derived when absent). A null keys
   * dir selects relay/follower mode (no producer flags).
   */
  static List<Path> resolvePoolDirs(Path keysDir, List<String> errors) {
    if (keysDir == null) {
      return List.of();
    }
    if (!Files.isDirectory(keysDir)) {
      errors.add("keys dir absent: " + keysDir + " is not a directory");
      return List.of();
    }
    if (Files.isRegularFile(keysDir.resolve("opcert.cert"))) {
      checkPoolSecrets(keysDir, errors);
      return errors.isEmpty() ? List.of(keysDir) : List.of();
    }
    List<Path> pools = new ArrayList<>();
    try (Stream<Path> children = Files.list(keysDir)) {
      for (Path child : children.sorted(Comparator.comparing(Path::toString)).toList()) {
        if (Files.isDirectory(child)) {
          checkPoolSecrets(child, errors);
          pools.add(child);
        }
      }
    } catch (IOException e) {
      errors.add("keys dir unreadable: " + keysDir + " (" + e + ")");
      return List.of();
    }
    if (pools.isEmpty() && errors.isEmpty()) {
      errors.add("keys dir holds no pool subdirectories: " + keysDir);
    }
    return errors.isEmpty() ? List.copyOf(pools) : List.of();
  }

  /** Require the three secrets {@code PoolKeys.loadFrom} refuses to boot without. */
  static void checkPoolSecrets(Path poolDir, List<String> errors) {
    for (String secret : List.of("kes.skey", "vrf.skey", "opcert.cert")) {
      if (!Files.isRegularFile(poolDir.resolve(secret))) {
        errors.add(
            "pool keys incomplete: "
                + poolDir.resolve(secret)
                + " is missing (kes.skey, vrf.skey and opcert.cert are all required)");
      }
    }
  }
}
