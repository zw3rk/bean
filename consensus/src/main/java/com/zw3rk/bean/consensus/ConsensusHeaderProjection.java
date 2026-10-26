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

import java.math.BigInteger;
import java.util.Objects;
import java.util.Optional;

/**
 * Supported JDK-only projection of immutable Praos-family header observations.
 *
 * <p>The consensus implementation retains {@link HeaderFacts} as its decode seam. This facade
 * deliberately copies those facts into a recursively closed public signature so external owners do
 * not compile against consensus implementation records.
 */
public record ConsensusHeaderProjection(
    Era era,
    long blockNo,
    long slot,
    Optional<byte[]> previousHash,
    byte[] headerHash,
    byte[] blockBodyHash,
    byte[] issuerPoolId,
    int protocolMajor,
    int protocolMinor,
    Optional<PraosCrypto> praosCrypto) {

  /** The provider's conservative bound for one Praos-family header. */
  public static final int MAX_HEADER_BYTES = HeaderFacts.MAX_HEADER_BYTES;

  /**
   * Praos-family eras understood by the immutable projection. A JDK-only mirror, by name, of {@link
   * HeaderFacts.Era}, which itself projects the canonical era registry; {@code
   * Regression_a_era_single_era_identity} fails if the constant sets drift (A-ERA).
   */
  public enum Era {
    SHELLEY,
    ALLEGRA,
    MARY,
    ALONZO,
    BABBAGE,
    CONWAY,
    DIJKSTRA
  }

  /** Praos-only cryptographic observations used by read-only projections. */
  public record PraosCrypto(
      byte[] vrfVkey,
      byte[] vrfProof,
      BigInteger leaderNatural,
      BigInteger nonceNatural,
      byte[] ocertHotVkey,
      long ocertKesPeriod,
      byte[] ocertSigma) {

    public PraosCrypto {
      vrfVkey = exactBytes(vrfVkey, 32, "VRF verification key");
      vrfProof = exactBytes(vrfProof, 80, "VRF proof");
      leaderNatural = nonNegative(leaderNatural, "leader natural");
      nonceNatural = nonNegative(nonceNatural, "nonce natural");
      ocertHotVkey = exactBytes(ocertHotVkey, 32, "operational certificate hot key");
      if (ocertKesPeriod < 0) {
        throw new IllegalArgumentException(
            "operational certificate KES period must be non-negative");
      }
      ocertSigma = exactBytes(ocertSigma, 64, "operational certificate sigma");
    }

    @Override
    public byte[] vrfVkey() {
      return vrfVkey.clone();
    }

    @Override
    public byte[] vrfProof() {
      return vrfProof.clone();
    }

    @Override
    public byte[] ocertHotVkey() {
      return ocertHotVkey.clone();
    }

    @Override
    public byte[] ocertSigma() {
      return ocertSigma.clone();
    }
  }

  public ConsensusHeaderProjection {
    era = Objects.requireNonNull(era, "era");
    if (blockNo < 0) {
      throw new IllegalArgumentException("block number must be non-negative");
    }
    if (slot < 0) {
      throw new IllegalArgumentException("slot must be non-negative");
    }
    previousHash = copyOptionalExact(previousHash, 32, "previous hash");
    headerHash = exactBytes(headerHash, 32, "header hash");
    blockBodyHash = exactBytes(blockBodyHash, 32, "block body hash");
    issuerPoolId = exactBytes(issuerPoolId, 28, "issuer pool id");
    // CON13-2: protocolMinor is the unsigned Word32 bit pattern (values in
    // 0x8000_0000..0xFFFF_FFFF read as negative ints); only the major is signed-checked.
    if (protocolMajor < 0) {
      throw new IllegalArgumentException("protocol major version must be non-negative");
    }
    praosCrypto = Objects.requireNonNull(praosCrypto, "praosCrypto");
  }

  /** The protocol minor as the unsigned {@code Word32} value, 0 .. 2<sup>32</sup>-1 (CON13-2). */
  public long protocolMinorWord32() {
    return Integer.toUnsignedLong(protocolMinor);
  }

  /** Decode a header using the era arm already established by its enclosing block. */
  public static ConsensusHeaderProjection decodeBlockArm(int blockArm, byte[] headerCbor) {
    return from(HeaderFacts.decodeBlockArm(blockArm, headerCbor));
  }

  /** Decode a header using its Hard Fork Combinator telescope index. */
  public static ConsensusHeaderProjection decodeTelescopeIndex(
      int telescopeIndex, byte[] headerCbor) {
    return from(HeaderFacts.decodeTelescopeIndex(telescopeIndex, headerCbor));
  }

  /** Decode one bounded Praos-family header. */
  public static ConsensusHeaderProjection decode(Era era, byte[] headerCbor) {
    Objects.requireNonNull(era, "era");
    return from(HeaderFacts.decode(HeaderFacts.Era.valueOf(era.name()), headerCbor));
  }

  /** Decode only the issuer pool id from a bounded header identified by its block arm. */
  public static byte[] issuerPoolId(int blockArm, byte[] headerCbor) {
    return HeaderFacts.issuerPoolId(blockArm, headerCbor);
  }

  @Override
  public Optional<byte[]> previousHash() {
    return previousHash.map(byte[]::clone);
  }

  @Override
  public byte[] headerHash() {
    return headerHash.clone();
  }

  @Override
  public byte[] blockBodyHash() {
    return blockBodyHash.clone();
  }

  @Override
  public byte[] issuerPoolId() {
    return issuerPoolId.clone();
  }

  private static ConsensusHeaderProjection from(HeaderFacts facts) {
    Optional<PraosCrypto> crypto =
        facts
            .praosCrypto()
            .map(
                value ->
                    new PraosCrypto(
                        value.vrfVkeyReadOnly(),
                        value.vrfProofReadOnly(),
                        value.leaderNatural(),
                        value.nonceNatural(),
                        value.ocertHotVkeyReadOnly(),
                        value.ocertKesPeriod(),
                        value.ocertSigmaReadOnly()));
    return new ConsensusHeaderProjection(
        Era.valueOf(facts.era().name()),
        facts.blockNo(),
        facts.slot(),
        facts.previousHashReadOnly(),
        facts.headerHashReadOnly(),
        facts.blockBodyHashReadOnly(),
        facts.issuerPoolIdReadOnly(),
        facts.protocolMajor(),
        facts.protocolMinor(),
        crypto);
  }

  private static Optional<byte[]> copyOptionalExact(
      Optional<byte[]> value, int length, String description) {
    Objects.requireNonNull(value, description);
    return value.map(bytes -> exactBytes(bytes, length, description));
  }

  private static byte[] exactBytes(byte[] value, int length, String description) {
    Objects.requireNonNull(value, description);
    if (value.length != length) {
      throw new IllegalArgumentException(description + " must be " + length + " bytes");
    }
    return value.clone();
  }

  private static BigInteger nonNegative(BigInteger value, String description) {
    Objects.requireNonNull(value, description);
    if (value.signum() < 0) {
      throw new IllegalArgumentException(description + " must be non-negative");
    }
    return value;
  }
}
