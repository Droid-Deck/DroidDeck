package com.droiddeck.launcher.files

import android.webkit.MimeTypeMap

internal enum class FileKind { FOLDER, IMAGE, VIDEO, AUDIO, TEXT, PDF, ARCHIVE, ANDROID_APP, WINDOWS_APP, LINUX_APP, ROM, DISC, SAVE, FONT, OTHER }

internal object FileKinds {
    private val IMAGE = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "heic", "heif", "avif", "ico", "svg")
    private val VIDEO = setOf("mp4", "mkv", "webm", "avi", "mov", "m4v", "3gp", "ts", "flv", "wmv", "mpg", "mpeg", "ogv")
    private val AUDIO = setOf("mp3", "flac", "ogg", "opus", "wav", "m4a", "aac", "wma", "mid", "midi", "aif", "aiff")
    private val TEXT = setOf(
        "txt", "md", "log", "cfg", "conf", "ini", "json", "xml", "yaml", "yml", "toml", "csv", "tsv", "html", "htm", "css", "js", "ts", "kt",
        "java", "py", "c", "h", "cpp", "hpp", "rs", "go", "lua", "vdf", "acf", "reg", "nfo", "desktop", "service", "properties", "gradle",
        "srt", "ass", "vtt", "m3u", "m3u8", "cue", "gdi", "diff", "patch", "sql", "env", "glsl", "hlsl", "slang", "slangp",
    )
    private val WINDOWS = setOf("exe", "msi", "bat", "cmd", "lnk")
    private val LINUX = setOf("sh", "appimage", "run", "flatpak", "flatpakref", "deb", "rpm", "x86_64", "x86")
    private val ANDROID = setOf("apk", "apks", "xapk", "apkm")
    private val ROM = setOf(
        "gba", "gbc", "gb", "nes", "sfc", "smc", "n64", "z64", "v64", "nds", "3ds", "cia", "cci", "nsp", "xci", "nsz", "xcz", "gg", "sms", "md",
        "gen", "smd", "32x", "pce", "ngp", "ngc", "ws", "wsc", "a26", "a78", "lnx", "vb", "vpk", "pbp", "wad", "wua", "rpx", "fds", "unf",
    ) - "md"
    private val DISC = setOf("iso", "chd", "cso", "zso", "rvz", "wbfs", "gcm", "gcz", "wia", "bin", "img", "mdf", "mds", "nrg", "cdi", "ciso", "ecm", "pkg")
    private val SAVE = setOf("sav", "srm", "state", "dsv", "eep", "mcr", "mcd", "ps2", "gci", "vmp", "savestate")
    private val FONT = setOf("ttf", "otf", "woff", "woff2", "ttc")

    private val EXTRA_MIME = mapOf(
        "7z" to "application/x-7z-compressed", "rar" to "application/vnd.rar", "zst" to "application/zstd", "xz" to "application/x-xz",
        "apk" to "application/vnd.android.package-archive", "mkv" to "video/x-matroska", "flac" to "audio/flac", "opus" to "audio/ogg",
        "json" to "application/json", "md" to "text/markdown", "log" to "text/plain", "ini" to "text/plain", "cfg" to "text/plain",
        "conf" to "text/plain", "vdf" to "text/plain", "acf" to "text/plain", "cue" to "text/plain", "iso" to "application/x-iso9660-image",
        "exe" to "application/x-msdownload", "nds" to "application/x-nintendo-ds-rom", "gba" to "application/x-gba-rom",
    )

    fun extension(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot <= 0 || dot == name.lastIndex) "" else name.substring(dot + 1).lowercase()
    }

    fun of(name: String): FileKind {
        val ext = extension(name)
        return when {
            ext.isEmpty() -> FileKind.OTHER
            ext in ANDROID -> FileKind.ANDROID_APP
            ArchiveFormat.of(name) != null -> FileKind.ARCHIVE
            ext in IMAGE -> FileKind.IMAGE
            ext in VIDEO -> FileKind.VIDEO
            ext in AUDIO -> FileKind.AUDIO
            ext == "pdf" -> FileKind.PDF
            ext in WINDOWS -> FileKind.WINDOWS_APP
            ext in LINUX -> FileKind.LINUX_APP
            ext in SAVE -> FileKind.SAVE
            ext in ROM -> FileKind.ROM
            ext in DISC -> FileKind.DISC
            ext in TEXT -> FileKind.TEXT
            ext in FONT -> FileKind.FONT
            else -> FileKind.OTHER
        }
    }

    fun mime(name: String): String {
        val ext = extension(name)
        return EXTRA_MIME[ext] ?: runCatching { MimeTypeMap.getSingleton()?.getMimeTypeFromExtension(ext) }.getOrNull()
            ?: if (of(name) == FileKind.TEXT) "text/plain" else "application/octet-stream"
    }

    /** The narrowest type that covers every name, for sharing several files at once. */
    fun commonMime(names: List<String>): String {
        val types = names.map(::mime).distinct()
        if (types.size == 1) return types.first()
        val groups = types.map { it.substringBefore('/') }.distinct()
        return if (groups.size == 1) groups.first() + "/*" else "*/*"
    }
}
