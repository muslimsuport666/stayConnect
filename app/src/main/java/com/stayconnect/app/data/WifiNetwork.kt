package com.stayconnect.app.data

import com.stayconnect.app.R
import com.stayconnect.app.str

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import java.util.UUID

enum class WifiSecurity(private val fixed: String?, private val labelRes: Int = 0) {
    WPA("WPA/WPA2/WPA3"),
    WEP("WEP"),
    OPEN(null, R.string.s_4cc94d46);
    val label: String get() = fixed ?: str(labelRes)
}

enum class RecordSource(private val labelRes: Int) {
    MANUAL(R.string.s_92a24791),
    QR(R.string.s_b51499a8),
    PHOTO(R.string.s_8096b9f0),
    CSV(R.string.csv_source),;
    val label: String get() = str(labelRes)
}

enum class LocationSource(private val labelRes: Int) {
    EXIF(R.string.s_01a2a7d0),
    WIGLE(R.string.s_8a994b26),
    MANUAL(R.string.s_92a24791),;
    val label: String get() = str(labelRes)
}

@Entity(
    tableName = "networks",
    indices = [
        Index(value = ["uuid"], unique = true),
        // Поиск своей сети по владельцу и MAC+имени, выборка «своих» и «неразосланных» — без полного скана.
        Index(value = ["owner", "bssid", "ssid"]),
        Index(value = ["owner", "dirty"]),
        Index(value = ["owner", "ssid"]),
    ],
)
data class WifiNetwork(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uuid: String = UUID.randomUUID().toString(),
    /** Ключ подписи владельца (base64url). */
    val owner: String = "",
    val ssid: String,
    val password: String,
    val security: WifiSecurity,
    val hidden: Boolean = false,
    val note: String = "",
    val bssid: String = "",
    val lat: Double? = null,
    val lon: Double? = null,
    val locationSource: LocationSource? = null,
    val source: RecordSource = RecordSource.MANUAL,
    val photoTakenAt: Long? = null,
    val camera: String = "",
    val photoUri: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    /** Ключ шифрования записи (base64url). Тот же ключ заворачивается для каждого получателя. */
    val dataKey: String? = null,
    /** Нужно отправить на сервер. */
    val dirty: Boolean = true,
    /** Удалена локально, ждёт удаления на сервере. */
    val deleted: Boolean = false,
    val remoteSeq: Long = 0,
    val wigleUploadedAt: Long? = null,
) {
    val hasLocation: Boolean get() = lat != null && lon != null
}

@Entity(tableName = "contacts")
data class Contact(
    @PrimaryKey val signKey: String,
    val boxKey: String,
    val name: String,
    val addedAt: Long = System.currentTimeMillis(),
)

enum class JobStatus { PENDING, PROCESSING, DONE, NOT_LABEL, FAILED }

@Entity(tableName = "photo_jobs", indices = [Index(value = ["status"])])
data class PhotoJob(
    @PrimaryKey val uri: String,
    val bucket: String,
    val takenAt: Long?,
    val status: JobStatus = JobStatus.PENDING,
    val found: Int = 0,
    val error: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
)

data class StatusCount(val status: JobStatus, val count: Int, val found: Int)
