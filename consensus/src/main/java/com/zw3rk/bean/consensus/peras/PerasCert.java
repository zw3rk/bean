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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.Objects;

/**
 * A Peras certificate: upstream {@code PerasCert} ({@code Peras/Cert/V1.hs}), the 4-element CBOR
 * array {@code [roundNo, boostedBlock, voters, signature]} where {@code voters} is the compact
 * {@link PerasCertVoters} form {@code [bitmap, [vrfSig48...]]} and the signature is the 48-byte
 * aggregate BLS12-381 MinSig signature over the vote message. (Serialisation validates shape
 * only; the quorum/crypto verification of a certificate is Wave P1 work.)
 *
 * @param roundNo the election (round) identifier
 * @param boostedBlock the block this certificate boosts
 * @param voters the committee members who contributed, with their eligibility proofs
 * @param signature the 48-byte aggregate BLS signature
 */
public record PerasCert(
    PerasRoundNo roundNo, PerasBoostedBlock boostedBlock, PerasCertVoters voters, byte[] signature) {

  public PerasCert {
    Objects.requireNonNull(roundNo, "roundNo");
    Objects.requireNonNull(boostedBlock, "boostedBlock");
    Objects.requireNonNull(voters, "voters");
    signature =
        PerasCbor.requireFixedBytes(signature, PerasCbor.BLS_SIG_LEN, "Peras aggregate signature");
  }

  @Override
  public byte[] signature() {
    return signature.clone();
  }

  public CborWriter writeTo(CborWriter w) {
    w.writeArrayHeader(4);
    roundNo.writeTo(w);
    boostedBlock.writeTo(w);
    voters.writeTo(w);
    w.writeBytes(signature);
    return w;
  }

  public static PerasCert readFrom(CborReader r) {
    PerasCbor.requireArray(r, 4, "PerasCert");
    PerasRoundNo roundNo = PerasRoundNo.readFrom(r);
    PerasBoostedBlock boostedBlock = PerasBoostedBlock.readFrom(r);
    PerasCertVoters voters = PerasCertVoters.readFrom(r);
    byte[] signature =
        PerasCbor.readFixedBytes(r, PerasCbor.BLS_SIG_LEN, "Peras aggregate signature");
    return new PerasCert(roundNo, boostedBlock, voters, signature);
  }

  public byte[] encode() {
    return writeTo(new CborWriter(256)).toByteArray();
  }

  public static PerasCert decode(byte[] encoded) {
    CborReader r = PerasCbor.reader(encoded);
    PerasCert cert = readFrom(r);
    PerasCbor.requireExhausted(r, "PerasCert");
    return cert;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof PerasCert that
        && roundNo.equals(that.roundNo)
        && boostedBlock.equals(that.boostedBlock)
        && voters.equals(that.voters)
        && Arrays.equals(signature, that.signature);
  }

  @Override
  public int hashCode() {
    int result = Objects.hash(roundNo, boostedBlock, voters);
    return 31 * result + Arrays.hashCode(signature);
  }
}
