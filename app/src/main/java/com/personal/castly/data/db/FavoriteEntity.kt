package com.personal.castly.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "favorites")
data class FavoriteEntity(
    @PrimaryKey val id: String,         // slug único, ej: "mi-sitio"
    val title: String,
    val url: String,
    val category: FavoriteCategory,
    val iconUrl: String? = null,
    val isPreloaded: Boolean = false,   // legado: sitios que venían precargados en versiones viejas
    val sortOrder: Int = 0
)

enum class FavoriteCategory(val displayName: String) {
    PELICULAS("Películas"),
    SERIES("Series"),
    DEPORTES("Deportes"),
    TV_VIVO("TV en vivo"),
    OTROS("Otros")
}
