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
package com.zw3rk.bean.testkit;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.HexFormat;

/**
 * The cardano-ledger Shelley serialization golden that carries a bootstrap witness.
 *
 * <p>Provenance: {@code cardano-ledger@9edd1c664054803348e5f9edfa13529e4e844284}, path {@code
 * eras/shelley/impl/golden/tx.cbor}. The pinned ledger's {@code exampleBootstrapWitness} creates it
 * with cardano-base's Byron extended-key implementation. Keep this byte-exact: it is an external
 * oracle for the key-2 wire fields and Byron address-root domain. The final serialized body is
 * deliberately not a signature-valid transaction fixture: the pinned {@code Examples.hs} says its
 * examples are for serialization only, and {@code exampleShelleyTx} changes the body after the base
 * witnesses are built. {@link #signedBodyHash()} is the independently verified hash of the original
 * {@code exampleShelleyBasedTx} body that the witness signs, before those changes.
 */
public final class PinnedBootstrapWitnessFixture {

  public static final String LEDGER_REVISION = "9edd1c664054803348e5f9edfa13529e4e844284";

  private static final byte[] SIGNED_BODY_HASH =
      HexFormat.of().parseHex("aa38639f49a0bacf6bbac9185f02383abc78aa49bceecfd3864c19ae88e02b48");

  private static final byte[] TRANSACTION =
      HexFormat.of()
          .parseHex(
              """
              83a80081825820ee155ace9c40292074cb6aff8c9ccdd273c81648ff1149ef36bcea6ebb8a3e2500018482583900cb9358529df4729c3246a2a033cb9821abbfd16de4888005904abc410d6a577e9441ad8ed9663931906e4d43ece8f82c712b1d0235affb061a000186a082582040cb9358529df4729c3246a2a033cb9821abbfd16de4888005904abc410a00001a000186a082581d60cb9358529df4729c3246a2a033cb9821abbfd16de4888005904abc411a000186a082584782d818583d83581c239e480f0260bfe927d69166886a0315eee294eec1098977656f8e10a20157566120636f6d70726573736564206c656e6e612e706e67024100001a359e595f1a000186a00203030a04898a03581c0d6a577e9441ad8ed9663931906e4d43ece8f82c712b1d0235affb065820c5e21ab1c9f6022d81c3b25e3436cb7f1df77f9652ae3e1310c28e621dd87b4c0105d81e82010a581de00d6a577e9441ad8ed9663931906e4d43ece8f82c712b1d0235affb0681581c0d6a577e9441ad8ed9663931906e4d43ece8f82c712b1d0235affb06838400190bb8440100007f50b80d01200000000000000000010000008301190bb97172656c61792e6578616d706c652e636f6d82027172656c61792e6578616d706c652e636f6d826e636f6e73656e7375732e706f6f6c427b7d8304581c0d6a577e9441ad8ed9663931906e4d43ece8f82c712b1d0235affb06028405581cb16b56f5ec064be6ac3cab6035efae86b366cc3dc4a0d571603d70e5581c65fc709a5e019b8aba76f6977c1c8770e4b36fa76f434efc588747b75820c5e21ab1c9f6022d81c3b25e3436cb7f1df77f9652ae3e1310c28e621dd87b4c82068200a18200581c008b47844d92812fc30d1f0ac9b6fbf38778ccba9db8312ad90790790182068201a18200581c8a95c8ed588306ea88860b54eb0c65e77dfab999789cc5e6ca00879901820682000182008200581c0d6a577e9441ad8ed9663931906e4d43ece8f82c712b1d0235affb0682018201581ce0a714319812c3f773ba04ec5d6b3ffcd5aad85006805b047b08254183028200581c0d6a577e9441ad8ed9663931906e4d43ece8f82c712b1d0235affb06581c0d6a577e9441ad8ed9663931906e4d43ece8f82c712b1d0235affb0605a1581de00d6a577e9441ad8ed9663931906e4d43ece8f82c712b1d0235affb0618640682a1581ce0a714319812c3f773ba04ec5d6b3ffcd5aad85006805b047b082541a104190fa00a07582032e93baec5fceec344438f8a01e295503a3e0669cefe44ed9af8d8f3e5de1347a300828258208a88e3dd7409f195fd52db2d3cba5d72ca6709bf1d94121bf3748801b40f6f5c5840cc54e9dda58bcccd63b65194fcbd34f9363fba4be91320dad814cd37e3d2a5a6ebb33e41857657e974034e8f69736330a1f70f780b33c0f32fe5cb6844ffaa028258203b6a27bcceb6a42d62a3a8d02a6f0d73653215771de243a63ac048a18b59da2958400f6ddab976bf90575cdf7bfc356c0b81120195b70a260f68ce18a309e3df4440ec5d03de336a8435f4a29ce802f2a3f6f1d69282526cc009193c3e02865de8040181830302838200581c0d94e174732ef9aae73f395ab44507bfa983d65023c11a951f0c32e48201828200581ce0a714319812c3f773ba04ec5d6b3ffcd5aad85006805b047b0825418200581ca646474b8f5431261506b6c273d307c7569a4eb6c96b42dd4a29520a8202828200581cb16b56f5ec064be6ac3cab6035efae86b366cc3dc4a0d571603d70e58200581c65fc709a5e019b8aba76f6977c1c8770e4b36fa76f434efc588747b702818458204f483e905800b6b5fb9bea5b9ae5576d6cbd5afe4a1ae7850d1477914ea368225840371b083e53df4370bb874b394943390f01fe3913f4649af33726096a01c94de815836c91dcf5847a62e8808a71547fd07330226e4d33799a696c04c85f86dc005820a388079e79ea1a8a2d38cd90da27cd506c2f1f964d43afe7b7079318924cac4d581da20157566120636f6d70726573736564206c656e6e612e706e67024100a50166737472696e670245627974657303010482010205a1034162
              """
                  .replaceAll("\\s", ""));

  private PinnedBootstrapWitnessFixture() {}

  /** A defensive copy of the complete pinned three-field Shelley transaction. */
  public static byte[] transaction() {
    return TRANSACTION.clone();
  }

  /** The exact final serialized transaction-body bytes in the golden. */
  public static byte[] body() {
    return item(0);
  }

  /** The exact witness-set bytes, including witness-set key 2. */
  public static byte[] witnessSet() {
    return item(1);
  }

  /**
   * The original base-body hash signed by the golden bootstrap witness.
   *
   * <p>This reconstructs the body before {@code exampleShelleyTx} applies its documented
   * post-witness TTL, fee, update, and certificate changes. OpenSSL independently verified the
   * pinned Ed25519 signature over these exact 32 bytes.
   */
  public static byte[] signedBodyHash() {
    return SIGNED_BODY_HASH.clone();
  }

  private static byte[] item(int wanted) {
    CborReader reader = new CborReader(MemorySegment.ofArray(TRANSACTION));
    long arity = reader.readArrayHeader();
    if (arity != 3) {
      throw new IllegalStateException("pinned Shelley transaction must have three fields");
    }
    for (int index = 0; index < wanted; index++) {
      reader.skipValue();
    }
    return reader.readRawItem().toArray(ValueLayout.JAVA_BYTE);
  }
}
