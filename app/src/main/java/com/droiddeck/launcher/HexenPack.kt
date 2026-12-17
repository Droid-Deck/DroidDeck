package com.droiddeck.launcher

import android.content.Context
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

internal object HexenPack {
    fun supports(arch: String?) = arch == "v73" || arch == "v79"
    val stub get() = if (com.droiddeck.launcher.session.UpscaleComponent.npuArch() == "v73") "QnnHtpV73Stub" else "QnnHtpV79Stub"
    // Only this bridge and QAIRT 2.53 build may be executed. The user supplies
    // their own finalized graph, which varies with the compilation environment.
    internal val hashes = mapOf(
        "libQnnGpu.so" to "0f441a0c46229bc820aaca6c1cbb8e026aff5cae723ff1cd6057417b0495116e",
        "libhexpreview.so" to "95ea9ded4837ca455b74d87f3a9326203b926c46a6e5c65285a2244ff65c8412",
        "libQnnHtp.so" to "cb39efb87a00ee7eb10be76313630059802615dd5a6999d5a38e03dd0d95dd78",
        "libQnnSystem.so" to "c7368e5157a12467760489381b84c2ea055e020d7aad40f19e3d83a58e558b43",
        "libQnnHtpV73Stub.so" to "5ee56f7269318130306752f6232915fb5134971621fef9fcd6088afb8c969e77",
        "libQnnHtpV73Skel.so" to "a8f9c7c51721ab9f1479f99108c33e3fd04ffd09a3e3ad5c8fea665ff19bd7cc",
        "libQnnHtpV79Stub.so" to "e811ca3913421b0ca2a84d18ec3ca6cc2e726f5570450b916e61e886a0d5338a",
        "libQnnHtpV79Skel.so" to "e53eea7bf1febc87036b6214087ee228a6cca07306574c975b52598d2d7cae94",
    )
    private val names = hashes.keys + setOf("context.bin", "context.sha256", "tensors.txt", "cpu_front_back_weights.bin")
    private fun included(name: String, gpu: Boolean) = when {
        name.startsWith("libQnnHtpV") -> !gpu && name.startsWith("lib" + stub.removeSuffix("Stub"))
        name == "libQnnHtp.so" -> !gpu
        name == "libQnnGpu.so" -> gpu
        else -> true
    }
    fun dir(context: Context, gpu: Boolean, detail: Boolean = false) = File(context.noBackupFilesDir,
        if (gpu) "hexen-gpu" else if (detail) "hexen-htp-detail" else "hexen-htp")
    fun ready(context: Context, gpu: Boolean, detail: Boolean = false) =
        names.all { !included(it, gpu) || File(dir(context, gpu, detail), it).isFile }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    // The same DLL can calibrate to slightly different scales. Check the
    // fixed header and lift weights, then match both endpoints to the CPU pack.
    private fun verifyModel(folder: File) {
        val file = File(folder, "cpu_front_back_weights.bin")
        require(file.length() == 2100L)
        val weights = file.readBytes()
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(weights, 0, 36)
        digest.update(weights, 52, weights.size - 52)
        val shape = when (digest.digest().hex()) {
            "1ad9dc6493886b107b6287d3795797d51c8a1ea8ecc190b18f9147d19034ea0a" -> "192 320"
            "04a21d6f7f57079e8ab407bb7f84846b0daa89aae9d0f8bed1d884ed3873ebcd" -> "64 128"
            else -> error("Unknown HexEn weights")
        }
        val params = ByteBuffer.wrap(weights, 36, 16).order(ByteOrder.LITTLE_ENDIAN)
        val tensors = File(folder, "tensors.txt")
        require(tensors.length() in 1L..512L)
        val lines = tensors.readLines()
        require(lines.size == 2)
        fun endpoint(line: String, name: String, channels: Int) {
            val scale = params.float
            val zero = params.int
            val token = line.split(' ')[4]
            require(token.matches(Regex("[0-9.eE+-]+")) && token.toFloat() == scale && scale in 1e-7f..0.01f)
            require(zero in 0..65535 && line == "$name 16 0 $token $zero 4 1 $shape $channels -")
        }
        endpoint(lines[0], "b0_in 1", 32)
        endpoint(lines[1], "b70_end 2", 4)
    }

    fun verify(folder: File, gpu: Boolean) {
        verifyModel(folder)
        val context = File(folder, "context.sha256")
        require(context.length() == 64L)
        for ((name, hash) in hashes + ("context.bin" to context.readText())) {
            if (!included(name, gpu)) continue
            val file = File(folder, name)
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { stream ->
                val bytes = ByteArray(131072)
                while (true) {
                    val n = stream.read(bytes)
                    if (n < 0) break
                    digest.update(bytes, 0, n)
                }
            }
            require(digest.digest().hex() == hash) { name }
        }
    }

    @Synchronized fun activate(dest: File, work: File, gpu: Boolean) {
        val stage = File(dest.parentFile, "hexen-stage")
        val old = File(dest.parentFile, "hexen-old")
        stage.deleteRecursively()
        check(stage.mkdir())
        try {
            val model = File(work, "model")
            for (name in names.filter { included(it, gpu) }) {
                val file = File(stage, name)
                when (name) {
                    "context.sha256" -> continue
                    "context.bin" -> {
                        check(File(model, "context/context.bin").renameTo(file))
                        require(file.length() in 1..(if (gpu) 420_000_000L else 140_000_000L))
                        val digest = MessageDigest.getInstance("SHA-256")
                        file.inputStream().use { input ->
                            val buf = ByteArray(131072)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                digest.update(buf, 0, n)
                            }
                        }
                        val checksum = File(stage, "context.sha256")
                        checksum.writeText(digest.digest().hex())
                        check(checksum.setReadOnly())
                    }
                    else -> check(File(if (name.startsWith("lib")) work else model, name).renameTo(file))
                }
                check(file.setReadOnly())
            }
            verify(stage, gpu)
            if (dest.exists()) {
                old.deleteRecursively()
                check(dest.renameTo(old))
            }
            if (!stage.renameTo(dest)) {
                old.renameTo(dest)
                error("Cannot install HexEn")
            }
            old.deleteRecursively()
        } finally {
            stage.deleteRecursively()
        }
    }
}
