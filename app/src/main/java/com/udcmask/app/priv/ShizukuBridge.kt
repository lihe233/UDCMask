package com.udcmask.app.priv

import android.content.pm.PackageManager
import rikka.shizuku.Shizuku
import java.util.concurrent.TimeUnit

/**
 * Shizuku 桥。
 *
 * 两类能力：
 * 1. 权限申请：Shizuku.requestPermission()（用户需要在 Shizuku App 里点允许）
 * 2. 以 shell(uid 2000) 身份执行命令：走 Shizuku.newProcess（hidden api，用反射拿），
 *    这样 pm grant / appops / settings / am 这些命令都能直接跑。
 *
 * 若某天 Shizuku 移除了 newProcess，只需把这里换成 UserService 实现，
 * 上层 Priv 不用改。
 */
object ShizukuBridge {

    private const val PERMISSION_REQUEST_CODE = 4213

    fun binderAlive(): Boolean = try {
        Shizuku.pingBinder()
    } catch (t: Throwable) {
        false
    }

    fun granted(): Boolean = try {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (t: Throwable) {
        false
    }

    fun request(onResult: (Boolean) -> Unit) {
        var listener: Shizuku.OnRequestPermissionResultListener? = null
        try {
            val l = object : Shizuku.OnRequestPermissionResultListener {
                override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                    try {
                        Shizuku.removeRequestPermissionResultListener(this)
                    } catch (_: Throwable) {
                    }
                    onResult(grantResult == PackageManager.PERMISSION_GRANTED)
                }
            }
            listener = l
            Shizuku.addRequestPermissionResultListener(l)
            Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
        } catch (t: Throwable) {
            // requestPermission 抛异常时监听没机会自己注销，这里补摘掉，避免泄漏并二次回调
            try {
                listener?.let { Shizuku.removeRequestPermissionResultListener(it) }
            } catch (_: Throwable) {
            }
            onResult(false)
        }
    }

    fun version(): String = try {
        "Shizuku ${Shizuku.getVersion()}"
    } catch (t: Throwable) {
        "Shizuku 版本未知"
    }

    /** 以 shell 身份执行 */
    fun exec(cmd: String, timeoutMs: Long = 15000): Shell.R {
        val proc: Process = try {
            val m = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java,
            )
            m.isAccessible = true
            m.invoke(null, arrayOf("sh", "-c", cmd), null, null) as Process
        } catch (t: Throwable) {
            return Shell.R(-3, "Shizuku 无法创建进程：${t.javaClass.simpleName} ${t.message ?: ""}")
        }

        return try {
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
                return Shell.R(-1, sb.toString() + "\n<timeout>")
            }
            reader.join(700)
            Shell.R(proc.exitValue(), sb.toString())
        } catch (t: Throwable) {
            Shell.R(-2, t.message ?: t.javaClass.simpleName)
        }
    }
}
