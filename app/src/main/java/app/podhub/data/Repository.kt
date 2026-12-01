package app.podhub.data

import android.content.Context
import android.net.Uri
import android.text.Html
import android.util.Log
import app.podhub.crypto.Vault
import app.podhub.PodHubApp
import app.podhub.download.DownloadWorker
import app.podhub.download.YoutubeAuth
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import app.podhub.feed.FeedParser
import app.podhub.feed.ParsedEpisode
import app.podhub.feed.ParsedFeed
import java.text.SimpleDateFormat
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** L'URL renvoie une page web : on retente alors avec yt-dlp. */
class NotAFeedException : IOException("Cette URL est une page web, pas un flux RSS")

class Repository(private val context: Context, val db: AppDatabase) {

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    companion object {
        const val YT_SINGLES_URL = "podhub://youtube/videos"
        const val ODEON_LIBRARY_URL = "podhub://od3on/bibliotheque"
        const val ODYSEE_SINGLES_URL = "podhub://odysee/videos"
        const val WEB_SINGLES_URL = "podhub://web/videos"

        /** Épisodes qu'il faut convertir en MP3 avant lecture (pas de fichier audio direct). */
        fun mustDownloadFirst(p: Podcast, mediaUrl: String) =
            p.type == SourceType.YOUTUBE || p.type == SourceType.WEB || ".m3u8" in mediaUrl ||
                (p.type == SourceType.ODYSEE && "/\$/rss/media/" !in mediaUrl)
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0 Mobile Safari/537.36"

        private val YT_VIDEO = Regex("""(?:youtube\.com/(?:watch\?v=|shorts/|live/)|youtu\.be/)([\w-]{11})""")
        private val YT_PLAYLIST = Regex("""[?&]list=([\w-]+)""")
        private val YT_CHANNEL_ID = Regex("""youtube\.com/channel/(UC[\w-]{22})""")

        fun authHeader(p: Podcast): String? =
            if (!p.username.isNullOrBlank()) Credentials.basic(p.username, Vault.open(p.password).orEmpty()) else null

        fun isVirtual(p: Podcast) = p.feedUrl.startsWith("podhub://")
    }

    // ---------- Ajout de sources ----------

    /** Ajoute une source. Renvoie l'id du podcast (ou de la bibliothèque concernée). */
    suspend fun addSource(type: SourceType, rawUrl: String, user: String?, pass: String?): Long =
        withContext(Dispatchers.IO) {
            val url = rawUrl.trim()
            if (type == SourceType.YOUTUBE || YT_VIDEO.containsMatchIn(url) || "youtube.com/" in url) {
                return@withContext addYoutube(url)
            }
            if (type == SourceType.ODYSEE || "odysee.com/" in url) {
                return@withContext addOdysee(url)
            }
            if (type == SourceType.WEB) return@withContext addWeb(url)
            db.podcasts().byUrl(url)?.let { return@withContext it.id }
            val probe = Podcast(type = type, title = "", feedUrl = url,
                username = user?.takeIf { it.isNotBlank() }, password = Vault.seal(pass?.takeIf { it.isNotBlank() }))
            val feed = try {
                fetchFeed(probe)
            } catch (e: Exception) {
                // Pas un flux RSS (page web, XML invalide) : on tente les ~1800 sites gérés par yt-dlp.
                val notAFeed = e is NotAFeedException || e is org.xmlpull.v1.XmlPullParserException
                if (type == SourceType.RSS && notAFeed) return@withContext addWeb(url) else throw e
            }
            val id = db.podcasts().insert(
                probe.copy(
                    title = feed.title, description = feed.description, author = feed.author,
                    imageUrl = feed.imageUrl, lastRefreshed = System.currentTimeMillis(),
                )
            )
            insertEpisodes(id, feed.episodes)
            id
        }

