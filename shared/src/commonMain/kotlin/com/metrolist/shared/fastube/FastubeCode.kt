/**
 * FasTUBE Metro (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Room codes: letters and digits the relay accepts, lowercase-safe.
 */

package com.metrolist.shared.fastube

import kotlin.random.Random

object FastubeCode {
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

    /** Six characters, like the PC's own codes. */
    fun newCode(): String =
        buildString {
            repeat(6) { append(ALPHABET[Random.Default.nextInt(ALPHABET.length)]) }
        }
}
