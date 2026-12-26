package com.smith.ce

import android.content.Context
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Клиент root-демона: запускает `su`, а в нём app_process с RootServer, и мультиплексирует запросы по id. */
object RootShell {
    private const val START = '\u001E'
    private const val SEP = '\u001F'
    private const val END = '\u0003'

    private var proc: Process? = null
    private var stdin: OutputStream? = null
    private val wlock = Any()
    private val pending = ConcurrentHashMap<Int, CompletableFuture<String>>()
    private val nextId = AtomicInteger(1)
    private val errTail = StringBuffer()

    @Volatile var alive = false
        private set

    /** null = успех, иначе текст ошибки. Блокирующий (ждёт диалог Magisk) - только из фонового потока. */
    @Synchronized
    fun start(ctx: Context): String? {
        if (alive) return null
        try {
            val ai = ctx.applicationInfo
            val apk = ai.sourceDir
            val lib = ai.nativeLibraryDir + "/libce_core.so"
            if (!File(lib).exists())
                return "libce_core.so не извлечена:\n$lib\nНужен useLegacyPackaging / extractNativeLibs=true."

            errTail.setLength(0)
            val p = ProcessBuilder("su").start()
            proc = p
            stdin = p.outputStream

            Thread {
                try {
                    p.errorStream.bufferedReader().forEachLine {
                        errTail.append(it).append('\n')
                        if (errTail.length > 3000) errTail.delete(0, errTail.length - 3000)
                    }
                } catch (_: Exception) {}
            }.apply { isDaemon = true }.start()

            val ready = CountDownLatch(1)
            Thread { readLoop(p.inputStream, ready) }.apply { isDaemon = true }.start()

            val libDir = ai.nativeLibraryDir
            val cmd = "exec app_process -Djava.class.path='$apk' -Djava.library.path='$libDir' " +
                    "/system/bin --nice-name=ce_root com.smith.ce.RootServer '$lib'\n"
            synchronized(wlock) { stdin!!.write(cmd.toByteArray()); stdin!!.flush() }

            if (!ready.await(90, TimeUnit.SECONDS) || !alive) {
                val e = errTail.toString().trim()
                kill()
                return "Root-демон не запустился (su отклонён или app_process упал).\n$e"
            }
            val pong = call("PING")
            if (pong != "OK 0") { kill(); return "Демон работает не от root: $pong" }
            return null
        } catch (e: Exception) {
            kill()
            return "su не найден / нет root: ${e.message}"
        }
    }

    private fun readLoop(ins: InputStream, ready: CountDownLatch) {
        val sb = StringBuilder()
        try {
            val r = ins.reader(Charsets.UTF_8).buffered(1 shl 16)
            while (true) {
                val c = r.read()
                if (c < 0) break
                if (c.toChar() == END) {
                    val s = sb.indexOf(START.toString())
                    if (s >= 0) handleFrame(sb.substring(s + 1), ready)
                    sb.setLength(0)
                } else sb.append(c.toChar())
            }
        } catch (_: Exception) {}
        alive = false
        for (f in pending.values) f.complete("ERR root-демон завершился")
        pending.clear()
        ready.countDown()
    }

    private fun handleFrame(f: String, ready: CountDownLatch) {
        val sep = f.indexOf(SEP)
        if (sep < 0) return
        val id = f.substring(0, sep).toIntOrNull() ?: return
        val payload = f.substring(sep + 1)
        if (id == 0) {
            if (payload == "READY") alive = true else errTail.append(payload).append('\n')
            ready.countDown()
        }
        else pending.remove(id)?.complete(payload)
    }

    /** Синхронный вызов. Возвращает "OK ..." или "ERR ...". */
    fun call(cmd: String): String {
        if (!alive && cmd != "PING") return "ERR нет root-демона"
        val id = nextId.getAndIncrement()
        val f = CompletableFuture<String>()
        pending[id] = f
        try {
            synchronized(wlock) { stdin!!.write("$id $cmd\n".toByteArray()); stdin!!.flush() }
        } catch (e: Exception) {
            pending.remove(id)
            return "ERR ${e.message}"
        }
        return try { f.get() } catch (e: Exception) { "ERR ${e.message}" }
    }

    fun shutdown() {
        if (alive) try { call("QUIT") } catch (_: Exception) {}
        kill()
    }

    private fun kill() {
        alive = false
        try { proc?.destroy() } catch (_: Exception) {}
        proc = null
    }
}

fun String.isOk() = startsWith("OK")
/** Строки payload после первой ("OK ...\n..."). */
fun String.payloadLines(): List<String> = split('\n').drop(1).filter { it.isNotEmpty() }
