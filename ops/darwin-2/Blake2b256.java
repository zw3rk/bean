// blake2b-256 of a file, as hex. Used by rereg-leios-metadata.sh to verify that a pool
// metadata URL really hashes to the anchor we are about to put on chain.
//
// Needed because darwin-2 has no python3 (xcode-select has no GUI session to install it) and
// macOS shasum / LibreSSL cannot do blake2b-256. BouncyCastle is already on the bean-wallet
// classpath (bcprov-jdk18on), so run this with:
//
//   java -cp "$HOME/bean/bean-wallet/lib/*" Blake2b256.java <file>
//
// Cardano pool metadata hashes are blake2b-256 over the exact file bytes — verified against two
// known-good live anchors (BEAN1.json -> 3ea40036…, BEAN0.json -> 47b7c389…).
import java.nio.file.*;
import org.bouncycastle.crypto.digests.Blake2bDigest;

public class Blake2b256 {
  public static void main(String[] a) throws Exception {
    if (a.length != 1) {
      System.err.println("usage: Blake2b256 <file>");
      System.exit(2);
    }
    byte[] in = Files.readAllBytes(Path.of(a[0]));
    Blake2bDigest d = new Blake2bDigest(256); // bits
    d.update(in, 0, in.length);
    byte[] out = new byte[d.getDigestSize()];
    d.doFinal(out, 0);
    StringBuilder sb = new StringBuilder();
    for (byte b : out) sb.append(String.format("%02x", b));
    System.out.println(sb);
  }
}
