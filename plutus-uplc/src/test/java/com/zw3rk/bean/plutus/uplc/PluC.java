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
package com.zw3rk.bean.plutus.uplc;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Test-only adapter for the <b>PluC</b> reference UPLC evaluator (a C
 * implementation of the Cardano CEK machine) used as a differential oracle.
 *
 * <p>Invoked as a subprocess: {@code pluc --costs-stdout <file>}. On success it
 * prints the result program on the first line and {@code ({cpu: N | mem: M})} on
 * the second; on evaluation failure it exits non-zero with empty stdout.
 *
 * <p>The binary is located via the {@code PLUC_BIN} environment variable, else
 * the conventional checkout path. {@link #resolve()} returns {@code null} when
 * no binary is present so callers can {@code assumeTrue} and skip.
 */
final class PluC {

    private PluC() {}

    /** Result of one PluC evaluation. */
    record Result(boolean failed, String result, long cpu, long mem) {}

    private static final Pattern BUDGET =
        Pattern.compile("cpu:\\s*(\\d+)\\s*\\|\\s*mem:\\s*(\\d+)");

    /** Locate the PluC binary, or {@code null} if none is available. */
    static Path resolve() {
        String env = System.getenv("PLUC_BIN");
        if (env != null && Files.isExecutable(Path.of(env))) {
            return Path.of(env);
        }
        String home = System.getProperty("user.home");
        for (String name : new String[] {"bin/pluc", "bin/pluc-debug"}) {
            Path p = Path.of(home, "Projects", "zw3rk", "pluc-claude-code", name);
            if (Files.isExecutable(p)) {
                return p;
            }
        }
        return null;
    }

    /** Evaluate a UPLC program text with PluC; never throws (failures → {@code failed=true}). */
    static Result run(Path pluc, String program) {
        Path tmp = null;
        try {
            tmp = Files.createTempFile("pluc-diff", ".uplc");
            Files.writeString(tmp, program, StandardCharsets.UTF_8);
            Process proc = new ProcessBuilder(
                pluc.toString(), "--costs-stdout", tmp.toString())
                .redirectErrorStream(false)
                .start();
            String stdout = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            proc.getErrorStream().readAllBytes(); // drain
            boolean done = proc.waitFor(30, java.util.concurrent.TimeUnit.SECONDS);
            if (!done) {
                proc.destroyForcibly();
                return new Result(true, "", 0, 0);
            }
            int exit = proc.exitValue();
            String trimmed = stdout.strip();
            if (exit != 0 || trimmed.isEmpty()) {
                return new Result(true, "", 0, 0);
            }
            // stdout = result program, then the budget line ({cpu: N | mem: M}).
            Matcher m = BUDGET.matcher(stdout);
            long cpu = 0;
            long mem = 0;
            if (m.find()) {
                cpu = Long.parseLong(m.group(1));
                mem = Long.parseLong(m.group(2));
            }
            // The budget marker "({" never occurs in a UPLC term; everything
            // before it is the result program.
            int marker = stdout.lastIndexOf("({");
            String result = (marker >= 0 ? stdout.substring(0, marker) : stdout).strip();
            return new Result(false, result, cpu, mem);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return new Result(true, "", 0, 0);
        } finally {
            if (tmp != null) {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) { /* best effort */ }
            }
        }
    }
}
