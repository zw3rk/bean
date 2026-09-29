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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * WS58: the fields of one enacted {@code protocol_param_update} map that σ ({@link LedgerState})
 * keeps itself, each absent unless the update sets it.
 *
 * <p>Keys follow the Conway CDDL (cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/cddl/data/conway.cddl:661-696}): {@code 8} {@code n_opt} ({@code uint}), {@code
 * 9} pool pledge influence ({@code nonnegative_interval}), {@code 10} expansion rate and {@code 11}
 * treasury growth rate ({@code unit_interval}), all tag-30 rationals; {@code 29} is {@code
 * govActionLifetime}, an {@code epoch_interval}. Every other key is skipped. An enacted update has
 * already passed the proposal decoder and RATIFY, so a map this cannot read is reported to the
 * caller, which keeps the values it has.
 *
 * @param nOpt update key 8
 * @param a0 update key 9
 * @param rho update key 10
 * @param tau update key 11
 * @param govActionLifetime update key 29
 */
public record EnactedParamUpdate(
    OptionalLong nOpt,
    Optional<Ratio> a0,
    Optional<Ratio> rho,
    Optional<Ratio> tau,
    OptionalLong govActionLifetime) {

  static final int N_OPT_KEY = 8;
  static final int A0_KEY = 9;
  static final int RHO_KEY = 10;
  static final int TAU_KEY = 11;

  /** CDDL key 29: {@code epoch_interval ; governance action validity period}. */
  static final int GOV_ACTION_LIFETIME_KEY = 29;

  /** Whether this update sets any of the reward-formula parameters. */
  public boolean touchesRewardParams() {
    return nOpt.isPresent() || a0.isPresent() || rho.isPresent() || tau.isPresent();
  }

  /** {@code base} with every reward-formula parameter this update sets replaced. */
  public RewardParams overlay(RewardParams base) {
    return new RewardParams(
        rho.orElse(base.rho()),
        tau.orElse(base.tau()),
        a0.orElse(base.a0()),
        nOpt.orElse(base.nOpt()),
        base.d());
  }

  /**
   * Read the σ fields of {@code protocolParamUpdate}.
   *
   * @throws RuntimeException when the map does not decode
   */
  public static EnactedParamUpdate decode(byte[] protocolParamUpdate) {
    CborReader r = new CborReader(MemorySegment.ofArray(protocolParamUpdate));
    OptionalLong nOpt = OptionalLong.empty();
    Optional<Ratio> a0 = Optional.empty();
    Optional<Ratio> rho = Optional.empty();
    Optional<Ratio> tau = Optional.empty();
    OptionalLong lifetime = OptionalLong.empty();
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      long key = r.readUInt();
      if (key == N_OPT_KEY) {
        nOpt = OptionalLong.of(r.readUInt());
      } else if (key == A0_KEY) {
        a0 = Optional.of(readRational(r));
      } else if (key == RHO_KEY) {
        rho = Optional.of(readRational(r));
      } else if (key == TAU_KEY) {
        tau = Optional.of(readRational(r));
      } else if (key == GOV_ACTION_LIFETIME_KEY) {
        lifetime = OptionalLong.of(r.readUInt());
      } else {
        r.skipValue();
      }
    }
    return new EnactedParamUpdate(nOpt, a0, rho, tau, lifetime);
  }

  /** {@code #6.30([uint, positive_int])} or {@code #6.30([uint, uint])} (conway.cddl:696, :472). */
  private static Ratio readRational(CborReader r) {
    long tag = r.readTag();
    if (tag != 30) {
      throw new IllegalArgumentException("expected a tag-30 rational, found tag " + tag);
    }
    if (r.readArrayHeader() != 2) {
      throw new IllegalArgumentException("a tag-30 rational is a two-element array");
    }
    long numerator = r.readUInt();
    long denominator = r.readUInt();
    return Ratio.of(numerator, denominator);
  }
}
