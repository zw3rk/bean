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

import org.bouncycastle.crypto.AsymmetricCipherKeyPair;
import org.bouncycastle.crypto.generators.SLHDSAKeyPairGenerator;
import org.bouncycastle.crypto.params.MLDSAParameters;
import org.bouncycastle.crypto.params.MLDSAPrivateKeyParameters;
import org.bouncycastle.crypto.params.MLDSAPublicKeyParameters;
import org.bouncycastle.crypto.params.SLHDSAKeyGenerationParameters;
import org.bouncycastle.crypto.params.SLHDSAParameters;
import org.bouncycastle.crypto.params.SLHDSAPrivateKeyParameters;
import org.bouncycastle.crypto.params.SLHDSAPublicKeyParameters;
import org.bouncycastle.crypto.signers.MLDSASigner;
import org.bouncycastle.crypto.signers.SLHDSASigner;

/**
 * Stateless post-quantum signature schemes whose keys derive
 * deterministically from a seed. Signing uses the pure variant with an
 * empty context string, as CIP-0206 specifies. ML-DSA (FIPS 204) and
 * SLH-DSA-SHA2-128s (FIPS 205) come from BouncyCastle; FN-DSA-512 comes
 * from the in-package port of the public-domain go-fn-dsa reference.
 * Key derivation and deterministic signing are byte-for-byte compatible
 * with the pq-prototype (Go stdlib ML-DSA and CIRCL SLH-DSA).
 */
public final class PqSignatures {
    private PqSignatures() {
    }

    /** Seed length accepted by {@link #publicKey} and {@link #sign} for a scheme. */
    public static int seedSize(PqAlgId alg) {
        switch (alg) {
            case ML_DSA_44:
            case ML_DSA_65:
            case ML_DSA_87:
                return 32;
            case SLH_DSA_SHA2_128S:
                return 48;
            case FN_DSA_512:
                return 32;
            default:
                throw new PqObject.MalformedObjectException(
                        "pqcrypto: malformed object: " + algName(alg) + " is not a signature scheme");
        }
    }

    private static String algName(PqAlgId alg) {
        return alg == null ? "AlgID(0x0000)" : alg.displayName();
    }

    private static void checkScheme(PqAlgId alg) {
        // Throws for non-signature schemes.
        seedSize(alg);
    }

    private static void checkSeed(PqAlgId alg, byte[] seed) {
        int want = seedSize(alg);
        if (seed.length != want) {
            throw new IllegalArgumentException(
                    "pqcrypto: " + algName(alg) + " seed must be " + want + " bytes, got " + seed.length);
        }
    }

    private static MLDSAParameters mlParams(PqAlgId alg) {
        switch (alg) {
            case ML_DSA_44:
                return MLDSAParameters.ml_dsa_44;
            case ML_DSA_65:
                return MLDSAParameters.ml_dsa_65;
            case ML_DSA_87:
                return MLDSAParameters.ml_dsa_87;
            default:
                throw new IllegalArgumentException("not ML-DSA: " + algName(alg));
        }
    }

    private static SLHDSAPrivateKeyParameters slhPrivate(byte[] seed) {
        SLHDSAKeyPairGenerator gen = new SLHDSAKeyPairGenerator();
        gen.init(new SLHDSAKeyGenerationParameters(
                new java.security.SecureRandom(), SLHDSAParameters.sha2_128s));
        byte[] skSeed = java.util.Arrays.copyOfRange(seed, 0, 16);
        byte[] skPrf = java.util.Arrays.copyOfRange(seed, 16, 32);
        byte[] pkSeed = java.util.Arrays.copyOfRange(seed, 32, 48);
        AsymmetricCipherKeyPair kp = gen.internalGenerateKeyPair(skSeed, skPrf, pkSeed);
        return (SLHDSAPrivateKeyParameters) kp.getPrivate();
    }

    /** Derives the raw verification key from a seed. */
    public static byte[] publicKey(PqAlgId alg, byte[] seed) {
        checkSeed(alg, seed);
        switch (alg) {
            case ML_DSA_44:
            case ML_DSA_65:
            case ML_DSA_87: {
                MLDSAPrivateKeyParameters sk = new MLDSAPrivateKeyParameters(mlParams(alg), seed);
                return sk.getPublicKeyParameters().getEncoded();
            }
            case SLH_DSA_SHA2_128S:
                return slhPrivate(seed).getPublicKey();
            case FN_DSA_512:
                return FnDsa.publicKey(seed);
            default:
                throw new PqObject.MalformedObjectException(
                        "pqcrypto: malformed object: " + algName(alg) + " is not a signature scheme");
        }
    }

