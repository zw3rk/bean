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
package com.zw3rk.bean.wallet.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Byte-exact BIP32-Ed25519 / CIP-1852 (Icarus) vectors.
 *
 * <p><b>Provenance (authoritative).</b> The canonical cardano-addresses golden
 * {@code TestVector} for the "art forum devote …" recovery phrase — from
 * {@code IntersectMBO/cardano-addresses}, directory
 * {@code test/golden/addresses_art_forum_devote_street_sure_rather_head_chuckle_guard_poverty_release_quote_oak_craft_enemy}
 * and {@code test/golden/inspects…} (Apache-2.0). The bech32 key material (root_xsk, addr_xsk,
 * addr_xvk) was decoded to raw bytes; the spending/stake key hashes come from the {@code inspect}
 * golden. This pins the whole chain — Icarus master generation, three hardened levels, two
 * non-hardened levels, {@code A = [kL]·B} public-key derivation, and the resulting enterprise/base
 * addresses — against the reference implementation used by Daedalus/Yoroi/Eternl.
 */
final class Bip32Ed25519VectorTest {

  private static final HexFormat HEX = HexFormat.of();

  private static final String MNEMONIC =
      "art forum devote street sure rather head chuckle guard poverty release quote oak craft enemy";

  /** BIP-39 entropy the 15-word phrase encodes (recovered by {@link Bip39#mnemonicToEntropy}). */
  private static final String ENTROPY = "0ccb74f36b7da1649a8144675522d4d8097c6412";

  /** root_xsk (kL‖kR‖chainCode) — the Icarus master extended private key. */
  private static final String ROOT_KL =
      "b8f2bece9bdfe2b0282f5bad705562ac996efb6af96b648f4445ec44f47ad95c";
  private static final String ROOT_KR =
      "10e3d72f26ed075422a36ed8585c745a0e1150bcceba2357d058636991f38a37";
  private static final String ROOT_CC =
      "91e248de509c070d812ab2fda57860ac876bc489192c1ef4ce253c197ee219a4";

  /** addr_xsk / addr_xvk at m/1852'/1815'/0'/0/0. */
  private static final String ADDR0_KL =
      "48918f96db7ed99549d9380cccc755769792b02d6ddc17510774e5fe077bd95c";
  private static final String ADDR0_KR =
      "60b5bdd4ba8f9bd0dbbfa03686e0a5876720392c17b905bcd150a359e6dc652c";
  private static final String ADDR0_CC =
      "af83bb96fb37877523e81074533fd5775e7709a34ce5b62d35a98e26dac13617";
  private static final String ADDR0_PUBKEY =
      "489ef28ea97f719ee7768645fc74b811c271e5d7ef06c2310854db30158e945d";

  /** Blake2b-224 key hashes (cardano-addresses `inspect` golden). */
  private static final String PAYMENT_KEY_HASH =
      "79467c69a9ac66280174d09d62575ba955748b21dec3b483a9469a65";
  private static final String STAKE_KEY_HASH =
      "cc339a35f9e0fe039cf510c761d4dd29040c48e9657fdac7e9c01d94";

  // The cardano-addresses golden emits its address strings for the test network tags 0/3/6 (not
  // real mainnet), so only the network-tag-0 (testnet) strings are reproducible with bean's
  // AddressBuilder(NETWORK_TESTNET). The mainnet encoding is exercised by AddressBuilder's own tests;
  // here the authoritative derivation output is pinned by the key hashes above.
  private static final String ENTERPRISE_TESTNET =
      "addr_test1vpu5vlrf4xkxv2qpwngf6cjhtw542ayty80v8dyr49rf5eg57c2qv";
  private static final String BASE_TESTNET =
      "addr_test1qpu5vlrf4xkxv2qpwngf6cjhtw542ayty80v8dyr49rf5e"
          + "wvxwdrt70qlcpeeagscasafhffqsxy36t90ldv06wqrk2qum8x5w";

  private static byte[] hex(String s) {
    return HEX.parseHex(s);
  }

  @Test
  void mnemonicRecoversTheExactEntropy() {
    assertArrayEquals(hex(ENTROPY), Bip39.mnemonicToEntropy(MNEMONIC));
  }

