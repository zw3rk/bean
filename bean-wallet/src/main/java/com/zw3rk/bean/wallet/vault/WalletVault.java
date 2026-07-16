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
package com.zw3rk.bean.wallet.vault;

import com.zw3rk.bean.wallet.core.DerivationScheme;
import com.zw3rk.bean.wallet.core.HdWallet;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.bouncycastle.crypto.generators.SCrypt;

/**
 * Encrypted-at-rest store for restored wallets.
 *
 * <p>The wallet secret (BIP39 mnemonic, or a raw private key) is the only thing we cannot
 * re-derive, so it is all we persist — encrypted. The passphrase is stretched with scrypt and the
 * payload sealed with AES-256-GCM; a wrong passphrase or any tampering fails the GCM tag on {@link
 * #load}. We never roll our own primitives (crypto policy): scrypt is BouncyCastle, AES-GCM is the
 * JDK provider.
 *
 * <p>File layout (binary): {@code MAGIC(4) ‖ version(1) ‖ salt(16) ‖ iv(12) ‖
 * AES-GCM(ciphertext‖tag)}. The plaintext is a length-prefixed list of {@link StoredWallet}
 * records.
 */
public final class WalletVault {

  private WalletVault() {}

  private static final byte[] MAGIC = {'B', 'N', 'V', 'T'};
  // v2 records each wallet's DerivationScheme (WALLET-2 / D4). A v1 vault predates the CIP-1852 fix,
  // so every wallet in it was created with the bespoke scheme and MUST be reconstructed as
  // LEGACY_BESPOKE — otherwise its funds would silently move to different (correct-but-new) addresses.
  private static final byte VERSION = 2;
  private static final byte VERSION_LEGACY_NO_SCHEME = 1;
  private static final int SALT_LEN = 16;
  private static final int IV_LEN = 12; // GCM standard nonce length
  private static final int KEY_LEN = 32; // AES-256
  private static final int GCM_TAG_BITS = 128;

  // scrypt cost parameters (interactive-login class): N=2^15, r=8, p=1.
  private static final int SCRYPT_N = 1 << 15;
  private static final int SCRYPT_R = 8;
  private static final int SCRYPT_P = 1;

  private static final SecureRandom RNG = new SecureRandom();
  private static final HexFormat HEX = HexFormat.of();

  /**
   * Hard cap on a vault file we will read/decrypt (finding D5 / KEY-02). A vault holds at most 10k
   * {@link StoredWallet} records (see {@link #deserialize}) of small secrets, so a few MiB is
   * ample; 8 MiB rejects a corrupt/hostile oversized file before any unbounded read or decrypt.
   */
  private static final long MAX_VAULT_BYTES = 8L << 20; // 8 MiB

  /** How a wallet was imported — determines how its secret reconstructs an {@link HdWallet}. */
  public enum Kind {
    MNEMONIC,
    PRIVATE_KEY
  }

  /**
   * A persisted wallet: its display name, the secret needed to rebuild it, and the HD
   * {@link DerivationScheme} it was created with (so it is reconstructed to the same addresses).
   */
  public record StoredWallet(String name, Kind kind, String secret, DerivationScheme scheme) {
    public StoredWallet {
      if (name == null || kind == null || secret == null || scheme == null) {
        throw new IllegalArgumentException("name, kind, secret and scheme are required");
      }
    }

    /** A newly created/imported wallet — the correct CIP-1852 scheme. */
    public StoredWallet(String name, Kind kind, String secret) {
      this(name, kind, secret, DerivationScheme.CIP1852);
    }
  }

  /** Reconstruct the HD wallet from a stored secret, honouring its recorded derivation scheme. */
  public static HdWallet toHdWallet(StoredWallet sw) {
    return switch (sw.kind()) {
      case MNEMONIC -> HdWallet.fromMnemonic(sw.secret(), "", sw.scheme());
      // Raw-key import is inherently legacy; fromPrivateKey handles the scheme itself.
      case PRIVATE_KEY -> HdWallet.fromPrivateKey(HEX.parseHex(sw.secret()));
    };
  }

