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
 * node configuration's {@code Test*HardForkAtEpoch} schedule and the Shelley genesis protocol major
 * — the same rule the {@code cardano-node.sh} wrapper enforces before the JVM starts, so a direct
 * JVM invocation fails closed on the same inputs.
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
 *   <li>No {@code Test*HardForkAtEpoch} key at all (a preset/mainnet config): the legacy rule — the
 *       genesis major alone decides, and it must be Conway or Dijkstra.
 *   <li>A schedule is present: the contiguous-zero prefix from Shelley decides the birth era. It
 *       must reach Conway or Dijkstra; the first nonzero or absent trigger stops the walk and a
 *       pre-Conway birth refuses (bean models no post-epoch-0 transitions). Any nonzero trigger
 *       anywhere in the schedule refuses too: upstream would transition there, bean runs the birth
 *       era only.
 *   <li>The genesis major must be known (fail closed, never default to Conway). It may lag the
 *       birth era inside the Babbage window only (majors 7-8 borrow a Conway-born chain their
 *       Babbage version — upstream's Conway translation carries {@code bppProtocolVersion} over;
 *       lower majors refuse until their translation path is tested), but it may not lead it: a
 *       Dijkstra major on a Conway-born chain would take bean's Dijkstra-keyed paths, and a
 *       Dijkstra birth needs the Dijkstra ledger (major 12).
 * </ol>
 */
public final class BirthEra {

  /** The eras in hard-fork-combinator order, Byron first. */
  private static final List<String> ORDER =
      List.of("Shelley", "Allegra", "Mary", "Alonzo", "Babbage", "Conway", "Dijkstra");

  private BirthEra() {}

  /**
   * The verdict for one boot: the birth era; empty with a refusal reason when the combination
   * refuses to boot ({@code malformed}), or empty with a note when a coherent earlier-born schedule
   * proceeds with no birth era ({@code malformed == false}) — the boot degrades exactly as before
   * this matrix (frozen scalars, no floor, no N2C bind), mirroring the wrapper, which refuses only
   * malformed schedules.
   *
   * @param birth the birth era, empty when the combination refuses or proceeds degraded
   * @param refusal the reason or degraded note, null only when {@code birth} is present
   * @param malformed whether the combination refuses to boot (as opposed to proceeding degraded)
   */
  public record Verdict(Optional<Era> birth, String refusal, boolean malformed) {
    static Verdict accept(Era era) {
      return new Verdict(Optional.of(era), null, false);
    }

    static Verdict refuse(String refusal) {
      return new Verdict(Optional.empty(), refusal, true);
    }

