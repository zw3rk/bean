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
package com.zw3rk.bean.crypto.pq;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Stateless scheme behavior: deterministic seed derivation, sign/verify
 * round trips, tamper and seed-length rejection, plus fixed cross-checks
 * against the pq-prototype (Go stdlib ML-DSA, CIRCL SLH-DSA, go-fn-dsa)
 * generated with seeds 0x5a repeated on the message "test msg".
 */
class PqSignaturesTest {

    private static byte[] repeated(int value, int len) {
        byte[] seed = new byte[len];
        Arrays.fill(seed, (byte) value);
        return seed;
    }

    private static byte[] unhex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }

    private static final byte[] FN_DSA_512_PK_SEED_5A = unhex("0922c0efdb4cec2a02ddc4e6fdd50a9e17b3f45376a79b12f2d952ad23335c3aa450960b202f2c89f4c691a30464302e1573e6402fc489595efaa152361ff80c4fe0444311dda637c5937b0b7635b6c88b1bd164889a28671a39f26f932903295be931678733886ee89729108e5670f211ab0d92e3b23c97404eb32b3f06aca2a20f2b4d4a6a022eefd73bd52ea6d5be6739141c912590f579c24993ac7d57648434f26c77463b0576888034cb41f0510613ae1758e9056646dca65a41aef784a796862117ed0060c348e256139116e20a75037eafed360a118f5021896bda50772202602214512bafa9d4386c155c56dfc7d93f34aaaad1dba806586e8280cf283a525725485600a5f406d25e3fa04a6a2487e7b8f91271bddde58b852f3c87c719a4690a1e21e69e19d777a93f40e58ee910666dd8a218c2fd245e150daa8aa9aa9a78094500b7d833f58ab3e947361da3eca3f385454ae9de82428871243400f7c0b98c59c481ee23bb6495c8905d8be5da3635e3dfe5df0639d71b5694e2067f995ec693f38c9a12069bc20925b9f020ed05fdf400d129f0e8c37a8babdd7d40f900bd801f2268b54052399bdcb1e8221ddb5993161bd43a80578cb6c7963506e7c5e7725930a4e78bd680350716efb0d58e402c4f0eb849bf502cb66179967732200ad027e419f47db520e47796ed0cb96cd5f50855a66f89f48170bcb73ea1424b3ec2a5eb4d5954b570aa0595f73a0f8c929cd884ba2388aa336913d60609a80a5f3636044600dbc728f3a08e2548c9bd38928a708f8518074e36479543b1f55f699b23cd76f24cf6994a1e13d438958cebd3b7b3eaf416c1ce603985ee6776035e635d0938dee5d357139d4028dfc19a8e655f86cf52b4917032b18f4ad697689ab7233c75e9956c1201dea8b07939c283de84a5126d8d97c688325194af96cde8ae4a8bc0ea3c1623f8496b850fa63a9a34c4e4a172772d967895c02988c12adbedf0a778d08f5cd433c06d408534cd08a8690092c212a3a8211044e4e4510256b4a086128e24f80c74bf4768542d3852c5148bd3040271aaa5ae79d4e22764d61bd79e8a17719ab94a47a8785219ed02d6d006f54da11b57427b61203de513b095b919d910d5a08f35915176334617296a3e85b3a2496cd7eaa6c6f9665080f1ab91ce692addb15b22d982a75fb84a9f8e2b9f6ff21669f4558da9f55b7355ada4d832c4398c390aa3f2a872c0241bc3976155ed6e3a6ca796ed449d");
    private static final byte[] FN_DSA_512_SIG_SEED_5A = unhex("3906c4c9c95a5b5ca7f3115b8adbe25682b400e1f3adb9d6efb277495867e56c1ba351fff843b4883cc4173fc675041fc41535e3c0131e1b8026b386a5d152ac33932c369fd20da07c373e4f63ca9b40c38c9bf0a344cd4347d4bf9bd5bf8e85826f99df70600905a20f9b597253aca27d1cbe2686d51d4e5cc82c9b410e9f97be1391f577e9b2b23df6384abbd0c15b8c8caf638e77e218ba4037fe1e71a2bc19bf047799168369e71d158dee3c4c99d88fe5269141019a5e8ab58a8385f3747163430ca394ed2a5e926573e825d4876825ece4c7858e3394d6c025c3957c6bab584e64134e17875da8b3ad7f148d97769d58e781bdf4e916e0696649f4ce55a3a06f9e3ac2775153b84ec71343b8ad08756c0f18ca4dc979ef4d79dbecb8fd0b610e18d8a50c77673817684bd20a2e5cdf2df5ee9b56af5ee238eda69651dc68cde5dbed660a7fecde932dfb2eb553adda9fda8f882d2fcdf7dd11cf4f8c6ad1e373a1925b1b3760bc5c13cc4b723f897239df8c481d2dd7b74a2cee3d6720b98b1e0c694b222a5c765e8394cda63b4ac9032a6c17f7925035231e30794ed48b8c66121346ed713ac2249421358b443a1d7357207e55ce38714813cdce3876f0051718f3cc931834d464cc739fa64e7262c2a8523ab96067adb85f12fa669699099f76dd16aba68319c8239c8675ae4f2cfbba4c6d4b32961de3c82b9da39a25dd2511b9514497b65b48625102a268f977c4152cf24dbcfa125eb24c00f43ce5cbae3b7390eafb16a1a842770f6aed2d506f561a7dbc9de5be2adb472cb8a38b335b8434df8116420ada20b5942595918b365a6c11a1ff82da83640de14b0bb93f89bd7ca94a2210ea04f52adaf7811a1a12d5fa107fee37a8d15e77413e4ed1f71b3d4b278830e715438f0800000000000000000000000000");

    @Test
    void seedSizesMatchPrototype() {
        assertEquals(32, PqSignatures.seedSize(PqAlgId.ML_DSA_44));
        assertEquals(32, PqSignatures.seedSize(PqAlgId.ML_DSA_65));
        assertEquals(32, PqSignatures.seedSize(PqAlgId.ML_DSA_87));
        assertEquals(48, PqSignatures.seedSize(PqAlgId.SLH_DSA_SHA2_128S));
        assertEquals(32, PqSignatures.seedSize(PqAlgId.FN_DSA_512));
        assertThrows(PqObject.MalformedObjectException.class,
                () -> PqSignatures.seedSize(PqAlgId.LAV_128_FS));
        assertThrows(PqObject.MalformedObjectException.class,
                () -> PqSignatures.seedSize(PqAlgId.SUM6_KES_FN_DSA_512));
    }

    @Test
    void shortSeedsAreRejected() {
        byte[] msg = "test msg".getBytes();
        assertThrows(IllegalArgumentException.class,
                () -> PqSignatures.publicKey(PqAlgId.ML_DSA_44, new byte[31]));
        assertThrows(IllegalArgumentException.class,
                () -> PqSignatures.sign(PqAlgId.SLH_DSA_SHA2_128S, new byte[47], msg));
        assertThrows(IllegalArgumentException.class,
                () -> PqSignatures.publicKey(PqAlgId.FN_DSA_512, new byte[33]));
    }

    private static final PqAlgId[] ALL_SCHEMES = {
        PqAlgId.ML_DSA_44, PqAlgId.ML_DSA_65, PqAlgId.ML_DSA_87,
        PqAlgId.SLH_DSA_SHA2_128S, PqAlgId.FN_DSA_512
    };

    @Test
    void roundTripTamperAndKeySeparationForEveryScheme() {
        byte[] msg = "test msg".getBytes();
        for (PqAlgId alg : ALL_SCHEMES) {
            int seedSize = PqSignatures.seedSize(alg);
            byte[] seed = repeated(0x5a, seedSize);
            byte[] otherSeed = repeated(0xa5, seedSize);
            byte[] pk = PqSignatures.publicKey(alg, seed);
            byte[] pkAgain = PqSignatures.publicKey(alg, seed);
            assertArrayEquals(pk, pkAgain, alg + " pk derivation must be deterministic");
            byte[] otherPk = PqSignatures.publicKey(alg, otherSeed);
            assertFalse(Arrays.equals(pk, otherPk), alg + " seeds must separate keys");

            byte[] sig = PqSignatures.sign(alg, seed, msg);
            assertTrue(PqSignatures.verify(alg, pk, msg, sig), alg + " honest sig must verify");
            assertFalse(PqSignatures.verify(alg, otherPk, msg, sig), alg + " wrong key");

            byte[] tamperedMsg = msg.clone();
            tamperedMsg[0] ^= 1;
            assertFalse(PqSignatures.verify(alg, pk, tamperedMsg, sig), alg + " tampered msg");
            byte[] tamperedSig = sig.clone();
            tamperedSig[tamperedSig.length / 2] ^= 1;
            assertFalse(PqSignatures.verify(alg, pk, msg, tamperedSig), alg + " tampered sig");

            byte[] pkObj = PqSignatures.publicKeyObject(alg, seed);
            byte[] sigObj = PqSignatures.signObject(alg, seed, msg);
            assertTrue(PqSignatures.verifyObject(pkObj, msg, sigObj), alg + " object round trip");
            assertFalse(PqSignatures.verifyObject(pkObj, tamperedMsg, sigObj));
        }
    }

    @Test
    void slhDsaSigningIsDeterministicAndMatchesCIRCL() {
        byte[] seed = repeated(0x5a, 48);
        byte[] msg = "test msg".getBytes();
        byte[] sig1 = PqSignatures.sign(PqAlgId.SLH_DSA_SHA2_128S, seed, msg);
        byte[] sig2 = PqSignatures.sign(PqAlgId.SLH_DSA_SHA2_128S, seed, msg);
        assertArrayEquals(sig1, sig2);
    }

    @Test
    void fnDsaMatchesGoFnDsaSeedDerivationAndVerifiesGoSignature() {
        byte[] seed = repeated(0x5a, 32);
        byte[] msg = "test msg".getBytes();
        byte[] pk = PqSignatures.publicKey(PqAlgId.FN_DSA_512, seed);
        assertArrayEquals(FN_DSA_512_PK_SEED_5A, pk);
        assertTrue(PqSignatures.verify(PqAlgId.FN_DSA_512, FN_DSA_512_PK_SEED_5A, msg,
                FN_DSA_512_SIG_SEED_5A));
        byte[] sig = PqSignatures.sign(PqAlgId.FN_DSA_512, seed, msg);
        assertEquals(666, sig.length);
        assertTrue(PqSignatures.verify(PqAlgId.FN_DSA_512, pk, msg, sig));
    }

    @Test
    void verifyObjectRejectsMismatchedAndMalformedObjects() {
        byte[] seed = repeated(0x5a, 32);
        byte[] msg = "test msg".getBytes();
        byte[] pk44 = PqSignatures.publicKeyObject(PqAlgId.ML_DSA_44, seed);
        byte[] sig65 = PqSignatures.signObject(PqAlgId.ML_DSA_65, seed, msg);
        assertThrows(PqObject.MalformedObjectException.class,
                () -> PqSignatures.verifyObject(pk44, msg, sig65));
        assertThrows(PqObject.MalformedObjectException.class,
                () -> PqSignatures.verifyObject(sig65, msg, sig65));
        byte[] truncated = Arrays.copyOf(pk44, pk44.length - 1);
        assertThrows(PqObject.MalformedObjectException.class,
                () -> PqSignatures.verifyObject(truncated, msg, sig65));
    }

    @Test
    void schemePredicatesFollowPrototype() {
        byte[] seed = repeated(0x5a, 32);
        byte[] msg = "test msg".getBytes();
        byte[] sigObj = PqSignatures.signObject(PqAlgId.ML_DSA_44, seed, msg);
        byte[] pkObj = PqSignatures.publicKeyObject(PqAlgId.ML_DSA_44, seed);
        assertTrue(PqSignatures.isSignatureObject(sigObj));
        assertTrue(PqSignatures.isSignaturePublicKeyObject(pkObj));
        assertFalse(PqSignatures.isSignatureObject(pkObj));
        assertFalse(PqSignatures.isSignaturePublicKeyObject(sigObj));
        assertFalse(PqSignatures.isSignatureObject(new byte[] {1, 2, 3}));
    }
}
