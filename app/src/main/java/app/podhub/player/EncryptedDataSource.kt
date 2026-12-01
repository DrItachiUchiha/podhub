package app.podhub.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import app.podhub.crypto.Vault
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

/** Lit un fichier chiffré par [Vault] en le déchiffrant à la volée (avance rapide comprise). */
@OptIn(UnstableApi::class)
class EncryptedFileDataSource : BaseDataSource(/* isNetwork = */ false) {
    private var channel: SeekableByteChannel? = null
    private var uri: Uri? = null
    private var remaining = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val ch = Vault.openSeekable(File(requireNotNull(dataSpec.uri.path)))
        channel = ch
        val size = ch.size()
        if (dataSpec.position > size) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        ch.position(dataSpec.position)
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else size - dataSpec.position
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val ch = channel ?: return C.RESULT_END_OF_INPUT
        val bb = ByteBuffer.wrap(buffer, offset, minOf(length.toLong(), remaining).toInt())
        var n = 0
        while (n == 0) n = ch.read(bb)
        if (n < 0) return C.RESULT_END_OF_INPUT
        remaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        try { channel?.close() } finally {
            channel = null
            if (opened) { opened = false; transferEnded() }
        }
    }
}

/** Aiguille vers [EncryptedFileDataSource] pour les fichiers « .enc », sinon vers la source normale. */
@OptIn(UnstableApi::class)
class PodhubDataSource(private val normal: DataSource) : DataSource {
    private val encrypted = EncryptedFileDataSource()
    private var current: DataSource? = null

    override fun addTransferListener(transferListener: TransferListener) {
        normal.addTransferListener(transferListener)
        encrypted.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val isEnc = dataSpec.uri.scheme.let { it == null || it == "file" } &&
            dataSpec.uri.path?.endsWith(Vault.ENCRYPTED_EXT) == true
        return (if (isEnc) encrypted else normal).also { current = it }.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int) = current!!.read(buffer, offset, length)
    override fun getUri(): Uri? = current?.uri
    override fun getResponseHeaders(): Map<String, List<String>> = current?.responseHeaders ?: emptyMap()
    override fun close() { try { current?.close() } finally { current = null } }

    class Factory(private val normal: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = PodhubDataSource(normal.createDataSource())
    }
}
