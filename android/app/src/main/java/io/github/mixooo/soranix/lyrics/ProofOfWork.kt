package io.github.mixooo.soranix.lyrics

import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * LRCLIB's anti-spam check before an upload: find a number that makes SHA-256(prefix + number) no larger than
 * the target (about 16 million tries). The same as the desktop app's, split over the phone's cores.
 */
object ProofOfWork {

    /** Blocks until found; null when [cancelled] says stop (checked every few thousand tries). */
    fun solve(
        prefix: String,
        targetHex: String,
        threads: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 8),
        cancelled: () -> Boolean = { false },
    ): Long? {
        val target = hexToBytes(targetHex)
        require(target.size == 32) { "target must be 32 bytes" }
        val prefixBytes = prefix.toByteArray(Charsets.UTF_8)
        val found = AtomicLong(-1)
        val stop = AtomicBoolean(false)
        val workers = List(threads) { start ->
            thread(name = "lrclib-pow-$start", isDaemon = true) {
                val base = MessageDigest.getInstance("SHA-256").apply { update(prefixBytes) }
                val canClone = try {
                    base.clone()
                    true
                } catch (e: CloneNotSupportedException) {
                    false
                }
                var nonce = start.toLong()
                var tries = 0
                while (!stop.get()) {
                    val md = if (canClone) base.clone() as MessageDigest else MessageDigest.getInstance("SHA-256").apply { update(prefixBytes) }
                    md.update(nonce.toString().toByteArray(Charsets.US_ASCII))
                    if (atOrBelow(md.digest(), target)) {
                        if (found.compareAndSet(-1, nonce)) stop.set(true)
                        break
                    }
                    nonce += threads
                    if (++tries and 0xFFF == 0 && cancelled()) stop.set(true)
                }
            }
        }
        workers.forEach { it.join() }
        return found.get().takeIf { it >= 0 }
    }

    /** The server's check: the hash, read as a big-endian number, is not larger than the target. */
    fun atOrBelow(hash: ByteArray, target: ByteArray): Boolean {
        for (i in hash.indices) {
            val h = hash[i].toInt() and 0xFF
            val t = target[i].toInt() and 0xFF
            if (h != t) return h < t
        }
        return true
    }

    fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0 && hex.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) { "not hex" }
        return ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
