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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable observations from a bounded Praos-family header.
 *
 * <p>This is the narrow, decode-only boundary for consumers that need stable header facts without
 * depending on the node's validation records or leader-election implementation. Its public
 * signature contains only JDK and nested {@code HeaderFacts} types. All byte arrays are copied on
 * construction and access.
 */
public record HeaderFacts(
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

  /** A conservative ceiling above every currently supported Praos-family wire header. */
  public static final int MAX_HEADER_BYTES = 4 * 1024;

  /**
   * Praos-family eras identified by their HFC telescope index and cardanoBlock wire arm.
   *
   * <p>This is a JDK-only projection of the canonical era registry ({@link
   * com.zw3rk.bean.network.protocols.era.Era}), not a second source of truth (A-ERA): each constant
   * names a registry era, and its telescope index, block arm and header family (via {@link
   * ConsensusProtocol#forEra}) are read from there. A constant without a registry counterpart fails
   * class initialisation.
   */
  public enum Era {
    SHELLEY,
    ALLEGRA,
    MARY,
    ALONZO,
    BABBAGE,
    CONWAY,
    DIJKSTRA;

    private final int telescopeIndex;
    private final int blockArm;
    private final Family family;

    Era() {
      com.zw3rk.bean.network.protocols.era.Era canonical =
          com.zw3rk.bean.network.protocols.era.Era.valueOf(name());
      this.telescopeIndex = canonical.telescopeIndex();
      this.blockArm = canonical.blockArm();
      this.family =
          switch (ConsensusProtocol.forEra(canonical)) {
            case TPRAOS -> Family.TPRAOS;
            case PRAOS -> Family.PRAOS;
            case BYRON_OBFT ->
                throw new IllegalStateException(name() + " has no Praos-family header");
          };
    }

    private static Era fromWireIndex(int index, boolean telescope) {
      for (Era era : values()) {
        if ((telescope ? era.telescopeIndex : era.blockArm) == index) {
          return era;
        }
      }
      throw new IllegalArgumentException(
          "not a Praos-family " + (telescope ? "telescope index: " : "block arm: ") + index);
    }
  }

  private enum Family {
    TPRAOS,
    PRAOS
  }

  /**
   * Praos-only observations used by read-only API projections.
   *
   * <p>Praos has one certified VRF result. The leader and nonce naturals are derived from that
   * output in their respective {@code "L"} and {@code "N"} domains; both retain the same proof.
   */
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

    byte[] vrfVkeyReadOnly() {
      return vrfVkey;
    }

    byte[] vrfProofReadOnly() {
      return vrfProof;
    }

    byte[] ocertHotVkeyReadOnly() {
      return ocertHotVkey;
    }

    byte[] ocertSigmaReadOnly() {
      return ocertSigma;
    }
  }

  public HeaderFacts {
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

  /**
   * Decode a header using the era arm already established by its enclosing block.
   *
   * @throws IllegalArgumentException if the arm is not Praos-family or the header is invalid
   */
  public static HeaderFacts decodeBlockArm(int blockArm, byte[] headerCbor) {
    return decode(Era.fromWireIndex(blockArm, false), headerCbor);
  }

  /**
   * Decode a header using its Hard Fork Combinator telescope index.
   *
   * @throws IllegalArgumentException if the index is not Praos-family or the header is invalid
   */
  public static HeaderFacts decodeTelescopeIndex(int telescopeIndex, byte[] headerCbor) {
    return decode(Era.fromWireIndex(telescopeIndex, true), headerCbor);
  }

  /**
   * Decode only the issuer pool id from a bounded header identified by its block arm.
   *
   * <p>This avoids computing the full header hash and Praos projection when a historical fold only
   * needs {@code Blake2b-224(issuer cold verification key)}. The returned array is newly owned by
   * the caller.
   *
   * @throws IllegalArgumentException if the arm is not Praos-family or the header is invalid
   */
  public static byte[] issuerPoolId(int blockArm, byte[] headerCbor) {
    Era era = Era.fromWireIndex(blockArm, false);
    byte[] ownedHeader = ownedHeader(headerCbor);
    byte[] issuerVkey =
        switch (era.family) {
          case TPRAOS -> TPraosHeader.decode(ownedHeader).issuerVkey();
          case PRAOS -> PraosHeader.decode(ownedHeader).issuerVkey();
        };
    return Blake2b.hash224(issuerVkey);
  }

  /**
   * Decode one bounded Praos-family header.
   *
   * @throws IllegalArgumentException if the bytes exceed {@link #MAX_HEADER_BYTES}, are malformed,
   *     truncated, or do not have the selected era's TPraos/Praos shape
   */
  public static HeaderFacts decode(Era era, byte[] headerCbor) {
    Objects.requireNonNull(era, "era");
    byte[] ownedHeader = ownedHeader(headerCbor);
    byte[] headerHash = headerHash(era, ownedHeader);
    return switch (era.family) {
      case TPRAOS -> fromTPraos(era, headerHash, TPraosHeader.decode(ownedHeader));
      case PRAOS -> fromPraos(era, headerHash, PraosHeader.decode(ownedHeader));
    };
  }

  /**
   * The block's identity hash for {@code era}: Blake2b-256 of the header bytes — except a Dijkstra
   * header under {@link PraosHeaderCodec.Rules#W49}, which hashes as Blake2b-256 over the original
   * {@code header_body} bytes followed by the raw KES signature (cardano-ledger {@code 40ab7c15},
   * for the Leios header at protocol version 12+). The bytes are re-read with the full codec, as in
   * {@link BlockHeader#headerHash}.
   */
  private static byte[] headerHash(Era era, byte[] ownedHeader) {
    if (era == Era.DIJKSTRA && PraosHeaderCodec.rules() == PraosHeaderCodec.Rules.W49) {
      PraosHeaderCodec.Header full =
          PraosHeaderCodec.read(
              new CborReader(MemorySegment.ofArray(ownedHeader)),
              BlockHeader.DIJKSTRA_ERA,
              PraosHeaderCodec.Rules.W49);
      return PraosHeaderCodec.w49DijkstraHeaderHash(full.bodyBytes(), full.kesSignature());
    }
    return Blake2b.hash256(ownedHeader);
  }

  private static byte[] ownedHeader(byte[] headerCbor) {
    Objects.requireNonNull(headerCbor, "headerCbor");
    if (headerCbor.length == 0) {
      throw new IllegalArgumentException("header is empty");
    }
    if (headerCbor.length > MAX_HEADER_BYTES) {
      throw new IllegalArgumentException(
          "header exceeds " + MAX_HEADER_BYTES + "-byte observation ceiling");
    }

    byte[] ownedHeader = headerCbor.clone();
    requireOneCompleteCborItem(ownedHeader);
    return ownedHeader;
  }

  private static HeaderFacts fromTPraos(Era era, byte[] headerHash, TPraosHeader header) {
    return new HeaderFacts(
        era,
        header.blockNo(),
        header.slot(),
        header.prevHash(),
        headerHash,
        header.blockBodyHash(),
        Blake2b.hash224(header.issuerVkey()),
        header.protocolMajor(),
        header.protocolMinor(),
        Optional.empty());
  }

  private static HeaderFacts fromPraos(Era era, byte[] headerHash, PraosHeader header) {
    byte[] vrfOutput = header.vrfResult().output();
    PraosCrypto crypto =
        new PraosCrypto(
            header.vrfVkey(),
            header.vrfResult().proof(),
            LeaderElection.leaderValue(vrfOutput),
            new BigInteger(1, Nonce.fromVrfOutput(vrfOutput).value()),
            header.ocertHotVkey(),
            header.ocertKesPeriod(),
            header.ocertSigma());
    return new HeaderFacts(
        era,
        header.blockNo(),
        header.slot(),
        header.prevHash(),
        headerHash,
        header.blockBodyHash(),
        Blake2b.hash224(header.issuerVkey()),
        header.protocolMajor(),
        header.protocolMinor(),
        Optional.of(crypto));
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

  Optional<byte[]> previousHashReadOnly() {
    return previousHash;
  }

  byte[] headerHashReadOnly() {
    return headerHash;
  }

  byte[] blockBodyHashReadOnly() {
    return blockBodyHash;
  }

  byte[] issuerPoolIdReadOnly() {
    return issuerPoolId;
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

  private static void requireOneCompleteCborItem(byte[] headerCbor) {
    try {
      CborReader reader = new CborReader(MemorySegment.ofArray(headerCbor));
      reader.skipValue();
      if (reader.hasRemaining()) {
        throw new IllegalArgumentException("trailing bytes after header");
      }
    } catch (IllegalArgumentException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("malformed header CBOR", e);
    }
  }
}
