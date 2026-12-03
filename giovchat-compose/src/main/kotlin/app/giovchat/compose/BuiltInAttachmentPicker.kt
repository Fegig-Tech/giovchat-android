package app.giovchat.compose

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import app.giovchat.core.GiovPickedFile
import app.giovchat.core.MAX_ATTACHED_FILES
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Where the built-in picker sends the visitor for the types the policy allows. */
internal sealed interface GiovPickSource {
    /** The system Photo Picker (no permission needed), for [mimeType] when exactly one image type is allowed. */
    class Photos(val mimeType: String?) : GiovPickSource

    /** The system document picker (`ACTION_OPEN_DOCUMENT`, no permission needed): files, and photos too. */
    data object Documents : GiovPickSource
}

/** Only images allowed: the Photo Picker. Anything else: the document picker, which also browses photos. */
internal fun pickSourceFor(allowedTypes: List<String>): GiovPickSource {
    val images = allowedTypes.isNotEmpty() && allowedTypes.all { it.startsWith("image/") }
    return if (images) GiovPickSource.Photos(allowedTypes.singleOrNull()) else GiovPickSource.Documents
}

/**
 * The picker [GiovChat] uses when you pass none: the system Photo Picker when only images are allowed, otherwise
 * the system document picker. Neither asks for a storage or media permission. The chat checks what was picked
 * (type, size, count) and shows the usual message for anything it refuses, and an upload shows its progress.
 *
 * Returns null when the host has no activity-result registry (a context that is not a `ComponentActivity`), in
 * which case the attach button stays hidden; pass your own [GiovAttachmentPicker] there.
 */
@Composable
public fun rememberGiovAttachmentPicker(): GiovAttachmentPicker? {
    if (LocalActivityResultRegistryOwner.current == null) return null
    val context = LocalContext.current
    val pending = remember { PendingPick() }
    val documents = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { pending.finish(it) }
    val photo = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { pending.finish(listOfNotNull(it)) }
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_ATTACHED_FILES)) { pending.finish(it) }
    return remember(context, documents, photo, photos) {
        val picker: GiovAttachmentPicker = { request ->
            val result = CompletableDeferred<List<Uri>>()
            pending.result = result
            when (val source = pickSourceFor(request.allowedTypes)) {
                is GiovPickSource.Documents -> documents.launch(request.allowedTypes.toTypedArray())
                is GiovPickSource.Photos -> {
                    val media = PickVisualMediaRequest(
                        source.mimeType?.let { ActivityResultContracts.PickVisualMedia.SingleMimeType(it) }
                            ?: ActivityResultContracts.PickVisualMedia.ImageOnly,
                    )
                    if (request.maxFiles <= 1) photo.launch(media) else photos.launch(media)
                }
            }
            // Not cut to the room left: the chat says "up to N files" when a pick holds too many.
            val uris = result.await()
            withContext(Dispatchers.IO) { uris.map { describeUri(context, it) } }
        }
        picker
    }
}

private class PendingPick {
    var result: CompletableDeferred<List<Uri>>? = null

    /** The visitor chose [uris] (empty when they cancelled). */
    fun finish(uris: List<Uri>) {
        result?.complete(uris)
    }
}

/** Reads the name, type, size and (for images) shape of [uri]; the bytes are read later, when the upload starts. */
internal fun describeUri(context: Context, uri: Uri): GiovPickedFile {
    val resolver = context.contentResolver
    var name = "file"
    var size = -1L
    resolver.query(uri, null, null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = cursor.getString(it) ?: name }
            cursor.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }?.let { size = cursor.getLong(it) }
        }
    }
    // A file the provider cannot describe is not dropped: an empty type is refused by the policy check with the
    // usual "this file type is not allowed" sentence naming the file, so the visitor sees what happened.
    val mime = resolver.getType(uri).orEmpty()
    if (size < 0) size = countBytes(resolver, uri)
    var width: Int? = null
    var height: Int? = null
    var thumbnail: String? = null
    if (mime.startsWith("image/")) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth > 0 && bounds.outHeight > 0) {
            width = bounds.outWidth
            height = bounds.outHeight
            thumbnail = thumbnailOf(context, uri, bounds.outWidth, bounds.outHeight)
        }
    }
    return GiovPickedFile(
        name = name,
        mimeType = mime,
        size = size,
        width = width,
        height = height,
        thumbnail = thumbnail,
        open = { resolver.openInputStream(uri) ?: error("The file is no longer available.") },
    )
}

/** The length of [uri] by reading it, for providers that report no size; 0 when it cannot be read. */
private fun countBytes(resolver: android.content.ContentResolver, uri: Uri): Long = try {
    resolver.openInputStream(uri)?.use { input ->
        val buffer = ByteArray(8192)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
        }
        total
    } ?: 0L
} catch (_: java.io.IOException) {
    0L
}

/** A ~32 px placeholder other viewers see while the image loads (see [GiovImagePlaceholder]). */
private fun thumbnailOf(context: Context, uri: Uri, width: Int, height: Int): String? {
    var sample = 1
    while (width / (sample * 2) >= 64 && height / (sample * 2) >= 64) sample *= 2
    val small = context.contentResolver.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
    } ?: return null
    return GiovImagePlaceholder.create(small).also { small.recycle() }
}
