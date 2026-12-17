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

import com.zw3rk.bean.crypto.pq.lav.LavCore;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Every KAT in lav-kats.rsp (copied unmodified from the pq-prototype's
 * vendored LaV test data): public keys and VRF outputs must match the C
 * reference vectors, secret coefficients must match key generation, and
 * Lav128FS proofs must verify honestly and reject tampering (the
 * verify/verify_msg_plus_00/verify_v0_xor_1 expectations).
 */
class LavKatTest {

    private static List<Map<String, String>> readKats() throws Exception {
        try (InputStream in = LavKatTest.class.getResourceAsStream("lav-kats.rsp")) {
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            List<Map<String, String>> cases = new ArrayList<>();
            for (String record : text.trim().split("\n\n")) {
                Map<String, String> fields = new HashMap<>();
                for (String line : record.split("\n")) {
                    int eq = line.indexOf('=');
                    if (eq < 0) {
                        throw new IllegalArgumentException("malformed KAT line: " + line);
                    }
                    fields.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
                }
                cases.add(fields);
            }
            return cases;
        }
    }

    private static byte[] unhex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }

    private static byte[] residueBytes(String decimalList) {
        String[] parts = decimalList.trim().split("\\s+");
        byte[] out = new byte[parts.length * 4];
        for (int i = 0; i < parts.length; i++) {
            long v = Long.parseUnsignedLong(parts[i]);
            out[4 * i] = (byte) v;
            out[4 * i + 1] = (byte) (v >>> 8);
            out[4 * i + 2] = (byte) (v >>> 16);
            out[4 * i + 3] = (byte) (v >>> 24);
        }
        return out;
    }

    @Test
    void publicKeysOutputsAndSecretsMatchCReference() throws Exception {
        List<Map<String, String>> cases = readKats();
        assertEquals(3, cases.size());
        for (Map<String, String> kat : cases) {
            String count = kat.get("count");
            LavVrf.Params params = new LavVrf.Params(unhex(kat.get("param_seed")));
            byte[] keySeed = unhex(kat.get("key_seed"));
            byte[] pk = params.publicKey(keySeed);
            assertArrayEquals(residueBytes(kat.get("pk.t")), pk, "pk.t count=" + count);

            LavCore.ProvingKey sk = LavCore.newProvingKey(params.core, keySeed);
            String[] wantS = kat.get("sk.s").trim().split("\\s+");
            assertEquals(40 * 32, wantS.length, "sk.s length count=" + count);
            for (int i = 0; i < 40; i++) {
                for (int j = 0; j < 32; j++) {
                    assertEquals(Long.parseLong(wantS[i * 32 + j]), sk.s[i][j],
                            "sk.s[" + i + "][" + j + "] count=" + count);
                }
            }

            byte[] msg = unhex(kat.get("msg"));
            LavVrf.ProveResult result = params.proveWithSeed(keySeed, msg,
                    unhex(kat.get("eval_seed")));
            assertArrayEquals(residueBytes(kat.get("v")), result.output(), "v count=" + count);
        }
    }

    @Test
    void proofsVerifyAndRejectTampering() throws Exception {
        List<Map<String, String>> cases = readKats();
        for (Map<String, String> kat : cases) {
            String count = kat.get("count");
            LavVrf.Params params = new LavVrf.Params(unhex(kat.get("param_seed")));
            byte[] keySeed = unhex(kat.get("key_seed"));
            byte[] msg = unhex(kat.get("msg"));
            LavVrf.ProveResult result = params.proveWithSeed(keySeed, msg,
                    unhex(kat.get("eval_seed")));
            byte[] pkObj = params.publicKeyObject(keySeed);

            assertEquals(kat.get("verify").equals("1"),
                    params.verifyObject(pkObj, msg, result.output(), result.proofObject()),
                    "verify count=" + count);

            // verify_msg_plus_00: the message with a 0x00 byte appended
            // (count=2 has an empty msg, so xor-ing byte 0 is not an option).
            byte[] tamperedMsg = java.util.Arrays.copyOf(msg, msg.length + 1);
            assertEquals(kat.get("verify_msg_plus_00").equals("1"),
                    params.verifyObject(pkObj, tamperedMsg, result.output(), result.proofObject()),
                    "verify_msg_plus_00 count=" + count);

            byte[] tamperedOutput = result.output().clone();
            tamperedOutput[0] ^= 0x01;
            assertEquals(kat.get("verify_v0_xor_1").equals("1"),
                    params.verifyObject(pkObj, msg, tamperedOutput, result.proofObject()),
                    "verify_v0_xor_1 count=" + count);

            // Proof bytes survive a decode/re-encode round trip identically.
            PqObject proofDecoded = PqObject.decode(result.proofObject());
            assertEquals(PqAlgId.LAV_128_FS, proofDecoded.alg());
            assertEquals(PqObject.Kind.VRF_PROOF, proofDecoded.kind());
            assertArrayEquals(proofDecoded.body(),
                    LavVrf.encodeProofBytes(proofDecoded.body()), "proof codec count=" + count);
        }
    }

    @Test
    void randomizedProveVerifyRoundTripAndMalformedRejection() throws Exception {
        LavVrf.Params params = new LavVrf.Params(new byte[32]);
        byte[] keySeed = new byte[32];
        keySeed[0] = 2;
        byte[] msg = "api round trip".getBytes(StandardCharsets.UTF_8);
        LavVrf.ProveResult result = params.prove(keySeed, msg);
        byte[] pkObj = params.publicKeyObject(keySeed);
        assertTrue(params.verifyObject(pkObj, msg, result.output(), result.proofObject()));
        assertFalse(params.verifyObject(pkObj, "other".getBytes(StandardCharsets.UTF_8),
                result.output(), result.proofObject()));

        // Malformed proof object (truncated) is refused before verification.
        byte[] proof = result.proofObject();
        byte[] truncated = java.util.Arrays.copyOf(proof, proof.length - 1);
        // Truncation may still decode as a bounded variable-size body only
        // when the Lav128FS parser rejects it; either way it must not verify.
        boolean accepted;
        try {
            accepted = params.verifyObject(pkObj, msg, result.output(), truncated);
        } catch (PqObject.MalformedObjectException e) {
            accepted = false;
        }
        assertFalse(accepted);

        // Wrong-kind and wrong-alg objects are malformed for this API.
        assertThrows(PqObject.MalformedObjectException.class,
                () -> params.verifyObject(result.proofObject(), msg, result.output(), pkObj));
        assertThrows(PqObject.MalformedObjectException.class,
                () -> LavVrf.parseOutput(new byte[31]));
    }
}
