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

import com.zw3rk.bean.node.FullNodeMain;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Launcher entry point for the workbench-substitution boot smoke (step 0).
 *
 * <p>Usage: {@code WbBootDryRunMain --genesis-dir <dir> --keys-dir <dir> --peers
 * <host:port,...> --listen <port> --socket <path> --network <name> [--leios] [--db-dir <dir>]
 * [--boot]}. {@code --keys-dir} may be omitted for relay/follower mode.
 *
 * <p>Without {@code --boot} this only resolves and validates: it prints the {@code FullNodeMain}
 * argv and the findings, and exits 0 when the argv is plausible (no findings), 1 on warnings,
 * 2 on errors. With {@code --boot} it attempts a <em>real</em> boot — but only when the
 * dry-run reports argv-plausible (a usable devnet genesis plus complete pool keys in the
 * tree); otherwise it reports BLOCKED with the exact missing inputs and boots nothing. A real
 * boot enters the blocking follow loop via {@link FullNodeMain#main}, so it never returns
 * while the node runs.
 */
public final class WbBootDryRunMain {

  private WbBootDryRunMain() {}

  public static void main(String[] args) {
    WbBootDryRun.Inputs inputs;
    boolean boot;
    try {
      inputs = parse(args);
      boot = List.of(args).contains("--boot");
    } catch (IllegalArgumentException e) {
      System.err.println("usage: WbBootDryRunMain --genesis-dir <dir> [--keys-dir <dir>]"
          + " --peers <host:port,...> --listen <port> --socket <path> --network <name>"
          + " [--leios] [--db-dir <dir>] [--boot]");
      System.err.println("error: " + e.getMessage());
      System.exit(2);
      return;
    }
    WbBootDryRun.Report report = WbBootDryRun.dryRun(inputs);
    System.out.println("resolved FullNodeMain argv:");
    if (report.argv().isEmpty()) {
      System.out.println("  (none — errors block argv emission)");
    } else {
      System.out.println("  " + String.join(" ", report.argv()));
    }
    for (String warning : report.warnings()) {
      System.out.println("WARN: " + warning);
    }
    for (String error : report.errors()) {
      System.out.println("ERROR: " + error);
    }
    if (!boot) {
      System.out.println(report.argvPlausible() ? "DRY-RUN OK (argv-plausible)"
          : "DRY-RUN NOT PLAUSIBLE (real boot would be refused)");
      System.exit(report.errors().isEmpty() ? (report.warnings().isEmpty() ? 0 : 1) : 2);
      return;
    }
    if (!report.argvPlausible()) {
      System.out.println("BLOCKED — real boot refused; missing inputs:");
      for (String error : report.errors()) {
        System.out.println("  missing: " + error);
      }
      for (String warning : report.warnings()) {
        System.out.println("  missing: " + warning);
      }
      System.exit(report.errors().isEmpty() ? 1 : 2);
      return;
    }
    try {
      FullNodeMain.main(report.argv().toArray(new String[0]));
    } catch (Exception e) {
      System.err.println("boot failed: " + e);
      System.exit(1);
    }
  }

  static WbBootDryRun.Inputs parse(String[] args) {
    Path genesisDir = null;
    Path keysDir = null;
    List<String> peers = new ArrayList<>();
    int listenPort = -1;
    Path socketPath = null;
    String network = null;
    boolean leios = false;
    Path dbDir = null;
    Path nodeConfig = null;
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--genesis-dir" -> genesisDir = Path.of(next(args, i++));
        case "--keys-dir" -> keysDir = Path.of(next(args, i++));
        case "--peers" -> peers = parsePeers(next(args, i++));
        case "--listen" -> listenPort = Integer.parseInt(next(args, i++));
        case "--socket" -> socketPath = Path.of(next(args, i++));
        case "--network" -> network = next(args, i++);
        case "--leios" -> leios = true;
        case "--db-dir" -> dbDir = Path.of(next(args, i++));
        case "--node-config" -> nodeConfig = Path.of(next(args, i++));
        case "--boot" -> {
          // Handled by the caller; accepted here so parse does not reject it.
        }
        default -> throw new IllegalArgumentException("unknown flag: " + args[i]);
      }
    }
    if (genesisDir == null) {
      throw new IllegalArgumentException("--genesis-dir is required");
    }
    if (listenPort < 0) {
      throw new IllegalArgumentException("--listen is required");
    }
    if (socketPath == null) {
      throw new IllegalArgumentException("--socket is required");
    }
    if (network == null) {
      throw new IllegalArgumentException("--network is required");
    }
    return new WbBootDryRun.Inputs(
        genesisDir,
        keysDir,
        List.copyOf(peers),
        listenPort,
        socketPath,
        network,
        leios,
        dbDir,
        nodeConfig);
  }

  /** The comma-separated peers; a blank entry (empty value, {@code a,,b}) is refused (AD127). */
  private static List<String> parsePeers(String value) {
    String[] parts = value.split(",", -1);
    for (String part : parts) {
      if (part.isBlank()) {
        throw new IllegalArgumentException("--peers has a blank entry: \"" + value + "\"");
      }
    }
    return List.of(parts);
  }

  private static String next(String[] args, int i) {
    if (i + 1 >= args.length) {
      throw new IllegalArgumentException(args[i] + " needs a value");
    }
    return args[i + 1];
  }
}
