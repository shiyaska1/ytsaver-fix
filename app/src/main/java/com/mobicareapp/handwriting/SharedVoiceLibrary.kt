package com.mobicareapp.handwriting

import android.content.Context
import android.os.Environment
import com.mobicareapp.YtSaverApp
import com.mobicareapp.data.MediaCategory
import com.mobicareapp.data.MediaType
import com.mobicareapp.data.SavedMedia
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A voice note shared from another app (WhatsApp…) is kept in the Library as a normal audio item, so it
 * can be picked again later, for example to transcribe it with another engine when the first text is wrong.
 */
object SharedVoiceLibrary {

    /** Returns the Library copy of [source], or null when it couldn't be saved. Sharing the same voice again reuses the copy already there. */
    suspend fun save(context: Context, source: File, originalName: String): File? = withContext(Dispatchers.IO) {
        runCatching {
            val app = context.applicationContext as YtSaverApp
            val dao = app.database.savedMediaDao()
            val key = "shared-voice:$originalName:${source.length()}"
            dao.findBySourceUrlAndType(key, MediaType.AUDIO)?.let { existing ->
                val file = File(existing.filePath)
                if (file.exists() && file.length() > 0) return@runCatching file
            }

            val caption = originalName.substringBeforeLast('.').trim().takeIf { it.isNotEmpty() && it != "shared" }
                ?: "Voice note " + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val extension = source.extension.ifEmpty { "ogg" }
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir
            dir.mkdirs()
            val base = caption.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(60)
            var target = File(dir, "$base.$extension")
            var counter = 1
            while (target.exists()) {
                target = File(dir, "$base ($counter).$extension")
                counter++
            }
            source.copyTo(target)
            if (target.length() <= 0L) {
                target.delete()
                return@runCatching null
            }

            val categoryDao = app.database.mediaCategoryDao()
            val categoryId = categoryDao.findByName("Audio")?.id ?: categoryDao.insert(MediaCategory(name = "Audio"))
            dao.insert(
                SavedMedia(
                    caption = caption,
                    // Not "recording": that tag hides an item in the Library.
                    sourceUrl = key,
                    type = MediaType.AUDIO,
                    filePath = target.absolutePath,
                    fileName = target.name,
                    thumbnailUrl = null,
                    sizeBytes = target.length(),
                    durationSeconds = 0,
                    createdAt = System.currentTimeMillis(),
                    categoryId = categoryId
                )
            )
            target
        }.getOrNull()
    }
}
