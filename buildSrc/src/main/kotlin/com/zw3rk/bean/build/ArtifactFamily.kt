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

package com.zw3rk.bean.build

import java.io.File

/**
 * One data row of the checked CUT-04 artifact-family table
 * (`config/architecture/zw3rk-artifact-family.tsv`): `project\tartifact_id\tkind\tstatus\tacceptance_basis`.
 */
data class ArtifactFamilyRow(
    val project: String,
    val artifactId: String,
    val kind: String,
    val status: String,
    val acceptanceBasis: String,
)

/**
 * Parses and validates the checked CUT-04 artifact-family TSV. The header row is dropped; every
 * remaining non-blank row must have exactly 5 tab-separated fields, must be `accepted`, and must
 * carry a non-blank acceptance basis — callers may not publish or depend on a row that fails any
 * of these checks.
 */
fun parseArtifactFamilies(file: File): List<ArtifactFamilyRow> =
    file
        .readLines()
        .drop(1)
        .filter(String::isNotBlank)
        .map { line ->
            val fields = line.split('\t')
            check(fields.size == 5) { "malformed artifact-family row: $line" }
            check(fields[3] == "accepted") {
                "artifact-family row is not accepted: ${fields[0]} (${fields[3]})"
            }
            check(fields[4].isNotBlank()) {
                "artifact-family row lacks an acceptance basis: ${fields[0]}"
            }
            ArtifactFamilyRow(fields[0], fields[1], fields[2], fields[3], fields[4])
        }
