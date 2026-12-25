package com.droiddeck.launcher.files

import androidx.annotation.StringRes
import com.droiddeck.launcher.R
import java.io.FileNotFoundException
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.NoSuchFileException
import java.nio.file.ReadOnlyFileSystemException

/** Why a file was left out, in terms someone can act on. */
internal enum class FileFault(@StringRes val text: Int) {
    NO_ACCESS(R.string.fx_fault_access),
    NO_SPACE(R.string.fx_fault_space),
    TOO_BIG(R.string.fx_fault_too_big),
    READ_ONLY(R.string.fx_fault_read_only),
    MISSING(R.string.fx_fault_missing),
    EXISTS(R.string.fx_fault_exists),
    CHANGED(R.string.fx_fault_changed),
    BAD_NAME(R.string.fx_fault_name),
    LINKS(R.string.fx_fault_links),
    OUTSIDE(R.string.fx_fault_outside),
    ITSELF(R.string.fx_fault_itself),
    NO_TRASH(R.string.fx_fault_no_trash),
    PASSWORD(R.string.fx_fault_password),
    DAMAGED(R.string.fx_fault_damaged),
    NEEDS_LINUX(R.string.fx_fault_linux),
    UNSUPPORTED(R.string.fx_fault_unsupported),
    OTHER(R.string.fx_fault_other);

    companion object {
        fun of(error: Throwable): FileFault {
            if (error is ArchiveException) return when (error.reason) {
                ArchiveException.Reason.PASSWORD_NEEDED, ArchiveException.Reason.WRONG_PASSWORD -> PASSWORD
                ArchiveException.Reason.NEEDS_LINUX -> NEEDS_LINUX
                ArchiveException.Reason.UNSUPPORTED -> UNSUPPORTED
                ArchiveException.Reason.DAMAGED -> DAMAGED
            }
            if (error is FileFaultException) return error.fault
            val text = generateSequence(error) { it.cause }.take(4).joinToString(" ") { it.message.orEmpty() }
            fun says(vararg parts: String) = parts.any { text.contains(it, ignoreCase = true) }
            return when {
                says("ENOSPC", "No space left", "EDQUOT", "quota") -> NO_SPACE
                says("EFBIG", "File too large") -> TOO_BIG
                error is ReadOnlyFileSystemException || says("EROFS", "Read-only file system") -> READ_ONLY
                error is AccessDeniedException || error is SecurityException || says("EACCES", "EPERM", "Permission denied", "not permitted") -> NO_ACCESS
                error is FileAlreadyExistsException || says("EEXIST", "File exists") -> EXISTS
                error is NoSuchFileException || says("ENOENT", "No such file") -> MISSING
                says("ENAMETOOLONG", "File name too long", "EINVAL", "Invalid argument") -> BAD_NAME
                error is FileNotFoundException -> MISSING
                error is java.util.zip.ZipException || error is java.io.EOFException -> DAMAGED
                else -> OTHER
            }
        }
    }
}

internal class FileFaultException(val fault: FileFault, detail: String? = null) : java.io.IOException(detail ?: fault.name)
