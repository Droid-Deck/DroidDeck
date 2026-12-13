package com.droiddeck.launcher.gameport

import android.content.Context
import com.android.apksig.ApkSigner
import org.apache.commons.compress.archivers.zip.Zip64Mode
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Date
import java.util.zip.CRC32
import java.util.zip.ZipEntry

// Puts a Steamworks stand-in in a game's APK, so the game's own Steam calls find the signed-in account instead of a
// desktop Steam client, and signs the result with a key made on this device. The idea and the file layout follow GamePort
// (gameport-project/gameport-app, GPLv3: core/patch SteamShimPatch, ZipRewriter, SigningKeyStore); the stand-in is
// GamePort's fork of the Goldberg Steam emulator (LGPLv3, gameport-project/gameport-steamworks-shim), see docs/third-party.
object GamePortPatch {
    const val SHIM_ASSET = "gameport/libsteamclient.so"
    const val SHIM_PATH = "lib/arm64-v8a/libsteamclient.so"
    const val CONFIG_PATH = "assets/gameport/steam.cfg"
    private const val MIN_SDK = 26
    private const val ALIGN_DEFAULT = 4
    private const val ALIGN_NATIVE_LIB = 16 * 1024
    private const val ALIGN_EXTRA_ID = 0xD935
    private const val LOCAL_HEADER_SIZE = 30
    private const val EXTRA_HEADER_SIZE = 4
    private const val PIECE = 1 shl 20
    private val SIGNATURE_FILE = Regex("META-INF/[^/]+\\.(SF|RSA|DSA|EC|MF)")

    // What the stand-in reads at every launch: public account data only.
    internal fun config(appId: Int, steamId: String, name: String): String =
        "appid=$appId\nsteamid=$steamId\nname=${name.replace('\n', ' ').replace('\r', ' ').trim()}\n"

    // Adds the stand-in and [config] to [input] and writes the signed result to [output].
    // [withShim] is false for the other APKs of a split install: they only need the same signature as the base.
    fun patch(context: Context, input: File, output: File, config: String, withShim: Boolean = true) {
        val unsigned = File(output.parentFile, output.name + ".unsigned")
        try {
            val added = if (!withShim) emptyMap() else {
                val shim = context.assets.open(SHIM_ASSET).use { it.readBytes() }
                mapOf(SHIM_PATH to shim, CONFIG_PATH to config.toByteArray())
            }
            rewrite(input, unsigned, added)
            val store = keyStore(File(context.filesDir, "gameport/signing.p12"))
            val key = store.getKey(ALIAS, PASSWORD) as PrivateKey
            val certificate = store.getCertificate(ALIAS) as X509Certificate
            ApkSigner.Builder(listOf(ApkSigner.SignerConfig.Builder("droiddeck-gameport", key, listOf(certificate)).build()))
                .setInputApk(unsigned).setOutputApk(output).setMinSdkVersion(MIN_SDK)
                // v2 and v3 are enough from Android 7, and the entries are aligned already: keep them where they are.
                .setV1SigningEnabled(false).setAlignmentPreserved(true).setLibraryPageAlignmentBytes(ALIGN_NATIVE_LIB)
                .build().sign()
        } finally {
            unsigned.delete()
        }
    }

    // Every other entry is copied as it is, without decompressing, so a large game costs little time and memory.
    private fun rewrite(input: File, output: File, added: Map<String, ByteArray>) {
        ZipFile.builder().setFile(input).get().use { source ->
            ZipArchiveOutputStream(output).use { out ->
                out.setUseZip64(Zip64Mode.AsNeeded)
                for (entry in source.entries) {
                    val name = entry.name
                    if (entry.isDirectory || name in added || (name.startsWith("META-INF/") && SIGNATURE_FILE.matches(name))) continue
                    // The old alignment padding goes: it would throw the new offsets off.
                    val copy = ZipArchiveEntry(entry).apply { setExtraFields(emptyArray()) }
                    if (copy.method == ZipEntry.STORED) copy.setExtra(alignment(out.bytesWritten, name))
                    out.addRawArchiveEntry(copy, source.getRawInputStream(entry))
                }
                added.forEach { (name, bytes) ->
                    val entry = ZipArchiveEntry(name).apply {
                        method = ZipEntry.STORED
                        size = bytes.size.toLong(); compressedSize = bytes.size.toLong()
                        crc = CRC32().apply { update(bytes) }.value
                        setExtra(alignment(out.bytesWritten, name))
                    }
                    out.putArchiveEntry(entry)
                    var offset = 0
                    while (offset < bytes.size) { val n = minOf(PIECE, bytes.size - offset); out.write(bytes, offset, n); offset += n }
                    out.closeArchiveEntry()
                }
            }
        }
    }

    // Padding, as a zipalign-style extra field, that puts a stored entry's data on an aligned offset (native libraries are mapped from the APK).
    private fun alignment(offset: Long, name: String): ByteArray {
        val alignment = if (name.endsWith(".so")) ALIGN_NATIVE_LIB else ALIGN_DEFAULT
        val headerEnd = offset + LOCAL_HEADER_SIZE + name.toByteArray(Charsets.UTF_8).size
        var padding = ((alignment - headerEnd % alignment) % alignment).toInt()
        if (padding == 0) return ByteArray(0)
        if (padding < EXTRA_HEADER_SIZE) padding += alignment
        return ByteArray(padding).also {
            it[0] = (ALIGN_EXTRA_ID and 0xFF).toByte(); it[1] = (ALIGN_EXTRA_ID shr 8).toByte()
            val data = padding - EXTRA_HEADER_SIZE
            it[2] = (data and 0xFF).toByte(); it[3] = (data shr 8).toByte()
        }
    }

    private const val ALIAS = "gameport"
    private val PASSWORD = "droiddeck-gameport".toCharArray()

    // The key patched games are signed with: made on first use, on this device only, kept in the app's private storage.
    private fun keyStore(file: File): KeyStore {
        val store = KeyStore.getInstance("PKCS12")
        if (file.exists()) return store.apply { file.inputStream().use { load(it, PASSWORD) } }
        store.load(null, PASSWORD)
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val subject = X500Name("CN=DroidDeck GamePort")
        val now = System.currentTimeMillis()
        val day = 24L * 3600_000
        val certificate = JcaX509CertificateConverter().getCertificate(
            JcaX509v3CertificateBuilder(subject, BigInteger.valueOf(now), Date(now - day), Date(now + 30 * 365 * day), subject, pair.public)
                .build(JcaContentSignerBuilder("SHA256withRSA").build(pair.private)),
        )
        store.setKeyEntry(ALIAS, pair.private, PASSWORD, arrayOf(certificate))
        file.parentFile?.mkdirs()
        file.outputStream().use { store.store(it, PASSWORD) }
        return store
    }
}
