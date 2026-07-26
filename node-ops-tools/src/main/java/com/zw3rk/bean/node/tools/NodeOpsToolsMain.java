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

import com.zw3rk.bean.node.FollowStallProbeMain;
import com.zw3rk.bean.node.LedgerCheckpointRealDbSoak;
import com.zw3rk.bean.node.UtxoHealthMain;
import com.zw3rk.bean.node.leios.BlockCaptureMain;
import com.zw3rk.bean.node.leios.LeiosKeyGenMain;
import com.zw3rk.bean.node.leios.VoteMissReport;
import com.zw3rk.bean.node.localclient.StakingQueryCaptureMain;
import com.zw3rk.bean.node.replay.EtaContinueMain;
import com.zw3rk.bean.node.replay.EtaRefoldMain;
import com.zw3rk.bean.node.replay.EtaScheduleProbeMain;
import com.zw3rk.bean.node.replay.GenesisRatifyCompareMain;
import com.zw3rk.bean.node.replay.V2CtxRcaMain;
import com.zw3rk.bean.node.sync.GenesisSyncProbe;
import com.zw3rk.bean.node.sync.PeerDiscoveryMain;
import java.io.PrintStream;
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
    commands.put("follow-stall", FollowStallProbeMain::main);
    commands.put("utxo-health", UtxoHealthMain::main);
    commands.put("block-capture", BlockCaptureMain::main);
    commands.put("leios-keygen", LeiosKeyGenMain::main);
    commands.put("vote-misses", VoteMissReport::main);
    commands.put("staking-capture", StakingQueryCaptureMain::main);
    commands.put("eta-schedule", EtaScheduleProbeMain::main);
    commands.put("genesis-ratify-compare", GenesisRatifyCompareMain::main);
    commands.put("discover-peers", PeerDiscoveryMain::main);
    commands.put("eta-continue", EtaContinueMain::main);
    commands.put("checkpoint-soak", LedgerCheckpointRealDbSoak::main);
    commands.put("eta-refold", EtaRefoldMain::main);
    commands.put("v2ctx-rca", V2CtxRcaMain::main);
    commands.put("genesis-sync-probe", GenesisSyncProbe::main);
    return Collections.unmodifiableMap(commands);
  }

  static int run(String[] args, Map<String, Command> commands, PrintStream out, PrintStream err)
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
}
