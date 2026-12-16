package com.droiddeck.launcher.stores

import android.net.Uri
import android.webkit.CookieManager

internal object WebCookies {
    fun expired(header: String?, domain: String, paths: List<String>, host: String? = null): List<String> {
        val domains = listOfNotNull(domain, host?.takeIf { it.endsWith(domain) })
        return header.orEmpty().split(';').map { it.substringBefore('=').trim() }.filter { it.isNotEmpty() }.distinct()
            .flatMap { name ->
                paths.flatMap { path ->
                    listOf("$name=; Max-Age=0; Path=$path; Secure") + domains.map { "$name=; Max-Age=0; Path=$path; Secure; Domain=$it" }
                }
            }
    }

    fun scopes(url: String, paths: List<String>): List<String> {
        val segments = runCatching { java.net.URI(url).path }.getOrNull().orEmpty().split('/').filter { it.isNotEmpty() }
        return (paths + segments.indices.map { i -> "/" + segments.take(i + 1).joinToString("/") }).distinct()
    }

    /** [expire] on the main thread: a cookie write with a callback needs a Looper, which a worker thread lacks. */
    fun expireOnMain(urls: List<String>, domain: String, paths: List<String>, done: (Int) -> Unit) {
        val looper = android.os.Looper.getMainLooper()
        if (android.os.Looper.myLooper() == looper) expire(urls, domain, paths, done)
        else android.os.Handler(looper).post { expire(urls, domain, paths, done) }
    }

    fun expire(urls: List<String>, domain: String, paths: List<String>, done: (Int) -> Unit) {
        val cookies = CookieManager.getInstance()
        val lines = urls.flatMap { url -> expired(cookies.getCookie(url), domain, scopes(url, paths), Uri.parse(url).host).map { url to it } }
        if (lines.isEmpty()) {
            done(0)
            return
        }
        var left = lines.size
        for ((url, line) in lines) {
            cookies.setCookie(url, line) {
                if (--left == 0) {
                    cookies.flush()
                    done(lines.size)
                }
            }
        }
    }
}