    /**
     * Odysee : une chaîne (odysee.com/@nom:x) s'abonne via son flux RSS officiel ($/rss/@nom:x) ;
     * une vidéo (odysee.com/@nom:x/titre:y ou odysee.com/titre:y) va dans « Vidéos Odysee » et
     * est convertie en MP3 par yt-dlp.
     */
    private suspend fun addOdysee(url: String): Long {
        val segments = Uri.parse(if (url.startsWith("http")) url else "https://$url").pathSegments
        if (segments.isEmpty()) throw IOException("Lien Odysee non reconnu : colle le lien d'une chaîne ou d'une vidéo")
        val isFeed = segments.getOrNull(0) == "$" && segments.getOrNull(1) == "rss"
        val isChannel = segments.size == 1 && segments[0].startsWith("@")
        if (isFeed || isChannel) {
            val channel = if (isFeed) segments[2] else segments[0]
            val feedUrl = "https://odysee.com/\$/rss/$channel"
            db.podcasts().byUrl(feedUrl)?.let { return it.id }
            val probe = Podcast(type = SourceType.ODYSEE, title = "", feedUrl = feedUrl)
            val feed = fetchFeed(probe)
            val id = db.podcasts().insert(probe.copy(
                title = feed.title.removeSuffix(" on Odysee"), description = feed.description, author = feed.author,
                imageUrl = feed.imageUrl, lastRefreshed = System.currentTimeMillis(),
            ))
            insertEpisodes(id, feed.episodes)
            return id
        }
        // Vidéo isolée
        val pageUrl = url.substringBefore('?')
        val lib = virtualPodcast(ODYSEE_SINGLES_URL, SourceType.ODYSEE, "Vidéos Odysee")
        val html = runCatching { getText(pageUrl) }.getOrDefault("")
        fun meta(prop: String) = Regex("""<meta property="og:$prop" content="([^"]*)"""").find(html)
            ?.groupValues?.get(1)?.let { Html.fromHtml(it, Html.FROM_HTML_MODE_LEGACY).toString() }
        val ep = ParsedEpisode(
            guid = pageUrl, title = meta("title") ?: segments.last().substringBefore(':').replace('-', ' '),
            description = pageUrl, pubDate = System.currentTimeMillis(), mediaUrl = pageUrl, durationMs = 0,
            imageUrl = meta("image"),
        )
        insertEpisodes(lib.id, listOf(ep))
        val epId = db.episodes().episodesOf(lib.id).first { it.guid == pageUrl }.id
        DownloadWorker.enqueue(context, epId)
        return lib.id
    }

    private suspend fun addYoutube(url: String): Long {
        // Une vidéo isolée (sans playlist) => bibliothèque « Vidéos YouTube » + téléchargement MP3.
        val videoId = YT_VIDEO.find(url)?.groupValues?.get(1)
        val playlistId = YT_PLAYLIST.find(url)?.groupValues?.get(1)
        if (videoId != null && playlistId == null) {
            val lib = virtualPodcast(YT_SINGLES_URL, SourceType.YOUTUBE, "Vidéos YouTube")
            val title = fetchYoutubeTitle(videoId) ?: "Vidéo $videoId"
            val ep = ParsedEpisode(
                guid = videoId, title = title, description = url, pubDate = System.currentTimeMillis(),
                mediaUrl = "https://www.youtube.com/watch?v=$videoId", durationMs = 0,
                imageUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
            )
            val ids = insertEpisodes(lib.id, listOf(ep))
            val epId = ids.firstOrNull { it > 0 }
                ?: db.episodes().episodesOf(lib.id).first { it.guid == videoId }.id
            DownloadWorker.enqueue(context, epId)
            return lib.id
        }
        // Chaîne ou playlist => abonnement via le flux Atom officiel de YouTube.
        val feedUrl = when {
            playlistId != null -> "https://www.youtube.com/feeds/videos.xml?playlist_id=$playlistId"
            else -> "https://www.youtube.com/feeds/videos.xml?channel_id=${resolveChannelId(url)}"
        }
        db.podcasts().byUrl(feedUrl)?.let { return it.id }
        val probe = Podcast(type = SourceType.YOUTUBE, title = "", feedUrl = feedUrl)
        val feed = fetchFeed(probe)
        val image = runCatching { fetchYoutubeAvatar(url) }.getOrNull()
        val id = db.podcasts().insert(
            probe.copy(title = feed.title, author = feed.author, imageUrl = image ?: feed.episodes.firstOrNull()?.imageUrl,
                lastRefreshed = System.currentTimeMillis())
        )
        insertEpisodes(id, feed.episodes + fetchMembersOnly(feedUrl))
        return id
    }

    /**
     * Vidéos réservées aux membres : absentes du flux Atom public. YouTube les regroupe dans la
     * playlist « UUMO » + id de chaîne, lisible avec yt-dlp quand le compte est connecté.
     */
    private suspend fun fetchMembersOnly(feedUrl: String): List<ParsedEpisode> {
        val channelId = Regex("""channel_id=(UC[\w-]{22})""").find(feedUrl)?.groupValues?.get(1) ?: return emptyList()
        return YoutubeAuth.withCookieFile(context) { cookies ->
            if (cookies == null) return@withCookieFile emptyList()
            runCatching {
                val json = ytdlpJson("https://www.youtube.com/playlist?list=UUMO${channelId.substring(2)}", cookies)
                json.toFeed("").episodes
                    .filter { it.guid.length == 11 } // même guid que le flux Atom : pas de doublon
                    .map { it.copy(title = "🔒 " + it.title, imageUrl = "https://i.ytimg.com/vi/${it.guid}/hqdefault.jpg") }
            }.getOrElse { emptyList() } // pas membre de cette chaîne : rien à ajouter
        }
    }

    // ---------- Autres sites vidéo (yt-dlp : Dailymotion, Vimeo, Twitch, SoundCloud, Rumble…) ----------

    /**
     * Lien quelconque : yt-dlp dit s'il s'agit d'une chaîne/playlist (=> abonnement, rafraîchi via
     * yt-dlp) ou d'une vidéo (=> bibliothèque « Vidéos (autres sites) » + conversion MP3).
     */
    private suspend fun addWeb(url: String): Long {
        db.podcasts().byUrl(url)?.let { return it.id }
        val json = ytdlpJson(url)
        val now = System.currentTimeMillis()
        if (json.has("entries")) {
            val feed = json.toFeed(url)
            val id = db.podcasts().insert(Podcast(
                type = SourceType.WEB, title = feed.title, feedUrl = url, author = feed.author,
                description = feed.description, imageUrl = feed.imageUrl, lastRefreshed = now,
            ))
            insertEpisodes(id, feed.episodes)
            return id
        }
        val lib = virtualPodcast(WEB_SINGLES_URL, SourceType.WEB, "Vidéos (autres sites)")
        val ep = json.toEpisode(0, now)?.copy(pubDate = now, description = "${json.s("extractor_key") ?: "Web"} · $url")
            ?: throw IOException("Aucune vidéo trouvée à cette adresse")
        insertEpisodes(lib.id, listOf(ep))
        val epId = db.episodes().episodesOf(lib.id).first { it.guid == ep.guid }.id
        DownloadWorker.enqueue(context, epId)
        return lib.id
    }

    /** Métadonnées yt-dlp (sans télécharger) ; pour une chaîne, ses 30 dernières vidéos. */
    private suspend fun ytdlpJson(url: String, cookies: File? = null): JSONObject {
        (context.applicationContext as PodHubApp).ytdlReady.await()
        val req = YoutubeDLRequest(url).apply {
            addOption("--flat-playlist")
            addOption("-J")
            addOption("--playlist-end", "30")
            addOption("--no-warnings")
            cookies?.let { addOption("--cookies", it.absolutePath) }
        }
        val out = try {
            YoutubeDL.getInstance().execute(req).out
        } catch (e: Exception) {
            val msg = DownloadWorker.cleanYtDlpError(e).message.orEmpty()
            throw IOException(if ("Unsupported URL" in msg) "Ce site n'est pas pris en charge" else msg)
        }
        return JSONObject(out)
    }

    private fun JSONObject.s(key: String): String? =
        if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

    private fun JSONObject.thumb(): String? = s("thumbnail")?.takeIf { it.startsWith("http") }
        ?: optJSONArray("thumbnails")?.let { a ->
            (a.length() - 1 downTo 0).firstNotNullOfOrNull { i -> a.optJSONObject(i)?.s("url")?.takeIf { it.startsWith("http") } }
        }

    private fun JSONObject.toEpisode(index: Int, now: Long): ParsedEpisode? {
        val page = (s("webpage_url") ?: s("url"))?.takeIf { it.startsWith("http") } ?: return null
        val date = optLong("timestamp", 0).takeIf { it > 0 }?.times(1000)
            ?: s("upload_date")?.let { runCatching { SimpleDateFormat("yyyyMMdd", Locale.US).parse(it)!!.time }.getOrNull() }
        return ParsedEpisode(
            guid = s("id") ?: page,
            title = s("title") ?: "Vidéo",
            description = s("description"),
            pubDate = date ?: (now - index * 60_000L), // pas toujours de date en mode rapide : on garde l'ordre
            mediaUrl = page,
            durationMs = (optDouble("duration", 0.0).takeIf { !it.isNaN() } ?: 0.0).times(1000).toLong(),
            imageUrl = thumb(),
        )
    }

    private fun JSONObject.toFeed(url: String): ParsedFeed {
        val now = System.currentTimeMillis()
        val entries = optJSONArray("entries") ?: JSONArray()
        val episodes = (0 until entries.length()).mapNotNull { entries.optJSONObject(it)?.toEpisode(it, now) }
        return ParsedFeed(
            title = s("title") ?: s("uploader") ?: url,
            description = s("description"),
            author = s("uploader") ?: s("extractor_key"),
            imageUrl = thumb() ?: episodes.firstOrNull()?.imageUrl,
            episodes = episodes,
        )
    }

    private fun resolveChannelId(url: String): String {
        YT_CHANNEL_ID.find(url)?.let { return it.groupValues[1] }
        // @handle, /c/nom, /user/nom : on lit la page de la chaîne pour trouver l'identifiant UC...
        val pageUrl = if (url.startsWith("http")) url else "https://www.youtube.com/${url.removePrefix("/")}"
        val html = getText(pageUrl, ytCookies = true)
        val m = Regex("""youtube\.com/channel/(UC[\w-]{22})""").find(html)
            ?: Regex(""""(?:channelId|externalId)":"(UC[\w-]{22})"""").find(html)
            ?: throw IOException("Chaîne YouTube introuvable : $url")
        return m.groupValues[1]
    }

    private fun fetchYoutubeTitle(videoId: String): String? = runCatching {
        val json = getText("https://www.youtube.com/oembed?format=json&url=https://www.youtube.com/watch?v=$videoId")
        org.json.JSONObject(json).getString("title")
    }.getOrNull()

    private fun fetchYoutubeAvatar(url: String): String? {
        if (!url.startsWith("http")) return null
        val html = getText(url, ytCookies = true)
        return Regex("""<meta property="og:image" content="([^"]+)"""").find(html)?.groupValues?.get(1)
    }

    /** Ajoute un média capturé sur od3on (ou toute page web) dans la bibliothèque Od3on. */
    suspend fun addCapturedMedia(mediaUrl: String, title: String, pageUrl: String, imageUrl: String?): Long =
        withContext(Dispatchers.IO) {
            val lib = virtualPodcast(ODEON_LIBRARY_URL, SourceType.ODEON, "Od3on")
            val ep = ParsedEpisode(
                guid = mediaUrl.substringBefore('?'), title = title.ifBlank { "Audio od3on" }, description = pageUrl,
                pubDate = System.currentTimeMillis(), mediaUrl = mediaUrl, durationMs = 0, imageUrl = imageUrl,
            )
            insertEpisodes(lib.id, listOf(ep))
            val epId = db.episodes().episodesOf(lib.id).first { it.guid == ep.guid }.id
            // Téléchargé tout de suite : les liens od3on sont souvent signés et expirent.
            DownloadWorker.enqueue(context, epId)
            epId
        }

    private suspend fun virtualPodcast(url: String, type: SourceType, title: String): Podcast {
        db.podcasts().byUrl(url)?.let { return it }
        val id = db.podcasts().insert(Podcast(type = type, title = title, feedUrl = url))
        return db.podcasts().get(id)!!
    }

    // ---------- Rafraîchissement ----------

    /** Rafraîchit toutes les sources ; renvoie les ids des nouveaux épisodes à télécharger automatiquement. */
    suspend fun refreshAll(): List<Long> = withContext(Dispatchers.IO) {
        db.podcasts().all().filterNot(::isVirtual).flatMap { p ->
            runCatching { refresh(p) }.getOrDefault(emptyList())
        }
    }

    suspend fun refresh(p: Podcast): List<Long> = withContext(Dispatchers.IO) {
        val feed = if (p.type == SourceType.WEB) ytdlpJson(p.feedUrl).toFeed(p.feedUrl) else fetchFeed(p)
        db.podcasts().update(p.copy(
            title = feed.title.ifBlank { p.title },
            imageUrl = p.imageUrl ?: feed.imageUrl,
            description = feed.description ?: p.description,
            lastRefreshed = System.currentTimeMillis(),
        ))
        val members = if (p.type == SourceType.YOUTUBE) fetchMembersOnly(p.feedUrl) else emptyList()
        val newIds = insertEpisodes(p.id, feed.episodes + members).filter { it > 0 }
        if (p.autoDownload) newIds.forEach { DownloadWorker.enqueue(context, it) }
        newIds
    }

    private suspend fun insertEpisodes(podcastId: Long, list: List<ParsedEpisode>): List<Long> {
        val known = db.episodes().guids(podcastId).toHashSet()
        val fresh = list.filter { it.guid !in known }.map {
            Episode(
                podcastId = podcastId, guid = it.guid, title = it.title, description = it.description,
                pubDate = it.pubDate, mediaUrl = it.mediaUrl, durationMs = it.durationMs, imageUrl = it.imageUrl,
            )
        }
        return if (fresh.isEmpty()) emptyList() else db.episodes().insertAll(fresh)
    }

    private fun fetchFeed(p: Podcast) = http.newCall(
        Request.Builder().url(p.feedUrl).header("User-Agent", USER_AGENT).apply {
            authHeader(p)?.let { header("Authorization", it) }
        }.build()
    ).execute().use { resp ->
        if (resp.code == 401 || resp.code == 403) throw IOException("Accès refusé (${resp.code}) : vérifie l'URL ou les identifiants")
        if (!resp.isSuccessful) throw IOException("Erreur HTTP ${resp.code}")
        val body = resp.body ?: throw IOException("Réponse vide")
        val type = body.contentType()?.toString().orEmpty()
        if ("html" in type) throw NotAFeedException()
        FeedParser.parse(body.byteStream())
    }

    private fun getText(url: String, ytCookies: Boolean = false): String = http.newCall(
        Request.Builder().url(url).header("User-Agent", USER_AGENT)
            .apply { if (ytCookies) header("Cookie", "CONSENT=YES+1; SOCS=CAI") }
            .header("Accept-Language", "fr,en;q=0.8").build()
    ).execute().use { r ->
        if (!r.isSuccessful) throw IOException("Erreur HTTP ${r.code}")
        r.body!!.string()
    }

    // ---------- Gestion ----------

    suspend fun deletePodcast(p: Podcast) = withContext(Dispatchers.IO) {
        db.episodes().episodesOf(p.id).forEach { e -> e.localPath?.let { File(it).delete() } }
        db.podcasts().delete(p)
    }

    suspend fun deleteDownload(e: Episode) = withContext(Dispatchers.IO) {
        DownloadWorker.cancel(context, e.id)
        e.localPath?.let { File(it).delete() }
        db.episodes().clearDownload(e.id)
    }

    // ---------- Stockage et chiffrement ----------

    /** Espace privé de l'appli : invisible en USB et pour les gestionnaires de fichiers. */
    fun downloadDir(): File = File(context.filesDir, "episodes").apply { mkdirs() }

    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var encryptDownloads: Boolean
        get() = prefs.getBoolean("encryptDownloads", true)
        set(value) = prefs.edit().putBoolean("encryptDownloads", value).apply()

    /** Fichier tout juste téléchargé => chiffré si le réglage est actif. */
    fun storeDownloaded(file: File): File =
        if (encryptDownloads) File(file.path + Vault.ENCRYPTED_EXT).also { Vault.encryptFile(file, it) } else file

    /**
     * Remet les fichiers en ordre : déplace ceux des anciennes versions (stockage externe) dans
     * l'espace privé, les chiffre ou déchiffre selon le réglage, et chiffre les anciens mots de passe.
     * Sans risque à relancer : ne touche qu'à ce qui n'est pas déjà dans l'état voulu.
     */
    suspend fun reconcileStorage() = withContext(Dispatchers.IO) { storageLock.withLock {
        YoutubeAuth.migrate(context)
        db.podcasts().all().filter { it.password != null && !Vault.isSealed(it.password) }.forEach {
            db.podcasts().update(it.copy(password = Vault.seal(it.password)))
        }
        val dir = downloadDir()
        val encrypt = encryptDownloads
        for (e in db.episodes().downloaded()) {
            runCatching {
                var f = File(e.localPath!!)
                if (!f.exists()) { db.episodes().clearDownload(e.id); return@runCatching }
                if (f.parentFile != dir) {
                    val moved = File(dir, f.name)
                    if (!f.renameTo(moved)) { f.copyTo(moved, overwrite = true); f.delete() }
                    f = moved
                }
                f = when {
                    encrypt && !Vault.isEncrypted(f) -> File(f.path + Vault.ENCRYPTED_EXT).also { Vault.encryptFile(f, it) }
                    !encrypt && Vault.isEncrypted(f) -> File(f.path.removeSuffix(Vault.ENCRYPTED_EXT)).also { Vault.decryptFile(f, it) }
                    else -> f
                }
                if (f.path != e.localPath) db.episodes().setDownloaded(e.id, f.path)
            }.onFailure { Log.w("PodHub", "Migration du fichier de l'épisode ${e.id} impossible", it) }
        }
        // Ancien dossier externe vidé => supprimé.
        context.getExternalFilesDir(null)?.let { File(it, "episodes") }?.takeIf { it.list().isNullOrEmpty() }?.delete()
    } }

    private val storageLock = Mutex()
}
