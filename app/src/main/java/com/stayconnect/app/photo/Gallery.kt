package com.stayconnect.app.photo

import com.stayconnect.app.R
import com.stayconnect.app.str

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import com.stayconnect.app.data.PhotoJob

data class Album(val id: String, val name: String, val count: Int, val cover: Uri)

object Gallery {
    private val collection: Uri = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)

    fun albums(context: Context): List<Album> {
        val byBucket = linkedMapOf<String, Triple<String, Int, Uri>>()
        context.contentResolver.query(
            collection,
            arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.BUCKET_ID, MediaStore.Images.Media.BUCKET_DISPLAY_NAME),
            null, null,
            "${MediaStore.Images.Media.DATE_TAKEN} DESC",
        )?.use { c ->
            while (c.moveToNext()) {
                val bucket = c.getString(1) ?: "?"
                val prev = byBucket[bucket]
                byBucket[bucket] = if (prev == null) {
                    Triple(c.getString(2) ?: str(R.string.s_1776822c), 1, ContentUris.withAppendedId(collection, c.getLong(0)))
                } else prev.copy(second = prev.second + 1)
            }
        }
        return byBucket.map { (id, v) -> Album(id, v.first, v.second, v.third) }
    }

    fun jobsFor(context: Context, bucketIds: Set<String>): List<PhotoJob> {
        val jobs = mutableListOf<PhotoJob>()
        context.contentResolver.query(
            collection,
            arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.BUCKET_ID, MediaStore.Images.Media.DATE_TAKEN),
            null, null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                val bucket = c.getString(1) ?: "?"
                if (bucket !in bucketIds) continue
                val uri = ContentUris.withAppendedId(collection, c.getLong(0))
                jobs += PhotoJob(uri = uri.toString(), bucket = bucket, takenAt = c.getLong(2).takeIf { it > 0 })
            }
        }
        return jobs
    }
}