  /** True if a vault file exists at the given path. */
  public static boolean exists(Path file) {
    return Files.isRegularFile(file);
  }

  /**
   * Encrypt {@code wallets} under {@code passphrase} and write the vault to {@code file}.
   *
   * <p>The write is crash-safe (finding D5 / KEY-02): the payload lands in an owner-only ({@code
   * 0600}) sibling temp file that is fsync'd and atomically renamed over {@code file}, keeping the
   * previous vault as a recoverable {@code .bak}. A crash or disk error mid-write therefore never
   * destroys the only copy — an observer always sees either the whole old vault or the whole new
   * one.
   */
  public static void save(Path file, List<StoredWallet> wallets, char[] passphrase)
      throws IOException, GeneralSecurityException {
    byte[] plaintext = serialize(wallets);
    byte[] salt = randomBytes(SALT_LEN);
    byte[] iv = randomBytes(IV_LEN);
    byte[] key = deriveKey(passphrase, salt);
    try {
      byte[] ciphertext = cipher(Cipher.ENCRYPT_MODE, key, iv, plaintext);
      AtomicFiles.writeAtomic(
          file,
          out -> {
            out.write(MAGIC);
            out.write(VERSION);
            out.write(salt);
            out.write(iv);
            out.write(ciphertext);
          });
    } finally {
      Arrays.fill(key, (byte) 0);
      Arrays.fill(plaintext, (byte) 0);
    }
  }

  /**
   * Decrypt the vault at {@code file} with {@code passphrase}. A wrong passphrase or a corrupted /
   * tampered file fails the AES-GCM tag and throws {@link GeneralSecurityException}.
   */
  public static List<StoredWallet> load(Path file, char[] passphrase)
      throws IOException, GeneralSecurityException {
    return load(file, passphrase, MAX_VAULT_BYTES);
  }

  /**
   * As {@link #load(Path, char[])} but with an explicit byte bound (finding D5 / KEY-02): the file
   * is size-checked and read under {@code maxBytes} <em>before</em> any allocation or decrypt, so a
   * corrupt/hostile oversized vault cannot force an unbounded read. Package-private so tests can
   * exercise the bound with a small limit.
   */
  static List<StoredWallet> load(Path file, char[] passphrase, long maxBytes)
      throws IOException, GeneralSecurityException {
    byte[] blob = AtomicFiles.readBounded(file, maxBytes);
    int header = MAGIC.length + 1 + SALT_LEN + IV_LEN;
    if (blob.length < header || !Arrays.equals(Arrays.copyOf(blob, MAGIC.length), MAGIC)) {
      throw new IOException("not a cardano-bean wallet vault: " + file);
    }
    byte version = blob[MAGIC.length];
    if (version != VERSION && version != VERSION_LEGACY_NO_SCHEME) {
      throw new IOException("unsupported vault version: " + version);
    }
    int off = MAGIC.length + 1;
    byte[] salt = Arrays.copyOfRange(blob, off, off + SALT_LEN);
    off += SALT_LEN;
    byte[] iv = Arrays.copyOfRange(blob, off, off + IV_LEN);
    off += IV_LEN;
    byte[] ciphertext = Arrays.copyOfRange(blob, off, blob.length);
    byte[] key = deriveKey(passphrase, salt);
    byte[] plaintext = null;
    try {
      plaintext = cipher(Cipher.DECRYPT_MODE, key, iv, ciphertext); // AEADBadTagException if wrong
      return deserialize(plaintext, version);
    } finally {
      Arrays.fill(key, (byte) 0);
      if (plaintext != null) {
        Arrays.fill(plaintext, (byte) 0);
      }
    }
  }

  // ---- internals -----------------------------------------------------------

