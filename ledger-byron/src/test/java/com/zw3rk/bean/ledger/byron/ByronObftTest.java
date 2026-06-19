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
package com.zw3rk.bean.ledger.byron;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Byron OBFT block-signature verification (genesis-sync M8.5) on real preprod Byron blocks: the
 * delegate's Ed25519 signature over the reconstructed to-sign verifies (heavyweight delegation),
 * and a wrong protocol magic — which changes the {@code SignBlock} sign-tag — is rejected. The
 * genesis EBB carries no block signature and verifies trivially. preprod's protocol magic is 1.
 */
final class ByronObftTest {

  private static final long PREPROD_MAGIC = 1;

  private static byte[] block(int i) throws IOException {
    try (InputStream in =
        ByronObftTest.class.getResourceAsStream("/byron/preprod-byron-block-" + i + ".cbor")) {
      if (in == null) {
        throw new IllegalStateException("fixture not found: block " + i);
      }
      return in.readAllBytes();
    }
  }

  @Test
  void verifiesRealMainBlockDelegateSignatures() throws IOException {
    for (int i = 1; i <= 4; i++) {
      assertTrue(
          ByronObft.verifyBlockSignature(block(i), PREPROD_MAGIC).isValid(),
          "main block " + i + " delegate signature must verify");
    }
  }

  @Test
  void treatsTheEbbAsUnsigned() throws IOException {
    assertTrue(
        ByronObft.verifyBlockSignature(block(0), PREPROD_MAGIC).isValid(),
        "the genesis EBB has no block signature (deterministic boundary block)");
  }

  @Test
  void rejectsAWrongProtocolMagic() throws IOException {
    // The protocol magic is part of the SignBlock tag, so a wrong magic yields a different signed
    // message and the (otherwise valid) signature no longer verifies.
    assertInstanceOf(
        ByronObft.ObftResult.InvalidSignature.class,
        ByronObft.verifyBlockSignature(block(1), 2),
        "a wrong protocol magic must fail signature verification");
  }

  // The 7 preprod Byron genesis delegate key hashes (bootStakeholders), sorted ascending — the
  // round-robin schedule indexes this list. From preprod byron-genesis.json.
  private static final List<String> PREPROD_GENESIS_KEY_HASHES =
      List.of(
          "05d1c10e4bf3cdd4de54712531c53be75a1609b25f396ffbbe5becf1",
          "3bf1193b19be416283b8c0516d2f8b80939ffccb1c9b05946f54c83a",
          "7bdd769bd872e8e6336c23f1e566c19a96e72137174b891fad9f4b99",
          "9ddc1e29c59df0ddd9347fe8b8a736d247f286414684eddc02885348",
          "a118c0d2737c8a77c0d982a0d299bc42614cea4e0c23614ba24a05ca",
          "b0b2df3c9cf4dfe2ae04409913b3c3125509acbbfa0722449570aaeb",
          "e0a65f21229e44c2bf6eec5b14e2775003b674ae53de18d22814346a");

  private static final long PREPROD_BYRON_SLOTS_PER_EPOCH = 21_600; // 10·k (k=2160)

  private static List<byte[]> sortedGenesisKeyHashes() {
    List<byte[]> hashes = new ArrayList<>();
    for (String h : PREPROD_GENESIS_KEY_HASHES) {
      hashes.add(HexFormat.of().parseHex(h));
    }
    return hashes; // already sorted ascending
  }

  @Test
  void verifiesFullObftAgainstTheGenesisDelegates() throws IOException {
    List<byte[]> genesis = sortedGenesisKeyHashes();
    // EBB: deterministic boundary block, no leader signature.
    assertTrue(
        ByronObft.verify(block(0), PREPROD_MAGIC, genesis, PREPROD_BYRON_SLOTS_PER_EPOCH)
            .isValid());
    // Main blocks: delegate sig + cert + issuer is the round-robin slot leader, all verify.
    for (int i = 1; i <= 4; i++) {
      assertTrue(
          ByronObft.verify(block(i), PREPROD_MAGIC, genesis, PREPROD_BYRON_SLOTS_PER_EPOCH)
              .isValid(),
          "full OBFT (sig + cert + genesis membership + slot leader) must hold for main block "
              + i);
    }
  }

  @Test
  void rejectsWhenTheIssuerIsNotTheSlotLeader() throws IOException {
    // The genesis key hashes must be in canonical (sorted) order — the round-robin indexes them.
    // A wrong order makes the issuer no longer match the slot's computed leader.
    List<byte[]> reversed = new ArrayList<>(sortedGenesisKeyHashes());
    Collections.reverse(reversed);
    assertInstanceOf(
        ByronObft.ObftResult.NotSlotLeader.class,
        ByronObft.verify(block(1), PREPROD_MAGIC, reversed, PREPROD_BYRON_SLOTS_PER_EPOCH),
        "a block whose issuer is not the slot's round-robin leader must be rejected");
  }
}
