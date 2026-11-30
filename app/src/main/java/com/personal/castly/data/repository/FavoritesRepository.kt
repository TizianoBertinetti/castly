package com.personal.castly.data.repository

import android.content.Context
import com.personal.castly.data.db.AppDatabase
import com.personal.castly.data.db.FavoriteCategory
import com.personal.castly.data.db.FavoriteDao
import com.personal.castly.data.db.FavoriteEntity
import kotlinx.coroutines.flow.Flow

class FavoritesRepository(context: Context) {

    private val dao: FavoriteDao = AppDatabase.getInstance(context).favoriteDao()

    fun observeAll(): Flow<List<FavoriteEntity>> = dao.observeAll()

    fun observeByCategory(category: FavoriteCategory): Flow<List<FavoriteEntity>> =
        dao.observeByCategory(category)

    suspend fun addFavorite(title: String, url: String, category: FavoriteCategory) {
        val normalized = url.trim().let {
            if (it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)) it
            else "https://$it"
        }
        val id = normalized.hashCode().toString()
        dao.insert(FavoriteEntity(id = id, title = title.trim(), url = normalized, category = category))
    }

    suspend fun deleteFavorite(id: String) {
        dao.deleteById(id)
    }

    suspend fun deleteFavoriteByUrl(url: String) {
        dao.deleteByUrl(url)
    }
}
