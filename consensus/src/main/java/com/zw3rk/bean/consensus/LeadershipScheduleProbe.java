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
package com.zw3rk.bean.consensus;

import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * A narrow, offline leadership-schedule probe over the production forge predicate.
 *
 * <p>Operator tools supply already parsed consensus inputs and receive only the winning slots; the
 * active producer's schedule/provider/runtime types remain private to node wiring.
 */
public final class LeadershipScheduleProbe {

  private LeadershipScheduleProbe() {}

  /**
   * One pool's immutable leadership inputs for the half-open range {@code
   * [fromInclusive,toExclusive)}.
   */
  public record Request(
      long fromInclusive,
      long toExclusive,
      byte[] epochNonce,
      byte[] vrfSecretKey,
      Ratio sigma,
      Ratio activeSlotCoefficient) {

    public Request {
      Objects.requireNonNull(epochNonce, "epochNonce");
      Objects.requireNonNull(vrfSecretKey, "vrfSecretKey");
      Objects.requireNonNull(sigma, "sigma");
      Objects.requireNonNull(activeSlotCoefficient, "activeSlotCoefficient");
      if (fromInclusive < 0) {
        throw new IllegalArgumentException("fromInclusive must be non-negative");
      }
      if (toExclusive < fromInclusive) {
        throw new IllegalArgumentException("toExclusive must not precede fromInclusive");
      }
      if (epochNonce.length != 32) {
        throw new IllegalArgumentException("epoch nonce must be 32 bytes");
      }
      if (vrfSecretKey.length != SodiumVrf.SECRET_KEY_SIZE) {
        throw new IllegalArgumentException(
            "VRF secret key must be " + SodiumVrf.SECRET_KEY_SIZE + " bytes");
      }
      if (sigma.compareTo(Ratio.ZERO) < 0 || sigma.compareTo(Ratio.ONE) > 0) {
        throw new IllegalArgumentException("sigma must be in [0,1]");
      }
      if (activeSlotCoefficient.compareTo(Ratio.ZERO) < 0
          || activeSlotCoefficient.compareTo(Ratio.ONE) > 0) {
        throw new IllegalArgumentException("active-slot coefficient must be in [0,1]");
      }
      epochNonce = epochNonce.clone();
      vrfSecretKey = vrfSecretKey.clone();
    }

    /** A fresh copy of the epoch nonce. */
    @Override
    public byte[] epochNonce() {
      return epochNonce.clone();
    }

    /** A fresh copy of the VRF secret key. */
    @Override
    public byte[] vrfSecretKey() {
      return vrfSecretKey.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Request request
          && fromInclusive == request.fromInclusive
          && toExclusive == request.toExclusive
          && Arrays.equals(epochNonce, request.epochNonce)
          && Arrays.equals(vrfSecretKey, request.vrfSecretKey)
          && sigma.equals(request.sigma)
          && activeSlotCoefficient.equals(request.activeSlotCoefficient);
    }

    @Override
    public int hashCode() {
      int result = Objects.hash(fromInclusive, toExclusive, sigma, activeSlotCoefficient);
      result = 31 * result + Arrays.hashCode(epochNonce);
      return 31 * result + Arrays.hashCode(vrfSecretKey);
    }
  }

  /** The immutable slots that led within the requested range. */
  public record Result(List<Long> leaderSlots) {
    public Result {
      leaderSlots = List.copyOf(leaderSlots);
    }
  }

  /**
   * Sweep the request's half-open range through the exact predicate used by the production forge.
   */
  public static Result probe(Request request) {
    Objects.requireNonNull(request, "request");
    List<Long> leaders = new ArrayList<>();
    for (long slot = request.fromInclusive(); slot < request.toExclusive(); slot++) {
      if (BlockForge.leadsSlot(
          slot,
          request.epochNonce,
          request.vrfSecretKey,
          request.sigma(),
          request.activeSlotCoefficient())) {
        leaders.add(slot);
      }
    }
    return new Result(leaders);
  }
}
