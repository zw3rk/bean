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
package com.zw3rk.bean.node.pq;

import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.crypto.pq.PqProfile;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.PqGenesis;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.network.mux.Mux;

/**
 * The node-wide post-quantum gate, installed once at boot from the Shelley genesis {@code
 * "pqCrypto"} object ({@link PqGenesis}) and read by every PQ seam in {@code node-app}.
 *
 * <p>Critical invariant: when the genesis does not enable PQ (the default for mainnet, preview,
 * preprod and Musashi), {@link #current()} is {@link PqGenesis#disabled()} and every {@code
 * applyTo} here is a no-op — classical behaviour, wire formats, forging, leader schedules and
 * Leios BLS voting are byte-for-byte unchanged. Nothing in node-app enables a PQ path unless
 * {@link #enabled()} is true.
 */
public final class PqNodeGate {

  private static volatile PqGenesis current = PqGenesis.disabled();

  private PqNodeGate() {}

  /** Install the boot-read genesis gate (idempotent; the last install wins, as at boot). */
  public static void install(PqGenesis genesis) {
    current = genesis == null ? PqGenesis.disabled() : genesis;
  }

  /** The installed gate; {@link PqGenesis#disabled()} before any install. */
  public static PqGenesis current() {
    return current;
  }

  /** The network {@link PqConfig}: disabled unless the genesis enabled PQ. */
  public static PqConfig config() {
    return current.config();
  }

  /** Whether PQ cryptography is on for this network. */
  public static boolean enabled() {
    return PqConfig.active(current.config());
  }

  /** The Leios vote scheme from genesis, or {@code null} for classical BLS votes. */
  public static PqAlgId leiosVoteAlg() {
    return current.leiosVoteAlg();
  }

  /** Whether Leios votes are FN-DSA-512 on this network (PQ enabled and so configured). */
  public static boolean pqLeiosVotesEnabled() {
    return enabled() && leiosVoteAlg() == PqAlgId.FN_DSA_512;
  }

  /** Parse the Shelley genesis JSON text at boot; {@code null} text reads as disabled. */
  public static PqGenesis parseShelleyGenesis(String shelleyGenesisJson) {
    return PqGenesis.parse(shelleyGenesisJson);
  }

  /** The installed gate's network profile (DINGO unless the gate selected IOG). */
  public static PqProfile profile() {
    return config().profile();
  }

  /** Whether the installed gate speaks the IOG pq-kes profile. */
  public static boolean iogProfile() {
    return profile() == PqProfile.IOG;
  }

  /**
   * Resolve the effective boot gate from the Shelley genesis and the CLI {@code --pq-profile} /
   * {@code --pq-vrf-padding} values:
   *
   * <ul>
   *   <li>{@code cliProfile == IOG}: PQ is enabled in the IOG profile even when the genesis
   *       carries no {@code pqCrypto} block (the IOG pq-cardano-devnet uses standard Shelley
   *       genesis files); a genesis seed, when present, is carried (the IOG profile's VRF is
   *       classical, so the seed is unused) and a genesis padding is kept unless the CLI gave
   *       one.
   *   <li>a genesis {@code pqCrypto.profile} of {@code iog}: that IOG config, with a non-zero
   *       CLI padding overriding the genesis padding.
   *   <li>otherwise (DINGO profile, the default): the exact genesis {@code pqCrypto} gate as
   *       before — a CLI {@code --pq-profile dingo} (or omission) changes nothing; a non-zero
   *       CLI padding rides along on an enabled config (the Dingo profile ignores it).
   * </ul>
   */
  public static PqGenesis resolve(
      String shelleyGenesisJson, PqProfile cliProfile, int cliVrfPaddingBytes) {
    PqGenesis genesis = parseShelleyGenesis(shelleyGenesisJson);
    PqConfig base = genesis.config();
    int padding =
        cliVrfPaddingBytes != 0 ? cliVrfPaddingBytes : base.vrfPaddingBytes();
    if (cliProfile == PqProfile.IOG) {
      return new PqGenesis(PqConfig.iogEnabled(base.vrfSeed, padding), genesis.leiosVoteAlg());
    }
    if (base.isIog()) {
      return new PqGenesis(base.withVrfPaddingBytes(padding), genesis.leiosVoteAlg());
    }
    PqConfig dingo = base.enabled ? base.withVrfPaddingBytes(padding) : base;
    return new PqGenesis(dingo, genesis.leiosVoteAlg());
  }

  /**
   * Propagate the gate to a ledger validator (mempool admission, block apply, dry-run all share
   * the instances this is called on at their creation sites). A disabled gate changes nothing:
   * the validator's own default is already disabled.
   */
  public static void applyTo(LedgerValidator validator) {
    if (validator != null && enabled()) {
      validator.setPqConfig(config());
    }
  }

  /** As {@link #applyTo(LedgerValidator)} for a Dijkstra validator (forwards to its delegates). */
  public static void applyTo(DijkstraLedgerValidator validator) {
    if (validator != null && enabled()) {
      validator.setPqConfig(config());
    }
  }

  /**
   * Raise the mux chain-sync ingress cap for PQ headers. Only ever called with {@code true}
   * while PQ is enabled; a disabled gate leaves the classical cap untouched.
   */
  public static void applyTo(Mux mux) {
    if (mux != null && enabled()) {
      mux.setPostQuantumIngress(true);
    }
  }

  /** Test seam: restore the disabled gate. */
  public static void reset() {
    current = PqGenesis.disabled();
  }
}
