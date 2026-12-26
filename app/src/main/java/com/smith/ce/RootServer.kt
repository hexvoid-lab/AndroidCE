package com.smith.ce

import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.Executors
import kotlin.system.exitProcess

/**
 * Точка входа root-демона. Запускается так:
 *   su -c "app_process -Djava.class.path=<apk> /system/bin com.smith.ce.RootServer <path/libce_core.so>"
 * Общение с UI по stdin/stdout (pipe, наследуется от su) - никаких открытых сокетов,
 * поэтому другие приложения подключиться к root-демону не могут.
 *
 * Запрос:  "<id> <команда>\n"
 * Ответ:   \u001E<id>\u001F<payload>\u0003
 */
object RootServer {
    @JvmStatic
    fun main(args: Array<String>) {
        val input = FileInputStream(FileDescriptor.`in`).bufferedReader(Charsets.UTF_8)
        val out = FileOutputStream(FileDescriptor.out)
        val lock = Any()
        fun send(id: String, payload: String) = synchronized(lock) {
            out.write("\u001E$id\u001F$payload\u0003".toByteArray(Charsets.UTF_8))
            out.flush()
        }

        // Сначала абсолютный путь, потом - через java.library.path (его передаёт RootShell)
        try {
            System.load(args[0])
        } catch (e: Throwable) {
            try {
                System.loadLibrary("ce_core")
            } catch (e2: Throwable) {
                send("0", "ERR не удалось загрузить libce_core.so: ${e.message} / ${e2.message}")
                exitProcess(1)
            }
        }

        val worker = Executors.newSingleThreadExecutor()
        send("0", "READY")

        while (true) {
            val line = input.readLine() ?: break          // UI умер -> выходим, сняв SIGSTOP/freeze
            val sp = line.indexOf(' ')
            if (sp < 0) continue
            val id = line.substring(0, sp)
            val cmd = line.substring(sp + 1)
            when (cmd) {
                "QUIT" -> { send(id, "OK"); break }
                // эти две не должны стоять в очереди за долгим сканом
                "PROGRESS", "CANCEL" -> send(id, safe(cmd))
                else -> worker.execute { send(id, safe(cmd)) }
            }
        }
        try { NativeBridge.exec("DETACH") } catch (_: Throwable) {}
        exitProcess(0)
    }

    private fun safe(cmd: String): String =
        try { NativeBridge.exec(cmd) } catch (t: Throwable) { "ERR ${t.javaClass.simpleName}: ${t.message}" }
}
