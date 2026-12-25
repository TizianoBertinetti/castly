package com.personal.castly.data.repository

import android.content.Context
import com.personal.castly.data.db.AppDatabase
import com.personal.castly.data.db.FavoriteCategory
import com.personal.castly.data.db.FavoriteDao
import com.personal.castly.data.db.FavoriteEntity
import kotlinx.coroutines.flow.Flow
import java.util.UUID

class FavoritesRepository internal constructor(private val dao: FavoriteDao) {

    constructor(context: Context) : this(AppDatabase.getInstance(context).favoriteDao())

    fun observeAll(): Flow<List<FavoriteEntity>> = dao.observeAll()

    suspend fun getAll(): List<FavoriteEntity> = dao.getAll()

    fun observeByCategory(category: FavoriteCategory): Flow<List<FavoriteEntity>> =
        dao.observeByCategory(category)

    suspend fun addFavorite(title: String, url: String, category: FavoriteCategory) {
        val normalized = normalizeUrl(url)
        val matches = dao.getAll().filter { normalizeUrl(it.url) == normalized }
        val keepId = matches.firstOrNull()?.id ?: UUID.randomUUID().toString()
        matches.drop(1).forEach { dao.deleteById(it.id) }
        dao.insert(FavoriteEntity(id = keepId, title = title.trim(), url = normalized, category = category))
    }

    suspend fun updateFavorite(existing: FavoriteEntity, title: String, url: String, category: FavoriteCategory) {
        val normalized = normalizeUrl(url)
        dao.getAll()
            .filter { it.id != existing.id && normalizeUrl(it.url) == normalized }
            .forEach { dao.deleteById(it.id) }
        dao.insert(existing.copy(title = title.trim(), url = normalized, category = category))
    }

    suspend fun deleteFavorite(id: String) {
        dao.deleteById(id)
    }

    suspend fun deleteFavoriteByUrl(url: String) {
        val target = normalizeUrl(url)
        val matches = dao.getAll().filter { normalizeUrl(it.url) == target }
        if (matches.isEmpty()) dao.deleteByUrl(target)
        else matches.forEach { dao.deleteById(it.id) }
    }

    companion object {
        /** Normaliza espacios, esquema/host en minúsculas y barras finales para evitar duplicados. */
        internal fun normalizeUrl(url: String): String {
            val trimmed = url.trim()
            val withScheme = if (
                trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) trimmed else "https://$trimmed"
            val schemeEnd = withScheme.indexOf("://")
            val normalized = if (schemeEnd > 0) {
                val scheme = withScheme.substring(0, schemeEnd).lowercase()
                val rest = withScheme.substring(schemeEnd + 3)
                val authEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
                if (authEnd < 0) "$scheme://${rest.lowercase()}"
                else "$scheme://${rest.substring(0, authEnd).lowercase()}${rest.substring(authEnd)}"
            } else {
                withScheme
            }
            return normalized.trimEnd('/')
        }
    }
}
