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
package com.zw3rk.bean.consensus.peras;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.SnapshotPerasState;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * The peras state stored in the extended ledger state: upstream {@code PerasState} ({@code
 * Ledger/Peras.hs}), whose CBOR form is the 2-element array {@code [perasEpochContextResolver,
 * StrictMaybe(latestPerasCertOnChainRound)]} — carried here as element 3 of {@code
 * ExtLedgerState}, never as an element of the Shelley ledger state (whose element 3 is Leios's
 * cumulative-tx-bytes counter).
 *
 * <p>The epoch-context resolver (the two-epoch committee window; upstream {@code
 * PerasEpochContextResolver} in {@code Peras/Context.hs}: {@code [0, reasonBytes]} for the error
 * form — the reason is a CBOR <b>byte string</b> ({@code ByteString.pack reason}), major type 2 —
 * {@code [1, curr, prev]} for the two-epoch form, each epoch {@code PerasEnabled} being {@code
 * []} ({@code NoPerasEnabled}) or {@code [ctx]} ({@code PerasEnabled ctx}), per the derived
 * {@code ToCBOR}/{@code FromCBOR} of {@code Maybe}) is kept as its <b>verbatim encoded CBOR
 * item</b> in Wave P0;
 * decoding its committee contents is Wave P1 work. The shape check here is exactly the upstream
 * tag/length discipline and nothing deeper, so a resolver written by any consensus version
 * round-trips byte-identically until then.
 *
 * @param resolverRaw the verbatim CBOR encoding of {@code PerasEpochContextResolver}
 * @param latestPerasCertOnChainRound the youngest Peras certificate round on the preferred chain
 */
public record PerasState(byte[] resolverRaw, OptionalLong latestPerasCertOnChainRound) {

  /** The {@code NoPerasEnabled/NoPerasEnabled} resolver encoding: {@code [1, [], []]} ({@code 83 01 80 80}). */
  public static final byte[] DEFAULT_RESOLVER_RAW = SnapshotPerasState.DEFAULT.resolverRaw();

  /** Upstream's {@code defaultPerasState}: disabled resolver, no cert round on chain yet. */
  public static final PerasState DEFAULT = new PerasState(DEFAULT_RESOLVER_RAW, OptionalLong.empty());

  public PerasState {
    Objects.requireNonNull(latestPerasCertOnChainRound, "latestPerasCertOnChainRound");
    resolverRaw = PerasCbor.requireFixedBytesNonEmpty(resolverRaw, "resolver");
    validateResolverShape(resolverRaw);
  }

  /** A state with the default (disabled) resolver and no cert round on chain. */
  public static PerasState absent() {
    return DEFAULT;
  }

  /** Convert the ledger snapshot's view of this state (same verbatim-resolver discipline). */
  public static PerasState fromSnapshot(SnapshotPerasState snapshot) {
    Objects.requireNonNull(snapshot, "snapshot");
    return new PerasState(snapshot.resolverRaw(), snapshot.latestPerasCertOnChainRound());
  }

  /** The ledger snapshot's view of this state. */
  public SnapshotPerasState toSnapshot() {
    return new SnapshotPerasState(resolverRaw, latestPerasCertOnChainRound);
  }

  @Override
  public byte[] resolverRaw() {
    return resolverRaw.clone();
  }

  /**
   * The shallow upstream shape discipline on a resolver item: a definite array of length 2 with
   * tag 0 (then a byte-string reason) or of length 3 with tag 1 (then two epoch items, each a
   * 0-element array {@code []} for {@code NoPerasEnabled} or a 1-element array {@code [ctx]} for
   * {@code PerasEnabled ctx}). Anything else — including trailing bytes — is refused.
   */
  static void validateResolverShape(byte[] raw) {
    CborReader r = new CborReader(MemorySegment.ofArray(raw));
    try {
      long arity = r.readArrayHeader();
      long tag = r.readUInt();
      if (arity == 2 && tag == 0) {
        // PerasEpochContextResolverError reason: ByteString.pack reason — a CBOR byte string.
        if (r.peekMajorType() != 2) {
          throw new IllegalArgumentException(
              "PerasEpochContextResolver error reason must be a byte string");
        }
        r.readByteString();
      } else if (arity == 3 && tag == 1) {
        for (int i = 0; i < 2; i++) {
          byte[] epoch = CborSegments.bytes(r.readRawItem());
          CborReader epochReader = new CborReader(MemorySegment.ofArray(epoch));
          long epochArity = epochReader.readArrayHeader();
          if (epochArity != 0 && epochArity != 1) {
            throw new IllegalArgumentException(
                "PerasEpochContextResolver epoch must be [] (NoPerasEnabled) or [ctx]"
                    + " (PerasEnabled), got arity "
                    + (epochArity < 0 ? "indefinite" : epochArity));
          }
        }
      } else {
        throw new IllegalArgumentException(
            "PerasEpochContextResolver: unexpected list length and tag: (" + arity + ", " + tag + ")");
      }
      if (r.hasRemaining()) {
        throw new IllegalArgumentException("PerasEpochContextResolver: trailing bytes");
      }
    } catch (RuntimeException e) {
      if (e instanceof IllegalArgumentException && !(e instanceof CborException)) {
        throw (IllegalArgumentException) e;
      }
      throw new IllegalArgumentException("malformed PerasEpochContextResolver item", e);
    }
  }

  public CborWriter writeTo(CborWriter w) {
    w.writeArrayHeader(2);
    w.writeEncoded(resolverRaw);
    // encodeStrictMaybe = encodeMaybe: SNothing = [], SJust r = [r].
    w.writeArrayHeader(latestPerasCertOnChainRound.isPresent() ? 1 : 0);
    if (latestPerasCertOnChainRound.isPresent()) {
      w.writeUInt(latestPerasCertOnChainRound.getAsLong());
    }
    return w;
  }

  public static PerasState readFrom(CborReader r) {
    PerasCbor.requireArray(r, 2, "PerasState");
    byte[] resolverRaw = CborSegments.bytes(r.readRawItem());
    long maybeArity = r.readArrayHeader();
    OptionalLong latest;
    if (maybeArity == 0) {
      latest = OptionalLong.empty(); // [] = SNothing
    } else if (maybeArity == 1) {
      latest = OptionalLong.of(r.readUInt()); // [r] = SJust r
    } else {
      throw new CborException(
          "PerasState: StrictMaybe latestPerasCertOnChainRound must be [] or [round], got "
              + (maybeArity < 0 ? "an indefinite-length array" : maybeArity));
    }
    try {
      return new PerasState(resolverRaw, latest);
    } catch (IllegalArgumentException invalid) {
      throw new CborException("PerasState: " + invalid.getMessage(), invalid);
    }
  }

  public byte[] encode() {
    return writeTo(new CborWriter(32)).toByteArray();
  }

  public static PerasState decode(byte[] encoded) {
    CborReader r = PerasCbor.reader(encoded);
    PerasState state = readFrom(r);
    PerasCbor.requireExhausted(r, "PerasState");
    return state;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof PerasState that
        && Arrays.equals(resolverRaw, that.resolverRaw)
        && latestPerasCertOnChainRound.equals(that.latestPerasCertOnChainRound);
  }

  @Override
  public int hashCode() {
    return 31 * Arrays.hashCode(resolverRaw) + latestPerasCertOnChainRound.hashCode();
  }
}
