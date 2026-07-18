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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Offline leadership-schedule probe — the η(302) insurance tie-in (#198 class).
 *
 * <p>Given an independently computed epoch nonce η, one pool's VRF signing key, and its σ for the
 * epoch (from an external canonical source, e.g. the koios mark snapshot), sweep the epoch's slot
 * range through the <b>production</b> leadership predicate ({@link BlockForge#leadsSlot} — the
 * exact call {@code LeadershipScheduleEmitter} makes) and print the leader slots. Comparing the
 * printed list with the slots the live node logged at schedule-emission time proves (or refutes)
 * that the live node's projected η equals the independently computed one, without touching the
 * running producer.
 *
 * <p>Usage: {@code gradle :node-app:etaScheduleProbe -PetaProbeArgs="--eta <hex64>
 * --from <slot> --to <slot> --f 1/20 --vrf-skey <path/to/vrf.skey> --sigma <num>/<den>"}
 */
public final class EtaScheduleProbeMain {

  private EtaScheduleProbeMain() {}

  /** Extract the raw 64-byte VRF secret from a cardano-cli TextEnvelope {@code vrf.skey}. */
  private static byte[] vrfSecretFromEnvelope(Path skey) throws Exception {
    String json = Files.readString(skey, StandardCharsets.UTF_8);
    Matcher m = Pattern.compile("\"cborHex\"\\s*:\\s*\"([0-9a-fA-F]+)\"").matcher(json);
    if (!m.find()) {
      throw new IllegalArgumentException("no cborHex in " + skey);
    }
    byte[] cbor = HexFormat.of().parseHex(m.group(1));
    // CBOR bstr(64) = 0x58 0x40 || 64 bytes.
    if (cbor.length != 66 || (cbor[0] & 0xFF) != 0x58 || (cbor[1] & 0xFF) != 0x40) {
      throw new IllegalArgumentException("expected 5840-prefixed 64-byte VRF sk in " + skey);
    }
    byte[] sk = new byte[64];
    System.arraycopy(cbor, 2, sk, 0, 64);
    return sk;
  }

  private static Ratio parseRatio(String s) {
    String[] p = s.split("/");
    return new Ratio(new BigInteger(p[0]), new BigInteger(p[1]));
  }

  public static void main(String[] args) throws Exception {
    byte[] eta = null;
    long from = -1;
    long to = -1;
    Ratio f = null;
    Path skey = null;
    Ratio sigma = null;
    for (int i = 0; i < args.length - 1; i++) {
      switch (args[i]) {
        case "--eta" -> eta = HexFormat.of().parseHex(args[++i]);
        case "--from" -> from = Long.parseLong(args[++i]);
        case "--to" -> to = Long.parseLong(args[++i]);
        case "--f" -> f = parseRatio(args[++i]);
        case "--vrf-skey" -> skey = Path.of(args[++i]);
        case "--sigma" -> sigma = parseRatio(args[++i]);
        default -> {}
      }
    }
    if (eta == null || from < 0 || to < 0 || f == null || skey == null || sigma == null) {
      System.err.println(
          "usage: EtaScheduleProbeMain --eta <hex> --from <slot> --to <slot>"
              + " --f <num>/<den> --vrf-skey <path> --sigma <num>/<den>");
      System.exit(2);
    }
    byte[] sk = vrfSecretFromEnvelope(skey);
    System.out.printf(
        "η-probe: η=%s slots [%d,%d) f=%s σ=%s/%s%n",
        HexFormat.of().formatHex(eta),
        from,
        to,
        f,
        sigma.numerator(),
        sigma.denominator());
    long found = 0;
    StringBuilder slots = new StringBuilder("[");
    for (long slot = from; slot < to; slot++) {
      if (BlockForge.leadsSlot(slot, eta, sk, sigma, f)) {
        if (found > 0) {
          slots.append(", ");
        }
        slots.append(slot);
        found++;
      }
    }
    slots.append("]");
    System.out.printf("leader slots (%d): %s%n", found, slots);
  }
}