    /** A coherent earlier-born schedule: no birth era, but the boot proceeds degraded. */
    static Verdict degraded(String note) {
      return new Verdict(Optional.empty(), note, false);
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
    boolean scheduled = isScheduled(keys);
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
    // A nonzero trigger at or after the birth era is a post-epoch-0 hard fork the boot does not
    // model (upstream would transition there; bean runs the birth era only): refuse, even when
    // the walk already determined a Conway/Dijkstra birth. Shares the "born at epoch 0 only"
    // prefix with the no-prefix refusal above and the shim's post-epoch-0 refusal, so one
    // assertion covers every schedule-shape refusal on both paths.
    for (String era : ORDER) {
      Object v = triggerValue(keys, era);
      if (v instanceof Number n && n.doubleValue() != 0.0) {
        return Verdict.refuse(
            "bean boots chains born at epoch 0 only: the config's Test*HardForkAtEpoch schedule"
                + " fires Test"
                + era
                + "HardForkAtEpoch at epoch "
                + n
                + ", a post-epoch-0 hard fork the boot does not model");
      }
    }
    if (!born.equals("Conway") && !born.equals("Dijkstra")) {
      // A zero trigger after the birth era claims a second birth (a gapped schedule the boot
      // does not model): refuse, as the wrapper's FORK_POST_ZERO check does. A nonzero trigger
      // anywhere is refused by the loop above.
      int bornIdx = ORDER.indexOf(born);
      for (String era : ORDER) {
        if (ORDER.indexOf(era) > bornIdx && isTriggerKeyPresent(keys, era)) {
          Object v = triggerValue(keys, era);
          return Verdict.refuse(
              "bean boots chains born at epoch 0 only: the config's Test*HardForkAtEpoch"
                  + " schedule is born in "
                  + born
                  + " but fires Test"
                  + era
                  + "HardForkAtEpoch at epoch "
                  + v
                  + " after the birth era (a gapped schedule the boot does not model)");
        }
      }
      // A coherent earlier-born schedule (the preview shape: an epoch-0 prefix ending before
      // Conway with no later trigger present) proceeds with no birth era: the boot degrades
      // exactly as before this matrix, mirroring the wrapper. The major must still be present
      // and known — the wrapper refuses a missing or unknown major on every scheduled boot.
      if (majorEra.isEmpty()) {
        return Verdict.refuse(
            "shelley genesis protocolVersion.major "
                + protocolMajor
                + " maps to no known era (refusing fail-closed rather than assuming Conway)");
      }
      return Verdict.degraded(
          "the config's Test*HardForkAtEpoch schedule is born in "
              + born
              + ": no birth state is built and the boot proceeds degraded (frozen scalars, no"
              + " floor, no N2C bind)");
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
    if (telescopeIndex(gen) < telescopeIndex(birth) && gen != Era.BABBAGE) {
      // The lag is evidence-backed only inside the Babbage window (majors 7-8: the workbench
      // major-8 legs, whose translations bean exercises): a lower major on a scheduled birth
      // refuses fail-closed until its translation path is tested.
      return Verdict.refuse(
          "config fork schedule is born in "
              + birth.displayName()
              + " but shelley genesis protocolVersion.major "
              + protocolMajor
              + " maps to "
              + gen.displayName()
              + ": a lagging major is supported only in the Babbage window (7-8)");
    }
    if (telescopeIndex(gen) > telescopeIndex(birth)) {
      return Verdict.refuse(
          "config fork schedule is born in "
              + birth.displayName()
              + " but shelley genesis protocolVersion.major "
              + protocolMajor
              + " maps to "
              + gen.displayName()
              + ": bean keys Dijkstra-ness on the ledger major, so a Dijkstra major on a"
              + " Conway-born chain would misroute");
    }
    return Verdict.accept(birth);
  }

  /**
   * Whether the node configuration carries any {@code Test*HardForkAtEpoch} key (a fork-scheduled
   * boot, as opposed to a preset config the legacy rule judges).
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
      Object v = triggerValue(keys, era);
      if (!(v instanceof Number n) || n.doubleValue() != 0.0) {
        break;
      }
      born = era;
    }
    return born;
  }

  private static boolean isTriggerKeyPresent(Map<?, ?> keys, String era) {
    Object v = triggerValue(keys, era);
    return v instanceof Number && !(v instanceof Boolean);
  }

  /**
   * One {@code Test<era>HardForkAtEpoch} trigger in cardano-config v5's location ({@code
   * Configuration.Testing}, as in the official playground 12.0.0 config) with fallback to the
   * top-level key (pre-v5/flat documents). The nested value wins when the section carries the
   * key at all, even a non-zero one: a top-level leftover must not shadow the format-5 schedule.
   */
  private static Object triggerValue(Map<?, ?> keys, String era) {
    String key = "Test" + era + "HardForkAtEpoch";
    if (keys.get("Configuration") instanceof Map<?, ?> sections
        && sections.get("Testing") instanceof Map<?, ?> testing
        && testing.containsKey(key)) {
      return testing.get(key);
    }
    return keys.get(key);
  }

  private static int telescopeIndex(Era era) {
    return era.telescopeIndex();
  }
}
