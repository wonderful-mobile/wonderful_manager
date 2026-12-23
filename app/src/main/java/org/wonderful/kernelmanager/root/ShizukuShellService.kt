package org.wonderful.kernelmanager.root

import android.os.Process
import androidx.annotation.Keep
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.atomic.AtomicLong
import kotlin.system.exitProcess

/**
 * Shizuku UserService hosting a single persistent `/system/bin/sh` session inside
 * Shizuku's process (`uid 0` when Shizuku runs via root, `uid 2000` when started via ADB).
 */
@Keep
class ShizukuShellService : IShizukuShellService.Stub() {
    private val lock = Any()
    private val seq = AtomicLong(0L)
    private var process: java.lang.Process? = null
    private var stdin: BufferedWriter? = null
    private var stdout: BufferedReader? = null

    private fun ensureShell(): Boolean {
        val proc = process
        if (proc != null && proc.isAlive && stdin != null && stdout != null) {
            return true
        }
        closeQuietly()
        return try {
            val pb = ProcessBuilder("/system/bin/sh")
            pb.redirectErrorStream(true)
            val started = pb.start()
            process = started
            stdin = BufferedWriter(OutputStreamWriter(started.outputStream))
            stdout = BufferedReader(InputStreamReader(started.inputStream))
            true
        } catch (_: Throwable) {
            closeQuietly()
            false
        }
    }

    private fun closeQuietly() {
        runCatching { stdin?.close() }
        runCatching { stdout?.close() }
        runCatching { process?.destroy() }
        stdin = null
        stdout = null
        process = null
    }

    override fun destroy() {
        synchronized(lock) {
            closeQuietly()
        }
        exitProcess(0)
    }

    override fun getUid(): Int = Process.myUid()

    override fun exec(command: String?): String {
        val cmd = command ?: return "-1\n"
        synchronized(lock) {
            if (!ensureShell()) return "-1\n"
            val token = "__WM_SZ_END_${seq.incrementAndGet()}__"
            return try {
                val w = stdin ?: return "-1\n"
                val r = stdout ?: return "-1\n"
                w.write(cmd)
                w.newLine()
                w.write("_wm_rc=\$?; echo ''; echo '$token:'\"\$_wm_rc\"")
                w.newLine()
                w.flush()

                val out = StringBuilder()
                var exitCode = -1
                var truncated = false
                while (true) {
                    val line = r.readLine()
                    if (line == null) {
                        closeQuietly()
                        break
                    }
                    if (line.startsWith("$token:")) {
                        exitCode = line.substringAfter(':').trim().toIntOrNull() ?: 1
                        break
                    }
                    // Stay well below Binder's 1 MB parcel limit.
                    if (!truncated) {
                        if (out.length + line.length + 1 > MAX_OUTPUT_CHARS) {
                            truncated = true
                        } else {
                            if (out.isNotEmpty()) out.append('\n')
                            out.append(line)
                        }
                    }
                }
                "$exitCode\n${out.toString().trimEnd()}"
            } catch (_: Throwable) {
                closeQuietly()
                "-1\n"
            }
        }
    }

    companion object {
        private const val MAX_OUTPUT_CHARS = 384 * 1024
    }
}