  @Test
  void icarusMasterKeyMatchesRootXsk() {
    ExtendedKey root = Bip32Ed25519.fromEntropy(hex(ENTROPY));
    assertArrayEquals(hex(ROOT_KL), root.kL(), "master kL");
    assertArrayEquals(hex(ROOT_KR), root.kR(), "master kR");
    assertArrayEquals(hex(ROOT_CC), root.chainCode(), "master chain code");
  }

  @Test
  void masterKeyIsClampedIcarusStyle() {
    byte[] kL = Bip32Ed25519.fromEntropy(hex(ENTROPY)).kL();
    assertEquals(0, kL[0] & 0x07, "low 3 bits of kL[0] cleared");
    assertEquals(0, kL[31] & 0x80, "top bit of kL[31] cleared");
    assertEquals(0, kL[31] & 0x20, "third-highest bit of kL[31] cleared (Icarus force-3rd)");
    assertEquals(0x40, kL[31] & 0x40, "bit 6 of kL[31] set");
  }

  @Test
  void derivedAddressKeyMatchesAddrXsk() {
    ExtendedKey addr0 = wallet().derivePaymentKey(0, HdWallet.ROLE_EXTERNAL, 0);
    assertArrayEquals(hex(ADDR0_KL), addr0.kL(), "m/1852'/1815'/0'/0/0 kL");
    assertArrayEquals(hex(ADDR0_KR), addr0.kR(), "m/1852'/1815'/0'/0/0 kR");
    assertArrayEquals(hex(ADDR0_CC), addr0.chainCode(), "m/1852'/1815'/0'/0/0 chain code");
  }

  @Test
  void publicKeyMatchesAddrXvk() {
    assertArrayEquals(hex(ADDR0_PUBKEY), wallet().paymentPublicKey(0, HdWallet.ROLE_EXTERNAL, 0));
  }

  @Test
  void paymentAndStakeKeyHashesMatchGolden() {
    assertArrayEquals(
        hex(PAYMENT_KEY_HASH), wallet().paymentKeyHash(0, HdWallet.ROLE_EXTERNAL, 0), "payment vkh");
    assertArrayEquals(hex(STAKE_KEY_HASH), wallet().stakingKeyHash(0), "stake vkh (role 2)");
  }

  @Test
  void enterpriseAddressMatchesGolden() {
    byte[] pkh = wallet().paymentKeyHash(0, HdWallet.ROLE_EXTERNAL, 0);
    assertEquals(
        ENTERPRISE_TESTNET,
        AddressBuilder.buildEnterpriseAddress(pkh, AddressBuilder.NETWORK_TESTNET));
  }

  @Test
  void baseAddressMatchesGolden() {
    HdWallet w = wallet();
    byte[] pkh = w.paymentKeyHash(0, HdWallet.ROLE_EXTERNAL, 0);
    byte[] skh = w.stakingKeyHash(0);
    assertEquals(
        BASE_TESTNET, AddressBuilder.buildBaseAddress(pkh, skh, AddressBuilder.NETWORK_TESTNET));
  }

  @Test
  void extendedSignatureVerifiesUnderDerivedPublicKeyAndIsDeterministic() {
    HdWallet w = wallet();
    byte[] pub = w.paymentPublicKey(0, HdWallet.ROLE_EXTERNAL, 0);
    byte[] msg = "cardano-bean d4 wallet signing".getBytes();
    byte[] sig = w.signPayment(0, HdWallet.ROLE_EXTERNAL, 0, msg);
    assertEquals(64, sig.length);
    assertTrue(Ed25519.verify(pub, msg, sig), "extended signature must verify under A = [kL]·B");
    assertArrayEquals(sig, w.signPayment(0, HdWallet.ROLE_EXTERNAL, 0, msg), "signing is deterministic");
    // A one-bit message change must not verify under the same signature.
    byte[] tampered = msg.clone();
    tampered[0] ^= 0x01;
    assertFalse(Ed25519.verify(pub, tampered, sig));
  }

  private static HdWallet wallet() {
    return HdWallet.fromMnemonic(MNEMONIC);
  }
}
