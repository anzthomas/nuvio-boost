package com.nuvioboost.core.diagnostics

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Thread-safe in-app ring buffer for live diagnostics and sanitized debug report export.
 * Automatically redacts bearer tokens, passwords, emails, and query tokens.
 */
object BoostLogBuffer {
    private const val MAX_ENTRIES = 250
    private val entries = ArrayDeque<String>(MAX_ENTRIES)
    private val lock = Any()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val REDACT_TOKEN = Regex("""(token|apikey|access_token|refresh_token|password|authorization)=([^&\s]+)""", RegexOption.IGNORE_CASE)
    private val REDACT_BEARER = Regex("""Bearer\s+[A-Za-z0-9._\-]+""", RegexOption.IGNORE_CASE)
    private val REDACT_EMAIL = Regex("""[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}""")

    fun add(tag: String, message: String) {
        val clean = sanitize(message)
        val line = synchronized(lock) {
            val stamp = fmt.format(Date())
            val formatted = "[$stamp][$tag] $clean"
            if (entries.size >= MAX_ENTRIES) entries.removeFirst()
            entries.addLast(formatted)
            formatted
        }
        // Keep JVM stderr quiet in unit tests; Android logs can also hook this if needed.
        line.length
    }

    fun snapshot(): List<String> = synchronized(lock) { entries.toList() }

    fun exportSanitized(header: String = ""): String = synchronized(lock) {
        buildString {
            if (header.isNotBlank()) appendLine(header).appendLine("---")
            entries.forEach { appendLine(it) }
        }
    }

    fun clear() = synchronized(lock) { entries.clear() }

    fun sanitize(raw: String): String = raw
        .replace(REDACT_TOKEN) { m -> "${m.groupValues[1]}=[REDACTED]" }
        .replace(REDACT_BEARER, "Bearer [REDACTED]")
        .replace(REDACT_EMAIL, "[EMAIL]")
}
