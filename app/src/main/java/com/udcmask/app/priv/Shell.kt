package com.udcmask.app.priv

import java.util.concurrent.TimeUnit

/** 极简 shell 执行器：统一超时、合并 stderr、不抛异常。 */
object Shell {

    data class R(val code: Int, val out: String) {
        val ok: Boolean get() = code == 0
        override fun toString(): String = "[$code] ${out.trim()}"
    }

    fun exec(argv: Array<String>, timeoutMs: Long = 12000): R {
        var process: Process? = null
        return try {
            val pb = ProcessBuilder(*argv)
            pb.redirectErrorStream(true)
            val proc = pb.start()
            process = proc
            val sb = StringBuffer()
            val reader = Thread {
                try {
                    proc.inputStream.bufferedReader().use { r ->
                        r.forEachLine { sb.appendLine(it) }
                    }
                } catch (_: Throwable) {
                }
            }
            reader.isDaemon = true
            reader.start()
            val done = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!done) {
                proc.destroyForcibly()
                return R(-1, sb.toString() + "\n<timeout>")
            }
            reader.join(700)
            R(proc.exitValue(), sb.toString())
        } catch (t: Throwable) {
            try {
                process?.destroyForcibly()
            } catch (_: Throwable) {
            }
            R(-2, t.message ?: t.javaClass.simpleName)
        }
    }

    fun sh(cmd: String, timeoutMs: Long = 12000): R = exec(arrayOf("sh", "-c", cmd), timeoutMs)

    fun su(cmd: String, timeoutMs: Long = 15000): R = exec(arrayOf("su", "-c", cmd), timeoutMs)
}
