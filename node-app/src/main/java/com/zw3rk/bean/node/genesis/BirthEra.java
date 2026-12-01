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
package com.zw3rk.bean.node.genesis;

import com.zw3rk.bean.network.protocols.era.Era;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The chain's birth era: the era the hard-fork combinator starts in at genesis, inferred from the
 * node configuration's {@code Test*HardForkAtEpoch} schedule and the Shelley genesis protocol
 * major — the same rule the {@code cardano-node.sh} wrapper enforces before the JVM starts, so a
 * direct JVM invocation fails closed on the same inputs.
 *
 * <p>Upstream semantics (cardano-node {@code Protocol/Cardano.hs}: test triggers become {@code
 * CardanoTriggerHardForkAtEpoch}; ouroboros-consensus documents that an all-zero schedule skips
 * straight past the zeroed eras at genesis): the walk starts in Byron and applies each era's
 * trigger at the first opportunity. A {@code 0} trigger transitions at genesis, so the chain is
 * born in the furthest era reached by a contiguous epoch-0 trigger prefix from Shelley on. The
 * Shelley genesis major only sets the initial <em>ledger</em> protocol version (still 8 on the
 * Conway-born workbench reference legs); it does not decide the era.
 *
 * <p>Rules, in order:
 *
 * <ol>
 *   <li>No {@code Test*HardForkAtEpoch} key at all (a preset/mainnet config): the legacy rule —
 *       the genesis major alone decides, and it must be Conway or Dijkstra.
 *   <li>A schedule is present: the contiguous-zero prefix from Shelley decides the birth era. It
 *       must reach Conway or Dijkstra; the first nonzero or absent trigger stops the walk and a
 *       pre-Conway birth refuses (bean models no post-epoch-0 transitions).
 *   <li>The genesis major must be known (fail closed, never default to Conway). It may lag the
 *       birth era (major 8 borrows a Conway-born chain its Babbage version — upstream's Conway
 *       translation carries {@code bppProtocolVersion} over), but it may not lead it: a Dijkstra
 *       major on a Conway-born chain would take bean's Dijkstra-keyed paths, and a Dijkstra birth
 *       needs the Dijkstra ledger (major 12).
 * </ol>
 */
public final class BirthEra {

  /** The eras in hard-fork-combinator order, Byron first. */
  private static final List<String> ORDER =
      List.of("Shelley", "Allegra", "Mary", "Alonzo", "Babbage", "Conway", "Dijkstra");

  private BirthEra() {}

  /**
   * The verdict for one boot: the birth era, or empty with the refusal reason a boot log names.
   *
   * @param birth the birth era, empty when the combination refuses to boot
   * @param refusal the reason, null when {@code birth} is present
   */
  public record Verdict(Optional<Era> birth, String refusal) {
    static Verdict accept(Era era) {
      return new Verdict(Optional.of(era), null);
    }

    static Verdict refuse(String refusal) {
      return new Verdict(Optional.empty(), refusal);
    }
  }

  /**
   * Infer the birth era from the node config's top-level keys and the Shelley genesis protocol
   * major. Never throws: an unreadable input refuses with its reason.
   *
   * @param configKeys the node configuration's top-level keys (absent keys read as absent
   *     triggers), or null for no configuration
   * @param protocolMajor the Shelley genesis {@code protocolVersion.major}
   */
  public static Verdict infer(Map<?, ?> configKeys, int protocolMajor) {
    Map<?, ?> keys = configKeys == null ? Map.of() : configKeys;
    boolean scheduled = false;
    for (String era : ORDER) {
      if (isTriggerKeyPresent(keys, era)) {
        scheduled = true;
        break;
      }
    }
    Optional<Era> majorEra = Era.forProtocolMajor(protocolMajor);
    if (!scheduled) {
      if (majorEra.isEmpty()) {
        return Verdict.refuse(
            "shelley genesis protocolVersion.major "
                + protocolMajor
                + " maps to no known era (refusing fail-closed rather than assuming Conway)");
      }
      Era era = majorEra.get();
      if (era != Era.CONWAY && era != Era.DIJKSTRA) {
        return Verdict.refuse(
            "bean boots Conway/Dijkstra-born chains only: shelley genesis protocolVersion.major "
                + protocolMajor
                + " maps to "
                + era.displayName()
                + " (needs post-epoch-0 hard forks the boot does not model)");
      }
      return Verdict.accept(era);
    }
    String born = walk(keys);
    if (born.isEmpty()) {
      return Verdict.refuse(
          "bean boots chains born at epoch 0 only: the config's Test*HardForkAtEpoch schedule has"
              + " no contiguous epoch-0 prefix from Shelley (a trigger is nonzero or absent before"
              + " Conway), so the chain replays an earlier era at genesis");
    }
    if (!born.equals("Conway") && !born.equals("Dijkstra")) {
      return Verdict.refuse(
          "bean boots Conway/Dijkstra-born chains only: the config's Test*HardForkAtEpoch"
              + " schedule is born in "
              + born
              + " (needs post-epoch-0 hard forks the boot does not model)");
    }
    if (majorEra.isEmpty()) {
      return Verdict.refuse(
          "shelley genesis protocolVersion.major "
              + protocolMajor
              + " maps to no known era (refusing fail-closed rather than assuming Conway)");
    }
    Era birth = born.equals("Dijkstra") ? Era.DIJKSTRA : Era.CONWAY;
    Era gen = majorEra.get();
    if (birth == Era.DIJKSTRA && gen != Era.DIJKSTRA) {
      return Verdict.refuse(
          "config fork schedule is born in Dijkstra but shelley genesis protocolVersion.major "
              + protocolMajor
              + " maps to "
              + gen.displayName()
              + ": bean runs a Dijkstra-born chain only on a Dijkstra ledger (major 12)");
    }
    if (telescopeIndex(gen) > telescopeIndex(birth)) {
      return Verdict.refuse(
          "config fork schedule is born in Conway but shelley genesis protocolVersion.major "
              + protocolMajor
              + " maps to "
              + gen.displayName()
              + ": bean keys Dijkstra-ness on the ledger major, so a Dijkstra major on a"
              + " Conway-born chain would misroute");
    }
    return Verdict.accept(birth);
  }

  /**
   * Whether the node configuration carries any {@code Test*HardForkAtEpoch} key (a
   * fork-scheduled boot, as opposed to a preset config the legacy rule judges).
   */
  public static boolean isScheduled(Map<?, ?> configKeys) {
    if (configKeys == null) {
      return false;
    }
    for (String era : ORDER) {
      if (isTriggerKeyPresent(configKeys, era)) {
        return true;
      }
    }
    return false;
  }

  /**
   * The furthest era reached by the contiguous epoch-0 trigger prefix from Shelley on, or empty
   * when not even Shelley transitions at genesis. A trigger counts only when it is a JSON number
   * equal to 0 (booleans and strings never occur in a node config and stop the walk, as does an
   * absent key: a missing trigger is the version-triggered default upstream, which only a later
   * protocol update fires).
   */
  static String walk(Map<?, ?> keys) {
    String born = "";
    for (String era : ORDER) {
      Object v = keys.get("Test" + era + "HardForkAtEpoch");
      if (v instanceof Boolean || !(v instanceof Number n) || n.doubleValue() != 0.0) {
        break;
      }
      born = era;
    }
    return born;
  }

  private static boolean isTriggerKeyPresent(Map<?, ?> keys, String era) {
    Object v = keys.get("Test" + era + "HardForkAtEpoch");
    return v instanceof Number && !(v instanceof Boolean);
  }

  private static int telescopeIndex(Era era) {
    return era.telescopeIndex();
  }
}
