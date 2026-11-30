package com.personal.castly

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.personal.castly.core.adblocker.AdBlockEngine
import com.personal.castly.core.adblocker.BlocklistParser
import com.personal.castly.data.db.AppDatabase
import com.personal.castly.data.db.FavoriteCategory
import com.personal.castly.data.repository.FavoritesRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Humo instrumentado base (sin depender de hardware ni red externa) para verificar el paquete, el DAO/repositorio Room sobre SQLite real y el bloqueador contra los assets reales.
 */
@RunWith(AndroidJUnit4::class)
class AppSmokeInstrumentedTest {

    @Test
    fun packageNameEsElDeLaApp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("com.personal.castly.publica.debug", context.packageName)
    }

    @Test
    fun roomFavoriteDaoYRepositorioNormalizanYDesduplican() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = db.favoriteDao()
            val repo = FavoritesRepository(dao)

            repo.addFavorite("Sitio Uno", "HTTPS://Ejemplo.COM/Peliculas/", FavoriteCategory.PELICULAS)
            repo.addFavorite("Sitio Dos", "https://ejemplo.com/Peliculas", FavoriteCategory.SERIES)

            val stored = dao.getAll()
            assertEquals(1, stored.size)
            assertEquals("Sitio Dos", stored.first().title)
            assertEquals("https://ejemplo.com/Peliculas", stored.first().url)

            repo.deleteFavoriteByUrl("HTTPs://EJEMPLO.COM/Peliculas/")
            assertTrue(dao.getAll().isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun adBlockCargaListasIncluidasEnAssets() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val parsed = HashSet<String>()
        BlocklistParser.parseFromAssets(context, "blocklists/ad_networks.txt", parsed)
        BlocklistParser.parseFromAssets(context, "blocklists/custom_blocklist.txt", parsed)

        assertTrue("Se esperaban dominios en las listas incluidas", parsed.isNotEmpty())
        val compact = AdBlockEngine.SortedDomainSet.from(parsed)
        assertEquals(parsed.size, compact.size)

        val sample = parsed.first()
        assertTrue(AdBlockEngine.isBlocked("sub.$sample", compact, emptySet()))
        assertFalse(AdBlockEngine.isBlocked("sub.$sample", compact, setOf(sample)))
    }
}
