package app.podhub.download

import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import app.podhub.crypto.Vault
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Connexion au compte YouTube, nécessaire pour les vidéos réservées aux membres.
 * Deux sources de cookies, passées à yt-dlp au format Netscape (--cookies) :
 *  1. un cookies.txt importé (exporté depuis le navigateur du PC), stocké chiffré ;
 *  2. sinon, les cookies de la connexion faite dans le navigateur intégré de l'appli.
 * yt-dlp a besoin d'un fichier en clair : il n'existe que le temps d'un appel ([withCookieFile]).
 */
object YoutubeAuth {
    private const val YT = "https://www.youtube.com"
    private fun importedFile(ctx: Context) = File(ctx.filesDir, "yt_cookies_imported.enc")
    private fun legacyFiles(ctx: Context) =
        listOf(File(ctx.filesDir, "yt_cookies_imported.txt"), File(ctx.filesDir, "yt_cookies_web.txt"))

    fun isLoggedIn(ctx: Context): Boolean =
        importedFile(ctx).exists() || webCookies().any { it.first == "SAPISID" || it.first == "__Secure-3PAPISID" }

    /**
     * Donne à [block] un fichier cookies en clair (ou null si pas connecté), effacé juste après.
     * inline : [block] peut appeler des fonctions suspend.
     */
    inline fun <T> withCookieFile(ctx: Context, block: (File?) -> T): T {
        val file = writeTempCookies(ctx)
        try {
            return block(file)
        } finally {
            file?.delete()
        }
    }

    fun writeTempCookies(ctx: Context): File? {
        val text = importedFile(ctx).takeIf { it.exists() }?.let { String(Vault.openBytes(it.readBytes())) }
            ?: webCookiesAsNetscape()
            ?: return null
        val dir = File(ctx.noBackupFilesDir, "tmp").apply { mkdirs() }
        return File(dir, "c${UUID.randomUUID()}.txt").apply { writeText(text) }
    }

    private fun webCookiesAsNetscape(): String? {
        val cookies = webCookies()
        if (cookies.none { it.first == "SAPISID" || it.first == "__Secure-3PAPISID" }) return null
        val expiry = System.currentTimeMillis() / 1000 + 365L * 24 * 3600
        return buildString {
            appendLine("# Netscape HTTP Cookie File")
            cookies.forEach { (k, v) -> appendLine(".youtube.com\tTRUE\t/\tTRUE\t$expiry\t$k\t$v") }
        }
    }

    fun import(ctx: Context, uri: Uri) {
        val text = ctx.contentResolver.openInputStream(uri)?.use { it.bufferedReader().readText() }
            ?: throw IOException("Fichier illisible")
        if ("youtube.com" !in text) throw IOException("Ce fichier ne contient pas de cookies YouTube")
        importedFile(ctx).writeBytes(Vault.sealBytes(text.toByteArray()))
    }

    /** Anciennes versions : cookies stockés en clair => chiffrés, ou supprimés s'ils sont régénérables. */
    fun migrate(ctx: Context) {
        val (imported, web) = legacyFiles(ctx)
        if (imported.exists()) {
            importedFile(ctx).writeBytes(Vault.sealBytes(imported.readBytes()))
            imported.delete()
        }
        web.delete()
        File(ctx.noBackupFilesDir, "tmp").listFiles()?.forEach { it.delete() } // restes d'un plantage
    }

    fun logout(ctx: Context) {
        importedFile(ctx).delete()
        legacyFiles(ctx).forEach { it.delete() }
        val cm = CookieManager.getInstance()
        for (domain in listOf(YT, "https://accounts.google.com", "https://www.google.com")) {
            cm.getCookie(domain)?.split(";")?.forEach { c ->
                val name = c.substringBefore('=').trim()
                val host = Uri.parse(domain).host!!.removePrefix("www.")
                cm.setCookie(domain, "$name=; Max-Age=0; Path=/; Domain=.$host")
                cm.setCookie(domain, "$name=; Max-Age=0; Path=/")
            }
        }
        cm.flush()
    }

    private fun webCookies(): List<Pair<String, String>> =
        CookieManager.getInstance().getCookie(YT).orEmpty().split(";").mapNotNull { c ->
            val i = c.indexOf('=')
            if (i <= 0) null else c.substring(0, i).trim() to c.substring(i + 1).trim()
        }
}
