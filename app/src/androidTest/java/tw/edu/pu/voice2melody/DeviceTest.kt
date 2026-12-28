package tw.edu.pu.voice2melody

import android.content.ContextWrapper
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.*
import org.junit.runner.RunWith
import tw.edu.pu.voice2melody.audio.*
import tw.edu.pu.voice2melody.io.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** 測試資料與正式歌本分開，所有檔案都在本次測試專用暫存資料夾。 */
@RunWith(AndroidJUnit4::class)
class DeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val root = File(app.cacheDir, "test-" + UUID.randomUUID()).apply { check(mkdirs()) }
    private val isolated = object : ContextWrapper(app) {
        override fun getFilesDir()=File(root, "files").apply { mkdirs() }
        override fun getCacheDir()=File(root, "cache").apply { mkdirs() }
    }
    @After fun clear() { root.deleteRecursively() }

    private fun sample(): Take {
        val raw=app.resources.openRawResource(R.raw.demo).use { it.readBytes() }
        val pcm=ShortArray(raw.size / 2)
        ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
        val wave=File(root,"take.wav")
        wave.outputStream().buffered().use { Wav.mono(it,pcm,pcm.size,RATE) }
        val input=AudioImport.decode(app, Uri.fromFile(wave))
        Assert.assertArrayEquals(Wav.decodeRaw(raw),input,0f)
        return Take(input,wave,"audio/wav","wav",Harmony.analyze(input,RATE),"測試清唱")
    }

    private fun verifyCompressed(ext:String) {
        val input=File(root,"sample.$ext")
        instrumentation.context.assets.open("test.$ext").use { src->input.outputStream().use { src.copyTo(it) } }
        val samples=AudioImport.decode(app,Uri.fromFile(input))
        val originalFrames=app.resources.openRawResource(R.raw.demo).use { it.readBytes().size/2 }
        Assert.assertTrue(abs(originalFrames-samples.size)<RATE*0.15)
        val analysis=Harmony.analyze(samples,RATE)
        Assert.assertEquals(Key(0,"major"),analysis.key)
        Assert.assertTrue(abs(analysis.bpm-96)<=2)
        Assert.assertTrue(analysis.notes.size>=12)
    }
    @Test fun decodeStereoM4a()=verifyCompressed("m4a")
    @Test fun decodeStereoMp3()=verifyCompressed("mp3")

    @Test fun songbookRestoresAudioSettingsAndChords() {
        val take=sample()
        val settings=Settings.from(take.analysis).copy(meter=3,pickup=1.0,offset=0.03,overrides=mapOf(1 to 21))
        val song=Song.arrange(take,settings)
        Assert.assertEquals(3,song.tracks.size)
        val levels=Levels("guitar",95,73)
        val shelf=Songbook(isolated)
        Assert.assertTrue(shelf.entries().isEmpty())
        shelf.save(song,levels,take.title,"😊")
        val saved=Songbook(isolated).entries().single()
        Assert.assertEquals(settings,saved.settings)
        Assert.assertEquals(levels,saved.levels)
        Assert.assertEquals(take.title,saved.name)
        Assert.assertArrayEquals(take.original.readBytes(),saved.original.readBytes())
        Assert.assertEquals(44L+4L*song.frames,saved.mixed.length())
        val restored=AudioImport.decode(app,Uri.fromFile(saved.mixed))
        Assert.assertEquals(song.frames,restored.size)
        Assert.assertTrue(restored.any{abs(it)>.02f})
        val expected=File(root,"expected.wav")
        expected.outputStream().buffered().use{Wav.write(it,song,levels)}
        Assert.assertArrayEquals(expected.readBytes(),saved.mixed.readBytes())
    }

    @Test fun streamFromLastMillisecondCompletes() {
        val t=sample()
        val plan=Harmony.plan(t.analysis,Settings.from(t.analysis))
        val tracks=styleLabels.keys.associateWith { ShortArray(t.samples.size*2) }
        val song=Song(t,Settings.from(t.analysis),plan,tracks)
        val finished=CountDownLatch(1)
        var error:String?=null
        val stream=Transport { reason->error=reason;finished.countDown() }
        try{
            stream.levels=Levels(voice=0,band=0)
            stream.seek(song,song.frames-32)
            stream.start(song)
            Assert.assertTrue(finished.await(5,TimeUnit.SECONDS))
            Assert.assertNull(error)
            Assert.assertEquals(0,stream.position)
            Assert.assertFalse(stream.playing)
        }finally{stream.close()}
    }
}
