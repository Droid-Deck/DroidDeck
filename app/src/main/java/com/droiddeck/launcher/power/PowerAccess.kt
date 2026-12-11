package com.droiddeck.launcher.power

import android.content.Context
import android.os.IBinder
import android.os.Parcel
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** How DroidDeck is allowed to write clock limits and the fan on this device. */
enum class PowerAccess { SERVICE, ROOT, NONE }

/** Runs short shell commands with the rights the device gives DroidDeck. */
internal interface PowerWriter {
    val access: PowerAccess

    /** One command, one line of output back. Null when it could not run at all. */
    fun exec(command: String): String?

    /** Runs a script a line at a time, packed into as few commands as the writer's size limit allows. */
    fun run(script: String): Boolean {
        var ok = true
        val batch = StringBuilder()
        fun flush() {
            if (batch.isNotEmpty()) {
                if (exec(batch.toString()) == null) ok = false
                batch.setLength(0)
            }
        }
        for (line in script.lines().map { it.trim() }.filter { it.isNotEmpty() }) {
            if (batch.isNotEmpty() && batch.length + line.length + 2 > MAX_COMMAND) flush()
            if (batch.isNotEmpty()) batch.append("; ")
            batch.append(line)
        }
        flush()
        return ok
    }

    /** Several files in as few commands as fit; a missing or unreadable file reads as null. [tool] names the reader. */
    fun readMany(paths: List<String>, tool: String = "cat"): Map<String, String?> {
        val out = LinkedHashMap<String, String?>()
        fun command(group: List<String>) = "echo \"" + group.joinToString("|") { "$($tool $it 2>/dev/null)" } + "\""
        var group = ArrayList<String>()
        fun flush() {
            if (group.isEmpty()) return
            val parts = exec(command(group))?.split("|")
            group.forEachIndexed { i, path -> out[path] = parts?.getOrNull(i)?.trim()?.takeIf { it.isNotEmpty() } }
            group = ArrayList()
        }
        for (path in paths) {
            if (group.isNotEmpty() && command(group + path).length > MAX_COMMAND) flush()
            group.add(path)
        }
        flush()
        return out
    }

    companion object {
        /** The device service copies a command into a 256-byte buffer, so nothing longer may be sent. */
        const val MAX_COMMAND = 240
    }
}

/** Reads sysfs through the writer, for the nodes an app is not allowed to open. */
internal class PrivilegedSysFs(private val writer: PowerWriter) : SysFs {
    override fun read(path: String): String? = writer.readMany(listOf(path))[path]
    override fun readMany(paths: List<String>): Map<String, String?> = writer.readMany(paths)

    override fun list(path: String): List<String> =
        writer.exec("echo $(ls $path 2>/dev/null)")?.trim()?.split(Regex("\\s+"))?.filter { it.isNotEmpty() }.orEmpty()
}

/** Picks how this device lets DroidDeck write. Root is only ever tried after the user has asked for it. */
internal object PowerWriters {
    fun pick(context: Context): PowerWriter? {
        ServiceWriter.open()?.let { return it }
        if (context.getSharedPreferences("power", Context.MODE_PRIVATE).getBoolean("root.allowed", false)) {
            RootWriter.open()?.let { return it }
        }
        return null
    }

    /** True when a root helper is on the device, without running it: running it could raise a root prompt. */
    fun rootCouldWork(): Boolean = listOf("/system/xbin/su", "/system/bin/su", "/sbin/su", "/debug_ramdisk/su", "/data/adb/magisk/su")
        .any { File(it).exists() }
}

/**
 * The privileged service some handhelds ship in firmware. It runs one shell command per call as root, takes no
 * interface token, and answers with the first line of output. ClusterTune first showed that apps can use it without
 * root, and PULSE built on that; the call layout here was worked out from the service itself.
 */
internal class ServiceWriter private constructor(private val binder: IBinder) : PowerWriter {
    override val access = PowerAccess.SERVICE

    /** A call that does not come back within a few seconds counts as failed, so a stuck service cannot wedge Power. */
    override fun exec(command: String): String? {
        if (command.length > PowerWriter.MAX_COMMAND) return null
        val call = CALLS.submit<String?> { transact(command) }
        return try {
            call.get(CALL_TIMEOUT_S, TimeUnit.SECONDS)
        } catch (e: Exception) {
            call.cancel(true)
            null
        }
    }

    private fun transact(command: String): String? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInt(1)
            data.writeString(command)
            if (!binder.transact(0, data, reply, 0)) return null
            // A native service: the reply is the output as a byte array, with no exception header in front.
            reply.setDataPosition(0)
            (reply.createByteArray()?.toString(Charsets.UTF_8) ?: "").trimEnd('\u0000', '\n', '\r')
        } catch (e: Throwable) {
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    companion object {
        private const val SERVICE = "PServerBinder"
        private const val CALL_TIMEOUT_S = 5L
        private val CALLS = Executors.newCachedThreadPool { r -> Thread(r, "power-binder").apply { isDaemon = true } }

        fun open(): ServiceWriter? = runCatching {
            val manager = Class.forName("android.os.ServiceManager")
            val binder = manager.getMethod("getService", String::class.java).invoke(null, SERVICE) as? IBinder
            binder?.takeIf { it.pingBinder() }?.let { ServiceWriter(it) }
        }.getOrNull()?.takeIf { it.exec("id")?.contains("uid=0") == true }
    }
}

internal class RootWriter private constructor() : PowerWriter {
    override val access = PowerAccess.ROOT

    override fun exec(command: String): String? = runCatching {
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor()
        text.lineSequence().firstOrNull()?.trim().orEmpty()
    }.getOrNull()

    /** Root has no command-size limit, so the whole script goes in one shell. */
    override fun run(script: String): Boolean = runCatching {
        val process = ProcessBuilder("su", "-c", "sh").redirectErrorStream(true).start()
        process.outputStream.use { it.write(script.toByteArray()); it.write("\nexit\n".toByteArray()) }
        process.inputStream.readBytes()
        process.waitFor() == 0
    }.getOrDefault(false)

    companion object {
        fun open(): RootWriter? = RootWriter().takeIf { it.exec("id")?.contains("uid=0") == true }
    }
}