    /** Signs msg with the key derived from seed; returns the raw signature. */
    public static byte[] sign(PqAlgId alg, byte[] seed, byte[] msg) {
        checkSeed(alg, seed);
        switch (alg) {
            case ML_DSA_44:
            case ML_DSA_65:
            case ML_DSA_87: {
                MLDSAPrivateKeyParameters sk = new MLDSAPrivateKeyParameters(mlParams(alg), seed);
                MLDSASigner signer = new MLDSASigner();
                signer.init(true, sk);
                signer.update(msg, 0, msg.length);
                try {
                    return signer.generateSignature();
                } catch (org.bouncycastle.crypto.CryptoException | org.bouncycastle.crypto.DataLengthException e) {
                    throw new IllegalStateException("ML-DSA signing failed", e);
                }
            }
            case SLH_DSA_SHA2_128S: {
                SLHDSAPrivateKeyParameters sk = slhPrivate(seed);
                SLHDSASigner signer = new SLHDSASigner();
                signer.init(true, sk);
                return signer.generateSignature(msg);
            }
            case FN_DSA_512: {
                FnDsa.KeyPair kp = FnDsa.keyGen(seed);
                return FnDsa.sign(kp.signingKey, msg);
            }
            default:
                throw new PqObject.MalformedObjectException(
                        "pqcrypto: malformed object: " + algName(alg) + " is not a signature scheme");
        }
    }

    /** Reports whether sig is a valid raw signature of msg under pk. */
    public static boolean verify(PqAlgId alg, byte[] pk, byte[] msg, byte[] sig) {
        checkScheme(alg);
        switch (alg) {
            case ML_DSA_44:
            case ML_DSA_65:
            case ML_DSA_87: {
                try {
                    MLDSAPublicKeyParameters key = new MLDSAPublicKeyParameters(mlParams(alg), pk);
                    MLDSASigner signer = new MLDSASigner();
                    signer.init(false, key);
                    signer.update(msg, 0, msg.length);
                    return signer.verifySignature(sig);
                } catch (RuntimeException e) {
                    return false;
                }
            }
            case SLH_DSA_SHA2_128S: {
                try {
                    SLHDSAPublicKeyParameters key =
                            new SLHDSAPublicKeyParameters(SLHDSAParameters.sha2_128s, pk);
                    SLHDSASigner signer = new SLHDSASigner();
                    signer.init(false, key);
                    return signer.verifySignature(msg, sig);
                } catch (RuntimeException e) {
                    return false;
                }
            }
            case FN_DSA_512:
                return FnDsa.verify(pk, msg, sig);
            default:
                throw new PqObject.MalformedObjectException(
                        "pqcrypto: malformed object: " + algName(alg) + " is not a signature scheme");
        }
    }

    /** Derives the verification key for seed and returns it as a versioned object. */
    public static byte[] publicKeyObject(PqAlgId alg, byte[] seed) {
        byte[] pk = publicKey(alg, seed);
        return PqObject.encode(alg, PqObject.Kind.PUBLIC_KEY, pk);
    }

    /** Signs msg and returns the signature as a versioned object. */
    public static byte[] signObject(PqAlgId alg, byte[] seed, byte[] msg) {
        byte[] sig = sign(alg, seed, msg);
        return PqObject.encode(alg, PqObject.Kind.SIGNATURE, sig);
    }

    /**
     * Verifies a signature object against a public key object. Throws
     * {@link PqObject.MalformedObjectException} when either object is
     * malformed, the kinds are wrong, or the identifiers differ; returns
     * false for a well-formed signature that does not verify.
     */
    public static boolean verifyObject(byte[] pkObj, byte[] msg, byte[] sigObj) {
        PqObject pk = PqObject.decodeAs(pkObj, PqObject.Kind.PUBLIC_KEY);
        PqObject sig = PqObject.decodeAs(sigObj, PqObject.Kind.SIGNATURE);
        if (pk.alg() != sig.alg()) {
            throw new PqObject.MalformedObjectException(
                    "pqcrypto: malformed object: key is " + pk.alg().displayName()
                            + ", signature is " + sig.alg().displayName());
        }
        return verify(pk.alg(), pk.body(), msg, sig.body());
    }

    /** Reports whether b is a well-formed signature object of a non-KES signature scheme. */
    public static boolean isSignatureObject(byte[] b) {
        PqObject obj;
        try {
            obj = PqObject.decodeAs(b, PqObject.Kind.SIGNATURE);
        } catch (PqObject.MalformedObjectException e) {
            return false;
        }
        return !PqSum6Kes.isKesAlg(obj.alg());
    }

    /** Reports whether b is a well-formed public key object of a signature scheme. */
    public static boolean isSignaturePublicKeyObject(byte[] b) {
        PqObject obj;
        try {
            obj = PqObject.decodeAs(b, PqObject.Kind.PUBLIC_KEY);
        } catch (PqObject.MalformedObjectException e) {
            return false;
        }
        return obj.alg() != PqAlgId.LAV_128_FS;
    }
}
