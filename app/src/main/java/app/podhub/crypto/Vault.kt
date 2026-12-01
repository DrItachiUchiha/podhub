package app.podhub.crypto

import android.content.Context
import android.util.Base64
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.StreamingAead
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import com.google.crypto.tink.streamingaead.StreamingAeadConfig
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.channels.SeekableByteChannel

/**
 * Chiffrement local (Tink). Les clés AES-256 sont elles-mêmes chiffrées par une clé maîtresse
 * qui ne quitte jamais le coffre matériel du téléphone (Android Keystore).
 *  - fichiers audio : AES-256-GCM en flux segmenté (lecture à n'importe quelle position) ;
 *  - petits secrets (mots de passe, cookies) : AES-256-GCM.
 * Si l'appli est désinstallée, la clé disparaît et les fichiers deviennent illisibles.
 */
object Vault {
    private const val PREFS = "podhub_keys"
    private const val MASTER_KEY = "android-keystore://podhub_master_key"
    private const val SECRET_PREFIX = "enc:"
    private val AD = "podhub".toByteArray()

    const val ENCRYPTED_EXT = ".enc"

    private lateinit var files: StreamingAead
    private lateinit var secrets: Aead

    fun init(context: Context) {
        AeadConfig.register()
        StreamingAeadConfig.register()
        // Segments de 4 Ko : un saut dans l'épisode ne déchiffre qu'un petit bloc.
        files = keyset(context, "files", "AES256_GCM_HKDF_4KB").getPrimitive(RegistryConfiguration.get(), StreamingAead::class.java)
        secrets = keyset(context, "secrets", "AES256_GCM").getPrimitive(RegistryConfiguration.get(), Aead::class.java)
    }

    private fun keyset(context: Context, name: String, template: String) =
        AndroidKeysetManager.Builder()
            .withSharedPref(context, name, PREFS)
            .withKeyTemplate(KeyTemplates.get(template))
            .withMasterKeyUri(MASTER_KEY)
            .build()
            .keysetHandle

    // ---------- Fichiers ----------

    fun isEncrypted(file: File) = file.name.endsWith(ENCRYPTED_EXT)

    /** Chiffre [src] vers [dst] puis supprime [src]. */
    fun encryptFile(src: File, dst: File) {
        val tmp = File(dst.path + ".part")
        FileInputStream(src).use { input ->
            files.newEncryptingStream(FileOutputStream(tmp), AD).use { out -> input.copyTo(out, 1 shl 16) }
        }
        check(tmp.renameTo(dst)) { "Écriture impossible" }
        src.delete()
    }

    /** Déchiffre [src] vers [dst] puis supprime [src]. */
    fun decryptFile(src: File, dst: File) {
        val tmp = File(dst.path + ".part")
        files.newDecryptingStream(FileInputStream(src), AD).use { input ->
            FileOutputStream(tmp).use { out -> input.copyTo(out, 1 shl 16) }
        }
        check(tmp.renameTo(dst)) { "Écriture impossible" }
        src.delete()
    }

    /**
     * Canal déchiffrant à accès aléatoire : position() et size() sont en octets « en clair ».
     * Tink ne connaît la taille qu'après une première lecture (choix de la clé) : on lit un octet,
     * puis on revient au début.
     */
    fun openSeekable(file: File): SeekableByteChannel {
        val ch = files.newSeekableDecryptingChannel(FileInputStream(file).channel, AD)
        ch.read(java.nio.ByteBuffer.allocate(1))
        ch.position(0)
        return ch
    }

    // ---------- Secrets ----------

    fun seal(plain: String?): String? = plain?.let {
        SECRET_PREFIX + Base64.encodeToString(secrets.encrypt(it.toByteArray(), AD), Base64.NO_WRAP)
    }

    /** Déchiffre ; une valeur d'avant le chiffrement (sans préfixe) est rendue telle quelle. */
    fun open(stored: String?): String? = when {
        stored == null -> null
        !stored.startsWith(SECRET_PREFIX) -> stored
        else -> String(secrets.decrypt(Base64.decode(stored.removePrefix(SECRET_PREFIX), Base64.NO_WRAP), AD))
    }

    fun isSealed(stored: String?) = stored?.startsWith(SECRET_PREFIX) == true

    fun sealBytes(plain: ByteArray): ByteArray = secrets.encrypt(plain, AD)
    fun openBytes(sealed: ByteArray): ByteArray = secrets.decrypt(sealed, AD)
}