  private static byte[] deriveKey(char[] passphrase, byte[] salt) {
    // Encode the passphrase into a wipeable byte[] rather than `new String(passphrase)`: a String
    // is
    // immutable and cannot be zeroized, leaving the passphrase recoverable from the heap until GC
    // (finding D5 / KEY-02). The intermediate buffer is wiped in the finally.
    byte[] pw = encodeUtf8(passphrase);
    try {
      return SCrypt.generate(pw, salt, SCRYPT_N, SCRYPT_R, SCRYPT_P, KEY_LEN);
    } finally {
      Arrays.fill(pw, (byte) 0);
    }
  }

  /**
   * Encode {@code chars} to UTF-8 in a byte[] without ever constructing an immutable {@code String}
   * (finding D5 / KEY-02). The encoder's backing buffer is wiped before returning, so the only live
   * copy of the encoded secret is the returned array — which the caller wipes after use.
   *
   * <p>Package-private for test visibility.
   */
  static byte[] encodeUtf8(char[] chars) {
    CharBuffer cb = CharBuffer.wrap(chars);
    ByteBuffer bb = StandardCharsets.UTF_8.encode(cb);
    try {
      byte[] out = new byte[bb.remaining()];
      bb.get(out);
      return out;
    } finally {
      // Zero the encoder's (possibly over-allocated) heap buffer that transiently held the bytes.
      if (bb.hasArray()) {
        Arrays.fill(bb.array(), (byte) 0);
      }
    }
  }

  private static byte[] cipher(int mode, byte[] key, byte[] iv, byte[] input)
      throws GeneralSecurityException {
    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
    c.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
    return c.doFinal(input);
  }

  private static byte[] serialize(List<StoredWallet> wallets) throws IOException {
    // The serializer's backing buffer holds every wallet secret (mnemonics) in plaintext. Use a
    // wipeable buffer and zero it once we've copied out the plaintext, so the secrets don't linger
    // in a dead ByteArrayOutputStream on the heap (finding D5 / KEY-02). The returned copy is the
    // plaintext the caller (save) wipes after encryption.
    WipeableByteArrayOutputStream bos = new WipeableByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(bos)) {
      out.writeInt(wallets.size());
      for (StoredWallet w : wallets) {
        out.writeUTF(w.name());
        out.writeUTF(w.kind().name());
        out.writeUTF(w.secret());
        out.writeUTF(w.scheme().name()); // v2 field
      }
      out.flush();
      return bos.toByteArray();
    } finally {
      bos.wipe();
    }
  }

  /**
   * A {@link ByteArrayOutputStream} whose backing buffer can be zeroed after use, so plaintext
   * secrets it held do not survive on the heap (finding D5 / KEY-02). Package-private for tests.
   */
  static final class WipeableByteArrayOutputStream extends ByteArrayOutputStream {
    /** Zero the backing buffer and reset the count. */
    void wipe() {
      Arrays.fill(buf, (byte) 0);
      count = 0;
    }

    /** Test-only view of the backing array (to assert it was zeroed). */
    byte[] internalBuffer() {
      return buf;
    }
  }

  private static List<StoredWallet> deserialize(byte[] plaintext, byte version) throws IOException {
    try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(plaintext))) {
      int n = in.readInt();
      if (n < 0 || n > 10_000) {
        throw new IOException("implausible wallet count: " + n);
      }
      List<StoredWallet> wallets = new ArrayList<>(n);
      for (int i = 0; i < n; i++) {
        String name = in.readUTF();
        Kind kind = Kind.valueOf(in.readUTF());
        String secret = in.readUTF();
        // v1 predates the scheme field: those wallets were created with the bespoke derivation.
        DerivationScheme scheme =
            version >= VERSION
                ? DerivationScheme.valueOf(in.readUTF())
                : DerivationScheme.LEGACY_BESPOKE;
        wallets.add(new StoredWallet(name, kind, secret, scheme));
      }
      return wallets;
    }
  }

  private static byte[] randomBytes(int n) {
    byte[] b = new byte[n];
    RNG.nextBytes(b);
    return b;
  }
}
