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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.HeaderValidator;
import com.zw3rk.bean.consensus.VrfKeyBinding;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * #202 operator switch {@code -Dcardano.bean.peer.vrfKeyBinding=enforce|monitor|off}. The default
 * is today's refusal (Regression_202 stays untouched); {@code monitor} admits the ground-key header
 * with ONE marked {@code [hdr-diag]} line and ONE counter increment; {@code off} admits silently;
 * any other value fails the boot.
 */
final class Regression_202b_vrf_key_binding_switch {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static byte[] forge(Vrf.KeyPair vrf, long slot, byte[] nonce) {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    OperationalCert opcert = OperationalCert.issue(coldSecret, Sum6Kes.verificationKey(kes), 0, 0);
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, nonce, vrf.secretKey());
    byte[] body =
        BlockForge.headerBody(
            1, slot, null, coldVkey, vrf.verificationKey(), cert, 4, bytes(0, 32), opcert, 10, 0);
    return BlockForge.forgeHeader(body, kes, 0);
  }

  private static final byte[] NONCE = bytes(4, 32);
  private static final long SLOT = 5000;
  private static final Vrf.KeyPair REGISTERED = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
  private static final Vrf.KeyPair GROUND = Vrf.keypairFromSeed(bytes(77, Vrf.SEED_SIZE));
  private static final byte[] REGISTERED_HASH = Blake2b.hash256(REGISTERED.verificationKey());

  private static boolean verify(byte[] header, VrfKeyBinding binding) {
    return HeaderValidator.verify(
        header,
        NONCE,
        Ratio.of(1, 1),
        Ratio.ONE,
        SLOTS_PER_KES_PERIOD,
        Sum6Kes.PERIODS,
        true,
        REGISTERED_HASH,
        binding);
  }

  /**
   * Run {@code body} while capturing what HeaderValidator logs. BeanLoggerFinder routes
   * System.Logger to stdout/stderr, so the streams are read; one list entry per line.
   */
  private static List<String> capture(Runnable body) {
    java.io.PrintStream out = System.out;
    java.io.PrintStream err = System.err;
    java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
    java.io.PrintStream sink = new java.io.PrintStream(buf, true, StandardCharsets.UTF_8);
    System.setOut(sink);
    System.setErr(sink);
    try {
      body.run();
    } finally {
      System.setOut(out);
      System.setErr(err);
    }
    return buf.toString(StandardCharsets.UTF_8)
        .lines()
        .filter(l -> l.contains("[hdr-diag]"))
        .toList();
  }

  @Test
  @DisplayName("no binding and enforce both refuse the ground-key header, as the 8-arg verify does")
  void defaultAndEnforceRefuse() {
    byte[] ground = forge(GROUND, SLOT, NONCE);
    assertFalse(verify(ground, null), "unset posture is enforce");
    assertFalse(verify(ground, VrfKeyBinding.parse(null)), "property unset");
    assertFalse(verify(ground, VrfKeyBinding.parse("enforce")));
    assertEquals(VrfKeyBinding.Mode.ENFORCE, VrfKeyBinding.parse("").mode());
    VrfKeyBinding enforce = VrfKeyBinding.parse("enforce");
    assertFalse(verify(ground, enforce));
    assertEquals(0, enforce.monitorMismatches(), "enforce never counts");
  }

  @Test
  @DisplayName("monitor admits the ground-key header, logs one marked line, counts once")
  void monitorAdmitsLogsAndCounts() {
    byte[] ground = forge(GROUND, SLOT, NONCE);
    VrfKeyBinding monitor = VrfKeyBinding.parse("monitor");
    boolean[] result = new boolean[1];
    List<String> lines = capture(() -> result[0] = verify(ground, monitor));
    assertTrue(result[0], "monitor continues as if the check had passed");
    assertEquals(1, monitor.monitorMismatches());
    assertEquals(1, lines.size(), "exactly one line: " + lines);
    assertTrue(lines.get(0).contains("[hdr-diag] MONITOR-ONLY slot " + SLOT), lines.get(0));
    assertTrue(lines.get(0).contains("VRF-KEY-BINDING"), lines.get(0));
  }

  @Test
  @DisplayName("monitor still verifies the proof against the key in the header")
  void monitorStillChecksTheProof() {
    // A header whose proof was made for another slot: the binding mismatches AND the proof fails.
    byte[] wrongSlotProof = forge(GROUND, SLOT, bytes(9, 32)); // proof over a different nonce
    VrfKeyBinding monitor = VrfKeyBinding.parse("monitor");
    assertFalse(verify(wrongSlotProof, monitor));
  }

  @Test
  @DisplayName("monitor writes nothing and counts nothing for an honest header")
  void monitorHonestIsSilent() {
    byte[] honest = forge(REGISTERED, SLOT, NONCE);
    VrfKeyBinding monitor = VrfKeyBinding.parse("monitor");
    boolean[] result = new boolean[1];
    List<String> lines = capture(() -> result[0] = verify(honest, monitor));
    assertTrue(result[0]);
    assertEquals(List.of(), lines);
    assertEquals(0, monitor.monitorMismatches());
  }

  @Test
  @DisplayName("off accepts the ground-key header without a diagnostic or a count")
  void offDoesNotRunTheCheck() {
    byte[] ground = forge(GROUND, SLOT, NONCE);
    VrfKeyBinding off = VrfKeyBinding.parse("off");
    boolean[] result = new boolean[1];
    List<String> lines = capture(() -> result[0] = verify(ground, off));
    assertTrue(result[0]);
    assertEquals(List.of(), lines);
    assertEquals(0, off.monitorMismatches());
  }

  @Test
  @DisplayName("a null registered hash stays 'do not bind' in every mode")
  void nullHashNeverBinds() {
    byte[] ground = forge(GROUND, SLOT, NONCE);
    for (String m : new String[] {"enforce", "monitor", "off"}) {
      VrfKeyBinding b = VrfKeyBinding.parse(m);
      assertTrue(
          HeaderValidator.verify(
              ground,
              NONCE,
              Ratio.of(1, 1),
              Ratio.ONE,
              SLOTS_PER_KES_PERIOD,
              Sum6Kes.PERIODS,
              true,
              null,
              b),
          m);
      assertEquals(0, b.monitorMismatches(), m);
    }
  }

  @Test
  @DisplayName("any other property value fails loudly")
  void unknownValueFailsTheBoot() {
    for (String bad : new String[] {"enforced", "true", "on", "MONITORING", "0"}) {
      IllegalArgumentException e =
          assertThrows(IllegalArgumentException.class, () -> VrfKeyBinding.parse(bad), bad);
      assertTrue(e.getMessage().contains("cardano.bean.peer.vrfKeyBinding"), e.getMessage());
    }
    assertEquals(VrfKeyBinding.Mode.MONITOR, VrfKeyBinding.parse(" Monitor ").mode());
  }
}
