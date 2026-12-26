package com.reiniertutoriales.vireobrowsertv.adblock

import java.io.File
import java.security.MessageDigest

/** Version/source-scoped caches never reuse compiled rules from a different subscription. */
internal object AdblockCache {
    /**
     * Bump when the filter lists, their preprocessing or their compile options change: compiled
     * rules are not revalidated. v4: per-list permission for `trusted-*` scriptlets; v5: native
     * container with the `$to=`/`$denyallow=` rules; v6: option-only $popup rules and template
     * resources no longer count as redirect targets. v7: mixed document/popup rules keep the document portion.
     * v8: `$popup` rules are matched by the main engine (adblock-rust 0.14 popup type).
     * v9: generic `#@#` exceptions, ignored options and unmatched scriptlet quotes are applied.
     * v10: whole-hostname rules live in their own table of the native container.
     */
    const val REVISION = "v10"

    const val MAX_LIST_CHARS = 8 * 1024 * 1024
    const val MAX_GENERATION_CHARS = 16 * 1024 * 1024
    private val STAMP = Regex("[0-9a-f]{64}")

    private val HEX = "0123456789abcdef".toCharArray()

    fun sourceKey(url: String): String {
        return MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8)).toHex()
    }

    /** Same ordered text + trust flags and compile policy, independently of HTTP validators. */
    fun generation(texts: List<String>, trusted: List<Boolean>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(REVISION.toByteArray(Charsets.UTF_8))
        for ((index, text) in texts.withIndex()) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
            digest.update(if (trusted[index]) 1.toByte() else 0.toByte())
            digest.update(bytes)
        }
        return digest.digest().toHex()
    }

    private fun ByteArray.toHex(): String {
        val digest = this
        val hex = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val value = digest[i].toInt() and 0xff
            hex[i * 2] = HEX[value ushr 4]
            hex[i * 2 + 1] = HEX[value and 0x0f]
        }
        return String(hex)
    }

    fun fileFor(directory: File, engine: ContentBlockerEngine, url: String): File =
        File(directory, "$REVISION-${sourceKey(url)}-${engine.cacheFileName}")

    private fun stamp(file: File) = File(file.path + ".generation")

    fun readGeneration(file: File): String? = try {
        val stamp = stamp(file)
        if (file.isFile && stamp.length() == 64L) stamp.readText().takeIf(STAMP::matches) else null
    } catch (_: Exception) { null }

    /** Publish the stamp last; an interruption can force recompilation, never certify the wrong binary. */
    fun writeGeneration(file: File, generation: String, writeContent: () -> Boolean): Boolean {
        val stamp = stamp(file)
        if (stamp.exists() && !stamp.delete()) return false
        return writeContent() && writeText(stamp, generation)
    }

    /** Serialize away from the good cache: rejection, disk-full or cancellation must not truncate it. */
    fun write(file: File, blocker: ContentBlocker): Boolean = write(file) { blocker.serialize(it) }

    fun writeText(file: File, text: String): Boolean = write(file) {
        it.writeText(text)
        true
    }

    private fun write(file: File, serialize: (File) -> Boolean): Boolean {
        var temporary: File? = null
        return try {
            temporary = File.createTempFile("adblock-", ".tmp", file.parentFile)
            if (!serialize(temporary) || temporary.length() == 0L) false
            else temporary.renameTo(file)
        } catch (_: Exception) {
            false
        } finally {
            temporary?.delete()
        }
    }
}
