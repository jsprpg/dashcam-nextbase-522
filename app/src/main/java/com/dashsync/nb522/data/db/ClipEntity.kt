package com.dashsync.nb522.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.dashsync.nb522.core.Channel
import com.dashsync.nb522.core.TimedClip
import java.io.File

/**
 * Un clip vidéo de la dashcam, où qu'il se trouve : sur la caméra, en local sur le téléphone, et/ou sur MEGA.
 * La disponibilité se déduit des champs : [localPath] (copie locale), [megaHandle] (copie MEGA).
 */
@Entity(tableName = "clips")
data class ClipEntity(
    @PrimaryKey override val name: String,
    override val startTimeMs: Long,
    override val durationMs: Long? = null,
    override val channel: Channel = Channel.UNKNOWN,
    val isProtected: Boolean = false,
    val sizeBytes: Long = 0,
    /** URL (Wi-Fi) ou URI (carte SD) du fichier source lors du dernier inventaire. */
    val sourceUri: String? = null,
    val onCamera: Boolean = false,
    val localPath: String? = null,
    val megaHandle: String? = null,
    /** Clé de fichier MEGA (32 octets, base64url) nécessaire pour déchiffrer en lecture. */
    val megaKey: String? = null,
    val megaSize: Long? = null,
    val hasGps: Boolean = false,
    val lastError: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
) : TimedClip {
    val localFile: File? get() = localPath?.let(::File)?.takeIf { it.exists() }
    val isLocal: Boolean get() = localFile != null
    val isOnMega: Boolean get() = megaHandle != null
}
