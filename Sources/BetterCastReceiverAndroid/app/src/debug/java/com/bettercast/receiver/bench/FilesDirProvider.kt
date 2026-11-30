package com.bettercast.receiver.bench

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import com.bettercast.receiver.video.FrameDump

/**
 * Debug-build-only bootstrap for [FrameDump].
 *
 * `VideoDecoder` has no Context and its constructor is deliberately left alone, so the
 * capture directory has to be handed over from somewhere that does. A ContentProvider is
 * created by the framework before any activity or decoder exists, which makes it the
 * least intrusive place: the debug manifest declares it, the release app does not, and
 * no production code changes. [DecodeBenchActivity] also sets the same field itself.
 */
class FilesDirProvider : ContentProvider() {

    override fun onCreate(): Boolean {
        context?.let { FrameDump.dir = it.filesDir }
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
