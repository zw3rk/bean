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
import com.zw3rk.bean.node.mithril.MithrilJson;
import java.util.Map;
import java.util.Optional;

/**
 * The Shelley-era genesis parameters — the clock + consensus constants a node needs to bootstrap
 * and to map slots↔time, parsed from {@code shelley-genesis.json} (genesis-sync plan M8.0c). This
 * is the config that anchors both the snapshot ("turbodaedalus") and genesis bootstrap paths.
 *
 * <p>The {@code protocolParams.protocolVersion.major} is the version the Shelley-based ledger
 * <em>initialises</em> at — this network's Shelley-hard-fork version, <b>not</b> the chain's
 * genesis era. Mainnet declares major 2 (Shelley) yet its chain genesis is <b>Byron</b>; Preview
 * declares major <b>6</b> (Alonzo), i.e. its Shelley ledger starts at Alonzo. {@link
 * #protocolVersionEra()} maps it via the {@link Era} registry (M8.0a). Whether a network actually
 * carries a Byron prefix is determined by its byron-genesis + hard-fork schedule, not by this
 * field.
 *
 * <p>Only the scalar fields are modelled; the {@code genDelegs} map (the federated overlay
 * delegates that drive TPraos's {@code d}-schedule) is summarised by {@link #genDelegsCount()} for
 * now — the delegate/VRF keys are read when TPraos header verification lands (M8.2/M8.7).
 */
public record ShelleyGenesis(
    long networkMagic,
    String networkId,
    long epochLength,
    long slotLengthSeconds,
    double activeSlotsCoeff,
    long securityParam,
    long slotsPerKesPeriod,
    long maxKesEvolutions,
    long updateQuorum,
    long maxLovelaceSupply,
    String systemStart,
    int protocolMajor,
    int protocolMinor,
    double decentralisationParam,
    int genDelegsCount) {

  /** Parse a {@code shelley-genesis.json} document. */
  public static ShelleyGenesis parse(String json) {
    Object root = MithrilJson.parse(json);
    if (!(root instanceof Map<?, ?> m)) {
      throw new IllegalArgumentException("shelley-genesis must be a JSON object");
    }
    Map<?, ?> pp = map(m, "protocolParams");
    Map<?, ?> pv = map(pp, "protocolVersion");
    return new ShelleyGenesis(
        longField(m, "networkMagic"),
        string(m, "networkId"),
        longField(m, "epochLength"),
        longField(m, "slotLength"),
        doubleField(m, "activeSlotsCoeff"),
        longField(m, "securityParam"),
        longField(m, "slotsPerKESPeriod"),
        longField(m, "maxKESEvolutions"),
        longField(m, "updateQuorum"),
        longField(m, "maxLovelaceSupply"),
        string(m, "systemStart"),
        Math.toIntExact(longField(pv, "major")),
        Math.toIntExact(longField(pv, "minor")),
        doubleField(pp, "decentralisationParam"),
        map(m, "genDelegs").size());
  }

  /**
   * The era of the shelley-genesis {@code protocolVersion}, via the {@link Era} registry — this
   * network's Shelley-hard-fork version's era (mainnet major 2 → Shelley; Preview major 6 →
   * Alonzo). <b>Not</b> necessarily the chain's genesis era: a Byron-genesis network (mainnet)
   * begins at Byron despite this returning Shelley. Determining a Byron prefix needs the
   * byron-genesis + HF schedule.
   */
  public Optional<Era> protocolVersionEra() {
    return Era.forProtocolMajor(protocolMajor);
  }

  private static Number number(Map<?, ?> m, String key) {
    Object v = m.get(key);
    if (!(v instanceof Number n)) {
      throw new IllegalArgumentException("shelley-genesis: expected a number for '" + key + "'");
    }
    return n;
  }

  private static long longField(Map<?, ?> m, String key) {
    return number(m, key).longValue();
  }

  private static double doubleField(Map<?, ?> m, String key) {
    return number(m, key).doubleValue();
  }

  private static String string(Map<?, ?> m, String key) {
    Object v = m.get(key);
    if (!(v instanceof String s)) {
      throw new IllegalArgumentException("shelley-genesis: expected a string for '" + key + "'");
    }
    return s;
  }

  private static Map<?, ?> map(Map<?, ?> m, String key) {
    Object v = m.get(key);
    if (!(v instanceof Map<?, ?> mm)) {
      throw new IllegalArgumentException("shelley-genesis: expected an object for '" + key + "'");
    }
    return mm;
  }
}
