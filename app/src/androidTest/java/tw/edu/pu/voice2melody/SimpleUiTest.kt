package tw.edu.pu.voice2melody

import android.content.ContextWrapper
import android.os.SystemClock
import android.widget.SeekBar
import androidx.test.platform.app.InstrumentationRegistry
import tw.edu.pu.voice2melody.io.Songbook
import java.util.UUID
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tw.edu.pu.voice2melody.audio.*
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

/** 只檢查心聲成曲自己的 View。測試不需要開啟麥克風、播放音訊或讀寫使用者的歌本。 */
@RunWith(AndroidJUnit4::class)
class SimpleUiTest {
    // 一併檢查可捲動區域下方的內容，避免設定只是被移到畫面底部。
    private fun MainActivity.visibleViews(): List<View> {
        val result = mutableListOf<View>()
        fun visit(view: View) {
            if (view.visibility != View.VISIBLE || view.alpha == 0f) return
            result.add(view)
            if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))
        }
        visit(findViewById<View>(android.R.id.content))
        return result
    }

    private fun View.labels() = listOfNotNull(
        (this as? TextView)?.text?.toString()?.trim(),
        contentDescription?.toString()?.trim()
    )

    private fun MainActivity.control(name: String): View {
        val views = visibleViews()
        for (view in views) {
            if (name !in view.labels()) continue
            // 樂器卡片的文字和點擊事件可能分別在子元件及其父容器。
            var target: View? = view
            while (target != null) {
                if (target.isEnabled && target.isClickable) return target
                target = target.parent as? View
            }
        }
        throw AssertionError("找不到可操作的「$name」。目前畫面包含 ${views.flatMap { it.labels() }}")
    }

    private fun MainActivity.open(name: String) {
        assertTrue("「$name」沒有回應點擊", control(name).performClick())
    }

    private fun MainActivity.assertSimple(vararg actions: String) {
        actions.forEach { control(it) }
        val technical = Regex("""BPM|[0-9]+\s*[%％]|預備拍|和弦|匯入錄音|弱起|調性|拍號|大調|小調|[34]/4""")
        for (label in visibleViews().flatMap { it.labels() }) {
            assertFalse("簡易畫面仍顯示「$label」", technical.containsMatchIn(label))
        }
    }

    private fun MainActivity.assertHome() {
        assertEquals(Screen.START, screen)
        assertSimple("開始唱歌", "試聽範例", "我的歌本", "進階設定")
    }

    private fun MainActivity.assertStudio() {
        assertEquals(Screen.MIX, screen)
        assertSimple("播放", "存進歌本", "再唱一次", "進階設定", *styleLabels.values.toTypedArray())
    }

    private fun sample(): Song {
        val input = FloatArray(2 * RATE) { (0.15 * sin(2 * PI * 220 * it / RATE)).toFloat() }
        val note = Note(57, 0.1, 1.9, 1.8, 0.15)
        val analysis = Analysis(listOf(note), Key(0, "major"), 96, 0.9, note.start, note.end)
        val take = Take(input, File("unused.wav"), "audio/wav", "wav", analysis, "試唱作品")
        val settings = Settings.from(analysis)
        val tracks = styleLabels.keys.associateWith { ShortArray(input.size * 2) }
        return Song(take, settings, Harmony.plan(analysis, settings), tracks)
    }

    @Test fun homeKeepsRecordingOptionsInAdvancedSettings() {
        ActivityScenario.launch(MainActivity::class.java).use { scene ->
            scene.onActivity { app ->
                app.assertHome()
                app.open("進階設定")
                app.control("匯入錄音")
                app.control("錄音預備拍")
                app.open("返回")
                app.assertHome()
            }
        }
    }

    @Test fun studioKeepsSongAndStyleAcrossAdvancedSettings() {
        val work = sample()
        ActivityScenario.launch(MainActivity::class.java).use { scene ->
            scene.onActivity { app ->
                app.song = work
                app.title = work.take.title
                app.levels = app.levels.copy(style = "guitar")
                // 進度在小節內，避免只在開頭無和弦時通過簡易介面檢查。
                app.player.seek(work, RATE / 2)
                app.studio()
                app.assertStudio()
                app.open("進階設定")
                app.open("返回")
                app.assertStudio()
                assertSame(work, app.song)
                assertEquals(work.take.title, app.title)
                assertEquals("guitar", app.levels.style)
                assertFalse(app.player.playing)
            }
        }
    }

    @Test fun advancedAuditionDoesNotLeaveTheSimplePlayerMuted() {
        val work = sample()
        ActivityScenario.launch(MainActivity::class.java).use { scene ->
            scene.onActivity { app ->
                app.song = work
                app.title = work.take.title
                app.studio()
                app.open("進階設定")
                app.open("伴奏")
                app.open("循環關")
                val volume = app.visibleViews().filterIsInstance<SeekBar>()
                assertEquals(2,volume.size)
                volume.forEach { it.progress = 0 }
                assertEquals(0,app.levels.band)
                app.open("返回")
                assertEquals(Part.MIX,app.levels.part)
                assertTrue(app.levels.voice > 0 && app.levels.band > 0)
                assertFalse(app.player.loop)
                app.assertStudio()
                app.home()
                app.open("進階設定")
                app.open("返回")
                app.assertHome()
                assertSame(work,app.song)
            }
        }
    }

    private fun ActivityScenario<MainActivity>.waitFor(target: Screen) {
        val by = SystemClock.elapsedRealtime() + 12000
        while(SystemClock.elapsedRealtime() < by){
            var ready=false
            onActivity { ready = it.screen == target }
            if(ready)return
            SystemClock.sleep(60)
        }
        onActivity { assertEquals(target,it.screen) }
    }

    @Test fun oneTapSaveAndBookUseSimpleActions() {
        val env=InstrumentationRegistry.getInstrumentation().targetContext
        val tmp=File(env.cacheDir,"simple-"+UUID.randomUUID()).apply{check(mkdirs())}
        val isolated=object:ContextWrapper(env) {
            override fun getFilesDir()=File(tmp,"files").apply{mkdirs()}
            override fun getCacheDir()=File(tmp,"cache").apply{mkdirs()}
        }
        try{
            val fixture=sample()
            val file=File(tmp,"test.wav")
            val pcm=ShortArray(fixture.take.samples.size){(fixture.take.samples[it]*32767).toInt().toShort()}
            file.outputStream().buffered().use{Wav.mono(it,pcm,pcm.size,RATE)}
            val work=Song(fixture.take.copy(original=file),fixture.settings,fixture.plan,fixture.tracks)
            ActivityScenario.launch(MainActivity::class.java).use { scene ->
                scene.onActivity { app ->
                    app.shelf=Songbook(isolated)
                    app.song=work
                    app.title=work.take.title
                    app.studio()
                    app.open("木吉他")
                    app.open("存進歌本")
                }
                scene.waitFor(Screen.MIX)
                assertEquals("guitar",Songbook(isolated).entries().single().levels.style)
                scene.onActivity { app ->
                    assertTrue(app.visibleViews().filterIsInstance<TextView>().any{it.text.toString()=="已存進歌本"&&!it.isEnabled})
                    app.open("我的歌本")
                }
                scene.waitFor(Screen.BOOK)
                scene.onActivity { app ->
                    app.assertSimple("播放","更多","返回")
                    assertFalse(app.visibleViews().flatMap{it.labels()}.any{it.contains("刪除")||it.contains("下載")||it.contains("分享")})
                    app.open("返回")
                    assertEquals(Screen.MIX,app.screen)
                    app.open("流行樂團")
                    app.assertStudio()
                }
            }
        }finally{ tmp.deleteRecursively() }
    }
}
