package inc.`fun`.joyride.skydive

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import inc.`fun`.joyride.TaskMemoryStore

/**
 * Watches MediaStore for newly captured photos, selfies, screenshots, and videos during an
 * active session so multi-step commands ("take my selfie, then open it in CapCut") know the
 * exact filename, folder, URI, and timestamp.
 */
internal class RecentMediaTracker(
    private val context: Context,
    private val memory: TaskMemoryStore,
    private val onNewMedia: (String) -> Unit
) : AutoCloseable {

    private val handler = Handler(Looper.getMainLooper())
    private var lastSeenId = -1L

    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            super.onChange(selfChange, uri)
            refreshLatest(notifyIfNew = true)
        }
    }

    fun start() {
        if (!hasPermission()) return
        refreshLatest(notifyIfNew = false)
        runCatching {
            context.contentResolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                true,
                observer
            )
            context.contentResolver.registerContentObserver(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                true,
                observer
            )
        }
    }

    fun hasPermission(): Boolean {
        return context.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
    }

    fun refreshLatest(notifyIfNew: Boolean) {
        if (!hasPermission()) return
        runCatching {
            val cols = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.DATE_ADDED
            )
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                cols,
                null,
                null,
                "${MediaStore.MediaColumns.DATE_ADDED} DESC"
            )?.use { c ->
                if (c.moveToFirst()) {
                    val id = c.getLong(c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
                    val name = c.getString(c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)).orEmpty()
                    val rel = c.getString(c.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)).orEmpty()
                    val addedSec = c.getLong(c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED))
                    val tsMs = if (addedSec > 0) addedSec * 1000L else System.currentTimeMillis()
                    val itemUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id).toString()
                    val source = if (rel.contains("Screenshot", ignoreCase = true) ||
                        name.contains("Screenshot", ignoreCase = true)
                    ) "screenshot" else "camera_or_gallery"
                    if (id != lastSeenId && notifyIfNew) {
                        lastSeenId = id
                        memory.recordMedia(itemUri, name, rel, tsMs, source)
                        memory.recordStep("Captured photo $name")
                        onNewMedia(name)
                    } else if (lastSeenId < 0L) {
                        lastSeenId = id
                    }
                }
            }
        }
    }

    override fun close() {
        runCatching { context.contentResolver.unregisterContentObserver(observer) }
    }
}
