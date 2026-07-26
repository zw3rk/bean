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
package com.zw3rk.bean.diagnostics;

import com.zw3rk.bean.consensus.LeadershipScheduleProbe;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Stable, JDK-shaped access to the node's epoch-nonce diagnostics. Operator tools can inspect a
 * settled nonce checkpoint, continue its pure Praos fold, and probe leader slots without importing
 * mutable node wiring or ledger implementation records.
 */
public final class EtaDiagnostics {

  private EtaDiagnostics() {}

  /** The five immutable nonces carried by the Praos chain-dependent state. */
  public record NonceState(
      byte[] epoch, byte[] evolving, byte[] candidate, byte[] lab, byte[] lastEpochBlock) {
    public NonceState {
      epoch = epoch.clone();
      evolving = evolving.clone();
      candidate = candidate.clone();
      lab = lab.clone();
      lastEpochBlock = lastEpochBlock.clone();
    }

    @Override
    public byte[] epoch() {
      return epoch.clone();
    }

    @Override
    public byte[] evolving() {
      return evolving.clone();
    }

    @Override
    public byte[] candidate() {
      return candidate.clone();
    }

    @Override
    public byte[] lab() {
      return lab.clone();
    }

    @Override
    public byte[] lastEpochBlock() {
      return lastEpochBlock.clone();
    }
  }

  /** A settled checkpoint expressed only with JDK values and defensive copies. */
  public record Checkpoint(
      long slot, byte[] hash, long epoch, NonceState nonces, Map<String, Long> opcertCounters) {
    public Checkpoint {
      hash = hash.clone();
      opcertCounters = Map.copyOf(opcertCounters);
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }
  }

  /** Read a fail-closed settled nonce checkpoint. Corrupt or absent input returns empty. */
  public static Optional<Checkpoint> readCheckpoint(Path file) {
    return PraosNonceCheckpoint.readFrom(file).map(EtaDiagnostics::fromCheckpoint);
  }

  /**
   * Apply one Praos block contribution to a diagnostic state. A zero-length {@code labNonce}
   * denotes the neutral genesis predecessor.
   */
  public static NonceState applyBlock(
      NonceState state,
      byte[] vrfOutput,
      byte[] labNonce,
      long slot,
      long firstSlotNextEpoch,
      long stabilityWindow) {
    PraosNonces advanced =
        toPraos(state)
            .applyBlock(
                vrfOutput,
                labNonce.length == 0 ? Nonce.NEUTRAL : new Nonce(labNonce),
                slot,
                firstSlotNextEpoch,
                stabilityWindow);
    return fromPraos(advanced);
  }

  /** Compute {@code candidate ⭒ lastEpochBlock}, the nonce that becomes active at the boundary. */
  public static byte[] nextEpochNonce(NonceState state) {
    return toPraos(state).nextEpochNonce().value();
  }

  /**
   * Probe every slot in {@code [fromSlot, toSlot)} through the production leader predicate.
   * Fractions are supplied as JDK integers so callers do not couple to the ledger's ratio type.
   */
  public static List<Long> leaderSlots(
      long fromSlot,
      long toSlot,
      byte[] epochNonce,
      byte[] vrfSecret,
      BigInteger sigmaNumerator,
      BigInteger sigmaDenominator,
      BigInteger activeSlotsNumerator,
      BigInteger activeSlotsDenominator) {
    if (fromSlot < 0 || toSlot < fromSlot) {
      throw new IllegalArgumentException("invalid slot range [" + fromSlot + "," + toSlot + ")");
    }
    Ratio sigma = new Ratio(sigmaNumerator, sigmaDenominator);
    Ratio activeSlots = new Ratio(activeSlotsNumerator, activeSlotsDenominator);
    return LeadershipScheduleProbe.probe(
            new LeadershipScheduleProbe.Request(
                fromSlot, toSlot, epochNonce, vrfSecret, sigma, activeSlots))
        .leaderSlots();
  }

  /**
   * Format the schedule probe's stable operator banner. Ratios are normalized exactly as they are
   * for the production leader predicate while keeping the public boundary JDK-only.
   */
  public static String scheduleProbeBanner(
      byte[] epochNonce,
      long fromSlot,
      long toSlot,
      BigInteger sigmaNumerator,
      BigInteger sigmaDenominator,
      BigInteger activeSlotsNumerator,
      BigInteger activeSlotsDenominator) {
    Ratio sigma = new Ratio(sigmaNumerator, sigmaDenominator);
    Ratio activeSlots = new Ratio(activeSlotsNumerator, activeSlotsDenominator);
    return String.format(
        "η-probe: η=%s slots [%d,%d) f=%s σ=%s/%s",
        HexFormat.of().formatHex(epochNonce),
        fromSlot,
        toSlot,
        activeSlots,
        sigma.numerator(),
        sigma.denominator());
  }

  private static Checkpoint fromCheckpoint(PraosNonceCheckpoint checkpoint) {
    return new Checkpoint(
        checkpoint.slot(),
        checkpoint.hash(),
        checkpoint.epoch(),
        fromPraos(checkpoint.nonces()),
        checkpoint.opcertCounters());
  }

  private static NonceState fromPraos(PraosNonces nonces) {
    return new NonceState(
        nonces.epoch().value(),
        nonces.evolving().value(),
        nonces.candidate().value(),
        nonces.lab().value(),
        nonces.lastEpochBlock().value());
  }

  private static PraosNonces toPraos(NonceState state) {
    return new PraosNonces(
        nonce(state.epoch()),
        nonce(state.evolving()),
        nonce(state.candidate()),
        nonce(state.lab()),
        nonce(state.lastEpochBlock()));
  }

  private static Nonce nonce(byte[] bytes) {
    return bytes.length == 0 ? Nonce.NEUTRAL : new Nonce(bytes);
  }
}
