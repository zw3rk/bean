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
package com.zw3rk.bean.node.tools;

import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Installed command dispatcher for Bitgongjakso's standalone node operator utilities. */
public final class NodeOpsToolsMain {

  @FunctionalInterface
  interface Command {
    void run(String[] args) throws Exception;
  }

  private NodeOpsToolsMain() {}

  public static void main(String[] args) throws Exception {
    int status = run(args, commands(), System.out, System.err);
    if (status != 0) {
      System.exit(status);
    }
  }

  static Map<String, Command> commands() {
    Map<String, Command> commands = new LinkedHashMap<>();
    commands.put("follow-stall", main("com.zw3rk.bean.node.FollowStallProbeMain"));
    commands.put("utxo-health", main("com.zw3rk.bean.node.UtxoHealthMain"));
    commands.put("block-capture", main("com.zw3rk.bean.node.leios.BlockCaptureMain"));
    commands.put("leios-keygen", main("com.zw3rk.bean.node.leios.LeiosKeyGenMain"));
    commands.put("vote-misses", main("com.zw3rk.bean.node.leios.VoteMissReport"));
    commands.put(
        "staking-capture",
        main("com.zw3rk.bean.node.localclient.StakingQueryCaptureMain"));
    commands.put(
        "eta-schedule", main("com.zw3rk.bean.node.replay.EtaScheduleProbeMain"));
    commands.put(
        "genesis-ratify-compare",
        main("com.zw3rk.bean.node.replay.GenesisRatifyCompareMain"));
    commands.put("discover-peers", main("com.zw3rk.bean.node.sync.PeerDiscoveryMain"));
    commands.put("eta-continue", main("com.zw3rk.bean.node.replay.EtaContinueMain"));
    return Collections.unmodifiableMap(commands);
  }

  static int run(
      String[] args, Map<String, Command> commands, PrintStream out, PrintStream err)
      throws Exception {
    if (args.length == 1 && ("--help".equals(args[0]) || "-h".equals(args[0]))) {
      printHelp(out, commands);
      return 0;
    }
    if (args.length == 0) {
      err.println("node-ops-tools: missing command");
      printHelp(err, commands);
      return 2;
    }
    Command command = commands.get(args[0]);
    if (command == null) {
      err.println("node-ops-tools: unknown command: " + args[0]);
      printHelp(err, commands);
      return 2;
    }
    command.run(Arrays.copyOfRange(args, 1, args.length));
    return 0;
  }

  private static void printHelp(PrintStream out, Map<String, Command> commands) {
    out.println("usage: node-ops-tools <command> [args]");
    out.println("commands:");
    commands.keySet().forEach(command -> out.println("  " + command));
  }

  private static Command main(String className) {
    return args -> {
      Method entrypoint = Class.forName(className).getMethod("main", String[].class);
      try {
        entrypoint.invoke(null, (Object) args);
      } catch (InvocationTargetException e) {
        Throwable cause = e.getCause();
        if (cause instanceof Exception exception) {
          throw exception;
        }
        if (cause instanceof Error error) {
          throw error;
        }
        throw new IllegalStateException(cause);
      }
    };
  }
}
