package com.hajeb.blocker

import android.content.Context
import java.io.File

/**
 * Domain blocklist loaded from assets/blocklist.txt plus an optional user list
 * in filesDir/user_blocklist.txt. Lines may be bare domains, hosts-file style
 * ("0.0.0.0 example.com") or comments starting with '#'.
 *
 * Matching is suffix based: a domain is blocked when it, or any parent domain of
 * it, is on the list. So "example.com" also blocks "ads.example.com".
 */
class DomainBlocklist(context: Context) {

    private val domains = HashSet<String>(4096)

    init {
        load(context)
    }

    fun size(): Int = domains.size

    fun isBlocked(host: String): Boolean {
        var name = host.trim().trimEnd('.').lowercase()
        if (name.isEmpty()) return false
        while (true) {
            if (domains.contains(name)) return true
            val dot = name.indexOf('.')
            if (dot < 0) return false
            name = name.substring(dot + 1)
        }
    }

    private fun load(context: Context) {
        domains.clear()
        try {
            context.assets.open("blocklist.txt").bufferedReader().useLines { lines ->
                lines.forEach { addLine(it) }
            }
        } catch (e: Exception) {
            // asset missing: keep going with whatever the user list holds
        }
        try {
            val userFile = File(context.filesDir, "user_blocklist.txt")
            if (userFile.exists()) {
                userFile.bufferedReader().useLines { lines ->
                    lines.forEach { addLine(it) }
                }
            }
        } catch (e: Exception) {
            // ignore
        }
    }

    private fun addLine(raw: String) {
        var line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) return
        val hash = line.indexOf('#')
        if (hash >= 0) line = line.substring(0, hash).trim()
        if (line.isEmpty()) return
        if (line.contains(' ') || line.contains('\t')) {
            val parts = line.split(Regex("\\s+"))
            if (parts.size >= 2) line = parts[1]
        }
        line = line.trim().trimEnd('.').lowercase()
        if (line.isEmpty() || line == "localhost" || line == "0.0.0.0") return
        domains.add(line)
    }
}
