package desu.inugram.helpers.media

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.FileLoader
import org.telegram.messenger.FileLog
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MediaController
import org.telegram.messenger.R
import org.telegram.messenger.SendMessagesHelper
import org.telegram.messenger.SharedConfig
import org.telegram.messenger.Utilities
import org.telegram.ui.ChatActivity
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.ChatAttachAlert
import org.telegram.ui.Components.ChatAttachAlertPhotoLayout
import java.io.File
import java.io.FileOutputStream
import kotlin.math.ceil

object MediaPickerHelper {
    @JvmStatic
    fun launchPicker(alert: ChatAttachAlert): Boolean {
        if (alert.baseFragment !is ChatActivity) return false
        try {
            val videoPickerIntent = Intent(Intent.ACTION_GET_CONTENT)
            videoPickerIntent.type = "video/*"
            videoPickerIntent.putExtra(MediaStore.EXTRA_SIZE_LIMIT, FileLoader.DEFAULT_MAX_FILE_SIZE)
            videoPickerIntent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)

            val photoPickerIntent = Intent(Intent.ACTION_PICK)
            photoPickerIntent.type = "image/*"
            photoPickerIntent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)

            val chooserIntent = Intent.createChooser(photoPickerIntent, null)
            val extraIntents = ArrayList<Intent>()
            if (Build.VERSION.SDK_INT >= 33) {
                val systemPickerIntent = Intent(MediaStore.ACTION_PICK_IMAGES)
                val limit = MediaStore.getPickImagesMaxLimit()
                val max = alert.maxSelectedPhotos
                if (max < 0 || max > 1) {
                    systemPickerIntent.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, if (max in 2..limit) max else limit)
                }
                extraIntents.add(systemPickerIntent)
            }
            extraIntents.add(videoPickerIntent)
            chooserIntent.putExtra(Intent.EXTRA_INITIAL_INTENTS, extraIntents.toTypedArray())
            alert.baseFragment.startActivityForResult(chooserIntent, 1)
        } catch (e: Exception) {
            FileLog.e(e)
            return false
        }
        alert.dismiss(true)
        return true
    }

    @JvmStatic
    fun handlePickerResult(fragment: ChatActivity, data: Intent?): Boolean {
        if (data == null) return false
        val uris = ArrayList<Uri>()
        val clipData = data.clipData
        if (clipData != null) {
            for (i in 0 until clipData.itemCount) {
                clipData.getItemAt(i).uri?.let { uris.add(it) }
            }
        }
        if (uris.isEmpty()) {
            data.data?.let { uris.add(it) }
        }
        if (uris.isEmpty()) return false
        Utilities.globalQueue.postRunnable {
            val entries = ArrayList<MediaController.PhotoEntry>()
            val docUris = ArrayList<Uri>()
            for (uri in uris) {
                try {
                    val entry = buildEntry(uri)
                    if (entry != null) {
                        entries.add(entry)
                    } else {
                        docUris.add(uri)
                    }
                } catch (e: Exception) {
                    FileLog.e(e)
                    docUris.add(uri)
                }
            }
            AndroidUtilities.runOnUIThread {
                if (fragment.parentActivity == null) return@runOnUIThread
                if (entries.isNotEmpty()) {
                    presentEntries(fragment, entries)
                }
                if (docUris.isNotEmpty()) {
                    fragment.inu_sendPickedDocuments(docUris)
                }
                if (entries.isEmpty() && docUris.isEmpty()) {
                    BulletinFactory.of(fragment)
                        .createErrorBulletin(LocaleController.getString(R.string.UnsupportedAttachment))
                        .show()
                }
            }
        }
        return true
    }

    private fun buildEntry(uri: Uri): MediaController.PhotoEntry? {
        val resolver = ApplicationLoader.applicationContext.contentResolver
        val mime = (resolver.getType(uri) ?: "").lowercase()
        val fileName = MediaController.getFileName(uri) ?: ""
        val fileExt = fileName.substringAfterLast('.', "").lowercase()
        val isVideoExt = fileExt in setOf("mp4", "mkv", "mov", "webm", "3gp", "m4v", "avi")
        val isImageExt = fileExt in setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "bmp")
        val isVideo = mime.startsWith("video/") || (mime.isEmpty() || mime == "application/octet-stream") && isVideoExt
        val isImage = mime.startsWith("image/") || (mime.isEmpty() || mime == "application/octet-stream") && isImageExt
        if (!isVideo && !isImage) {
            return null
        }
        val ext = when {
            isVideo -> fileExt.ifEmpty { "mp4" }
            mime == "image/png" || fileExt == "png" -> "png"
            mime == "image/webp" || fileExt == "webp" -> "webp"
            mime == "image/gif" || fileExt == "gif" -> "gif"
            else -> fileExt.ifEmpty { "jpg" }
        }
        val path = MediaController.copyFileToCache(uri, ext, if (isVideo) FileLoader.DEFAULT_MAX_FILE_SIZE else -1L)
            ?: return null
        if (isVideo) {
            val videoEntry = buildVideoEntry(path)
            if (videoEntry == null) {
                File(path).delete()
            }
            return videoEntry
        }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) {
            File(path).delete()
            return null
        }
        return buildPhotoEntry(path)
    }

    private fun buildPhotoEntry(path: String): MediaController.PhotoEntry {
        val orientation = AndroidUtilities.getImageOrientation(path)
        var width = 0
        var height = 0
        try {
            val options = BitmapFactory.Options()
            options.inJustDecodeBounds = true
            BitmapFactory.decodeFile(path, options)
            width = options.outWidth
            height = options.outHeight
        } catch (_: Exception) {
        }
        val entry = MediaController.PhotoEntry(
            0, ChatAttachAlertPhotoLayout.lastImageId--, 0L, path,
            orientation.first, false, width, height, 0L,
        ).setOrientation(orientation)
        entry.canDeleteAfter = true
        return entry
    }

    private fun buildVideoEntry(path: String): MediaController.PhotoEntry? {
        var duration = 0
        var retrieverBitmap: Bitmap? = null
        var retriever: MediaMetadataRetriever? = null
        try {
            retriever = MediaMetadataRetriever()
            retriever.setDataSource(path)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.let {
                duration = ceil(it.toLong() / 1000.0).toInt()
            }
            retrieverBitmap = SendMessagesHelper.createVideoThumbnail(path, MediaStore.Video.Thumbnails.MINI_KIND)
                ?: retriever.getFrameAtTime()
        } catch (e: Exception) {
            FileLog.e(e)
        } finally {
            try {
                retriever?.release()
            } catch (e: Exception) {
                FileLog.e(e)
            }
        }
        val bitmap = retrieverBitmap ?: return null
        val fileName = Integer.MIN_VALUE.toString() + "_" + SharedConfig.getLastLocalId() + ".jpg"
        val cacheFile = File(FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE), fileName)
        try {
            FileOutputStream(cacheFile).use { stream ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 55, stream)
            }
        } catch (e: Throwable) {
            FileLog.e(e)
        }
        SharedConfig.saveConfig()
        val entry = MediaController.PhotoEntry(
            0, ChatAttachAlertPhotoLayout.lastImageId--, 0L, path,
            0, true, bitmap.width, bitmap.height, 0L,
        )
        entry.duration = duration
        entry.thumbPath = cacheFile.absolutePath
        entry.canDeleteAfter = true
        return entry
    }

    private fun presentEntries(fragment: ChatActivity, entries: List<MediaController.PhotoEntry>) {
        if (fragment.parentActivity == null) return
        if (entries.isEmpty()) {
            BulletinFactory.of(fragment)
                .createErrorBulletin(LocaleController.getString(R.string.UnsupportedAttachment))
                .show()
            return
        }
        fragment.createChatAttachView()
        val alert = fragment.chatAttachAlert ?: return
        val layout = alert.photoLayout
        var trimmed = entries
        if (alert.maxSelectedPhotos in 0 until entries.size) {
            trimmed = entries.subList(0, alert.maxSelectedPhotos)
        }
        if (trimmed.isEmpty()) return
        ChatAttachAlertPhotoLayout.mediaFromExternalCamera = true
        ChatAttachAlertPhotoLayout.inu_openIndex = ChatAttachAlertPhotoLayout.cameraPhotos.size
        for (i in 0 until trimmed.size - 1) {
            val entry = trimmed[i]
            ChatAttachAlertPhotoLayout.cameraPhotos.add(entry)
            ChatAttachAlertPhotoLayout.selectedPhotos[entry.imageId] = entry
            ChatAttachAlertPhotoLayout.selectedPhotosOrder.add(entry.imageId)
        }
        layout.openPhotoViewer(trimmed[trimmed.size - 1], false, true)
    }
}
