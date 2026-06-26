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
 *
 * Diagnostic-only ECDSA-secp256k1 reference verifier (work/ecdsa-rca). Not a build source set.
 */
import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.math.BigInteger;
import java.util.HexFormat;
import org.bouncycastle.crypto.params.*;
import org.bouncycastle.crypto.signers.ECDSASigner;
import org.bouncycastle.jce.ECNamedCurveTable;
import org.bouncycastle.jce.spec.ECNamedCurveParameterSpec;
import org.bouncycastle.math.ec.ECPoint;

/** Independent reference: verify the captured ECDSA triple via (a) native libsecp256k1 — the exact
 *  library cardano-base/the node use — and (b) BouncyCastle with NO low-S enforcement. */
public class EcdsaRef {
  public static void main(String[] a) throws Throwable {
    HexFormat hx = HexFormat.of();
    byte[] pk  = hx.parseHex(a[0]);
    byte[] msg = hx.parseHex(a[1]);
    byte[] sig = hx.parseHex(a[2]);
    System.out.printf("pk(%d) msg(%d) sig(%d)%n", pk.length, msg.length, sig.length);

    // ---- (a) native libsecp256k1 (node's path: parse_compact -> ecdsa_verify) ----
    try {
      Linker L = Linker.nativeLinker();
      SymbolLookup S = SymbolLookup.libraryLookup(
          System.getProperty("libsecp", "libsecp256k1"), Arena.global());
      var ctxCreate = L.downcallHandle(S.find("secp256k1_context_create").orElseThrow(),
          FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
      var pubParse = L.downcallHandle(S.find("secp256k1_ec_pubkey_parse").orElseThrow(),
          FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
      var sigParse = L.downcallHandle(S.find("secp256k1_ecdsa_signature_parse_compact").orElseThrow(),
          FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
      var verify = L.downcallHandle(S.find("secp256k1_ecdsa_verify").orElseThrow(),
          FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
      int SECP256K1_CONTEXT_VERIFY = (1 << 0) | (1 << 8); // = 0x101
      try (Arena ar = Arena.ofConfined()) {
        MemorySegment ctx = (MemorySegment) ctxCreate.invoke(SECP256K1_CONTEXT_VERIFY);
        MemorySegment pkIn = ar.allocate(pk.length); MemorySegment.copy(pk,0,pkIn,ValueLayout.JAVA_BYTE,0,pk.length);
        MemorySegment pubkey = ar.allocate(64);
        int pp = (int) pubParse.invoke(ctx, pubkey, pkIn, (long) pk.length);
        MemorySegment sigIn = ar.allocate(sig.length); MemorySegment.copy(sig,0,sigIn,ValueLayout.JAVA_BYTE,0,sig.length);
        MemorySegment sigObj = ar.allocate(64);
        int sp = (int) sigParse.invoke(ctx, sigObj, sigIn);
        MemorySegment msgIn = ar.allocate(msg.length); MemorySegment.copy(msg,0,msgIn,ValueLayout.JAVA_BYTE,0,msg.length);
        int v = -1;
        if (pp==1 && sp==1) v = (int) verify.invoke(ctx, sigObj, msgIn, pubkey);
        System.out.printf("[native libsecp256k1] pubkey_parse=%d sig_parse_compact=%d verify=%d -> %s%n",
            pp, sp, v, (v==1?"ACCEPT":"REJECT"));
      }
    } catch (Throwable t) {
      System.out.println("[native libsecp256k1] unavailable: " + t);
    }

    // ---- (b) BouncyCastle, NO low-S enforcement ----
    ECNamedCurveParameterSpec spec = ECNamedCurveTable.getParameterSpec("secp256k1");
    ECDomainParameters dom = new ECDomainParameters(spec.getCurve(), spec.getG(), spec.getN(), spec.getH());
    try {
      ECPoint q = dom.getCurve().decodePoint(pk);
      BigInteger r = new BigInteger(1, java.util.Arrays.copyOfRange(sig,0,32));
      BigInteger s = new BigInteger(1, java.util.Arrays.copyOfRange(sig,32,64));
      System.out.printf("[BC] r=%s s=%s%n", r.toString(16), s.toString(16));
      ECDSASigner sg = new ECDSASigner();
      sg.init(false, new ECPublicKeyParameters(q, dom));
      boolean ok = sg.verifySignature(msg, r, s);
      System.out.printf("[BC no-lowS] verify -> %s%n", ok?"ACCEPT":"REJECT");
    } catch (Exception e) {
      System.out.println("[BC] threw: " + e);
    }
  }
}
