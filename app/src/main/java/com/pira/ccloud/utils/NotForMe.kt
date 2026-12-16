package com.pira.ccloud.utils

import android.content.Context
import android.util.Log
import com.pira.ccloud.data.model.Country
import com.pira.ccloud.data.model.Genre
import com.pira.ccloud.data.model.Movie
import com.pira.ccloud.data.model.Series
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/** A title the user marked "Not for me": hidden from the lists, and similar titles are suggested less. */
@Serializable
data class DislikedTitle(
    val id: Int,
    val type: String, // "movie" or "series"
    val title: String,
    val genres: List<Genre>,
    val country: List<Country>,
    val dislikedAt: Long
)

/** The titles marked "Not for me", kept in one JSON file like the watch history. */
object NotForMe {
    private const val TAG = "NotForMe"
    private const val FILE_NAME = "not_for_me.json"
    private const val MAX_ENTRIES = 1000
    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized
    fun load(context: Context): List<DislikedTitle> = try {
        val file = File(context.filesDir, FILE_NAME)
        if (file.exists()) json.decodeFromString<List<DislikedTitle>>(file.readText()) else emptyList()
    } catch (e: Exception) {
        Log.e(TAG, "Error loading the Not for me list", e)
        emptyList()
    }

    /** The ids of the disliked titles of [type]. */
    fun ids(context: Context, type: String): Set<Int> =
        load(context).filter { it.type == type }.map { it.id }.toSet()

    @Synchronized
    fun add(context: Context, title: DislikedTitle) {
        val rest = load(context).filterNot { it.id == title.id && it.type == title.type }
        save(context, (listOf(title) + rest).take(MAX_ENTRIES))
    }

    @Synchronized
    fun clear(context: Context) {
        try {
            File(context.filesDir, FILE_NAME).delete()
        } catch (e: Exception) {
            Log.e(TAG, "Error clearing the Not for me list", e)
        }
    }

    private fun save(context: Context, list: List<DislikedTitle>) {
        try {
            File(context.filesDir, FILE_NAME).writeText(json.encodeToString(list))
        } catch (e: Exception) {
            Log.e(TAG, "Error saving the Not for me list", e)
        }
    }
}

fun Movie.toDisliked(now: Long = System.currentTimeMillis()) =
    DislikedTitle(id, "movie", title, genres, country, now)

fun Series.toDisliked(now: Long = System.currentTimeMillis()) =
    DislikedTitle(id, "series", title, genres, country, now)
