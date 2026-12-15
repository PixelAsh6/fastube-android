/**
 * FasTUBE Metro (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Unix milliseconds, platform-provided: the jam protocol's timestamps are
 * epoch milliseconds on the wire.
 */

package com.metrolist.shared.fastube

internal expect fun epochMs(): Long
