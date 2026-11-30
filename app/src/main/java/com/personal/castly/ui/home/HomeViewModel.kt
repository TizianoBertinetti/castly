package com.personal.castly.ui.home

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.personal.castly.data.db.FavoriteCategory
import com.personal.castly.data.db.FavoriteEntity
import com.personal.castly.data.repository.FavoritesRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class HomeViewModel(app: Application) : AndroidViewModel(app) {

    private val repository = FavoritesRepository(app)

    private val _selectedCategory = MutableStateFlow<FavoriteCategory?>(null)
    val selectedCategory: StateFlow<FavoriteCategory?> = _selectedCategory.asStateFlow()

    /** Lista filtrada reactiva — se actualiza cuando cambia la DB o el filtro */
    val favorites: StateFlow<List<FavoriteEntity>> = combine(
        repository.observeAll(),
        _selectedCategory
    ) { all, category ->
        if (category == null) all else all.filter { it.category == category }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    /** null mientras carga la DB: evita mostrar un instante "no tenés favoritos" al abrir la app. */
    val hasAnyFavorite: StateFlow<Boolean?> = repository.observeAll()
        .map { it.isNotEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun selectCategory(category: FavoriteCategory?) {
        _selectedCategory.value = category
    }

    fun addFavorite(title: String, url: String, category: FavoriteCategory) {
        viewModelScope.launch {
            repository.addFavorite(title, url, category)
        }
    }

    fun updateFavorite(existing: FavoriteEntity, title: String, url: String, category: FavoriteCategory) {
        viewModelScope.launch {
            repository.updateFavorite(existing, title, url, category)
        }
    }

    fun deleteFavorite(id: String) {
        viewModelScope.launch {
            repository.deleteFavorite(id)
        }
    }
}
