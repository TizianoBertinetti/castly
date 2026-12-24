package com.personal.castly

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.personal.castly.cast.CastSessionState
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.StreamChoice
import com.personal.castly.data.backup.Backup
import com.personal.castly.data.db.FavoriteCategory
import com.personal.castly.data.history.CastHistory
import com.personal.castly.data.history.SeriesChoices
import com.personal.castly.data.iptv.IptvStore
import com.personal.castly.data.repository.FavoritesRepository
import com.personal.castly.ui.quick.CastWidget
import com.personal.castly.ui.quick.QuickState
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BackupAndWidgetInstrumentedTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext

    @Test
    fun laCopiaDevuelveLoQueSeBorro() = runBlocking {
        val favorites = FavoritesRepository(context)
        val site = "https://copia.ejemplo.com/inicio"
        val video = VideoUrl("https://copia.ejemplo.com/v.m3u8", StreamType.HLS, title = "Serie Copia 1x02", pageUrl = "$site/2")
        val channel = "https://copia.ejemplo.com/canal.m3u8"
        val choice = StreamChoice(audioKey = "es", subtitles = true)
        favorites.addFavorite("Copia", site, FavoriteCategory.SERIES)
        CastHistory.record(video, video.title!!, "Tele", resetProgress = false)
        SeriesChoices.remember(video, "http://tv/", choice)
        IptvStore.importFromText("Lista copia", "#EXTM3U\n#EXTINF:-1,Canal\n$channel\n")
        if (channel !in IptvStore.favoriteUrls.value) IptvStore.toggleFavorite(channel)
        val file = ByteArrayOutputStream().also { Backup.save(context, it) }.toByteArray()

        favorites.deleteFavoriteByUrl(site)
        CastHistory.clear()
        SeriesChoices.clear()
        IptvStore.playlists.value.filter { it.name == "Lista copia" }.forEach { IptvStore.deletePlaylist(it.id) }
        IptvStore.toggleFavorite(channel)

        val restored = Backup.restore(context, ByteArrayInputStream(file))
        assertEquals(1, restored.sites)
        assertTrue("$restored", restored.videos >= 1 && restored.playlists == 1 && restored.channels == 1)
        assertTrue(CastHistory.entries.value.any { it.streamUrl == video.url })
        assertEquals("es", SeriesChoices.choiceFor(video, null, null)?.audioKey)
        assertEquals(channel, IptvStore.playlists.value.single { it.name == "Lista copia" }.channels.single().url)
        assertEquals("repetirla no duplica nada", "no había nada nuevo", Backup.restore(context, ByteArrayInputStream(file)).toString())

        favorites.deleteFavoriteByUrl(site)
        CastHistory.clear()
        SeriesChoices.clear()
        IptvStore.playlists.value.filter { it.name == "Lista copia" }.forEach { IptvStore.deletePlaylist(it.id) }
        IptvStore.toggleFavorite(channel)
        Unit
    }

    @Test
    fun elWidgetMuestraLoQueCorresponde() {
        val playing = CastSessionState(isCasting = true, deviceName = "Tele del living", videoTitle = "Una serie de título bastante largo 1x03", isPlaying = true, canSeek = true)
        for ((name, night) in listOf("claro" to Configuration.UI_MODE_NIGHT_NO, "oscuro" to Configuration.UI_MODE_NIGHT_YES)) {
            val themed = context.createConfigurationContext(Configuration(context.resources.configuration).apply { uiMode = night })
            val view = draw(themed, QuickState.of(playing), "widget_$name")
            assertEquals("En Tele del living", view.findViewById<TextView>(R.id.widget_detail).text.toString())
            assertEquals(View.VISIBLE, view.findViewById<View>(R.id.widget_forward).visibility)
        }
        val live = draw(context, QuickState.of(playing.copy(canSeek = false, isPlaying = false)), "widget_vivo")
        assertEquals(View.GONE, live.findViewById<View>(R.id.widget_forward).visibility)
        assertEquals("En pausa · Tele del living", live.findViewById<TextView>(R.id.widget_detail).text.toString())
        val idle = draw(context, QuickState.of(CastSessionState()), "widget_vacio")
        assertEquals(View.GONE, idle.findViewById<View>(R.id.widget_stop).visibility)
    }

    private fun draw(themed: Context, state: QuickState, name: String): View {
        lateinit var view: View
        instrumentation.runOnMainSync {
            val density = themed.resources.displayMetrics.density
            val width = (320 * density).toInt()
            val height = (72 * density).toInt()
            view = CastWidget.build(themed, state).apply(themed, FrameLayout(themed))
            view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, width, height)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            File(context.externalCacheDir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        return view
    }
}
