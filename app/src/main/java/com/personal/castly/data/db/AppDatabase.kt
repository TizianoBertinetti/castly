package com.personal.castly.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

// El esquema se exporta a app/schemas: cada versión nueva va con su Migration (C-4)
@Database(entities = [FavoriteEntity::class], version = 2, exportSchema = true)
abstract class AppDatabase : RoomDatabase() {

    abstract fun favoriteDao(): FavoriteDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "castly_database"
                )
                // Solo la 1 (de antes de exportar el esquema) se puede borrar; de la 2 en adelante, sin
                // Migration la app falla en vez de perder los favoritos en silencio
                .fallbackToDestructiveMigrationFrom(1)
                .fallbackToDestructiveMigrationOnDowngrade()
                .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
