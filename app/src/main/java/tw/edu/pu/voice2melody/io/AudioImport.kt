package tw.edu.pu.voice2melody.io

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.DataInputStream
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/** 在背景執行緒呼叫。依檔頭與音軌格式解碼，回傳 32 kHz 單聲道 PCM。 */
object AudioImport {
    private const val RATE = 32000
    private const val LIMIT = RATE * 60
    private const val TOO_LONG = "音檔超過 60 秒，請先裁剪成 60 秒以內再匯入。"
    private const val INVALID = "無法辨識音檔，請確認檔案完整，或改用 M4A、MP3、WAV。"
    private const val EMPTY = "音檔沒有可播放的聲音資料。"
    private const val PCM_DOUBLE = -64 // WAV 64 位元 IEEE 浮點數

    private class ImportError(message: String) : IllegalArgumentException(message)
    private fun fail(message: String = INVALID): Nothing = throw ImportError(message)

    fun decode(context: Context, uri: Uri): FloatArray {
        try {
            val file = if (uri.scheme == "file") uri.path ?: fail() else null
            // 先處理 PCM WAV，避免廠牌的系統解碼器忽略短音檔或誤判浮點位元深度。
            val source = if (file != null) FileInputStream(file) else context.contentResolver.openInputStream(uri)
            source?.use { stream -> readWave(stream)?.let { return it } }

            val extractor = MediaExtractor()
            try {
                if (file != null) {
                    FileInputStream(file).use { extractor.setDataSource(it.fd) }
                } else {
                    extractor.setDataSource(context, uri, null)
                }
                val index = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: fail("檔案中找不到可播放的音軌。")
                extractor.selectTrack(index)
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: fail()
                // VBR 音檔的時長中繼資料可能是推估值，以實際解碼的音訊長度為準。
                val sink = MonoSink()
                if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) {
                    readRaw(extractor, format, sink)
                } else {
                    readCompressed(extractor, format, mime, sink)
                }
                return sink.finish()
            } finally {
                extractor.release()
            }
        } catch (e: ImportError) {
            throw e
        } catch (e: SecurityException) {
            throw IllegalArgumentException("沒有讀取權限，請重新選擇音檔。", e)
        } catch (e: Exception) {
            throw IllegalArgumentException(INVALID, e)
        }
    }

    private data class Pcm(val rate: Int, val channels: Int, val encoding: Int) {
        val stride: Int
        init {
            if (rate !in 1000..768000 || channels !in 1..32) fail()
            val width = when (encoding) {
                AudioFormat.ENCODING_PCM_8BIT -> 1
                AudioFormat.ENCODING_PCM_16BIT, AudioFormat.ENCODING_DEFAULT -> 2
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT -> 4
                PCM_DOUBLE -> 8
                else -> fail("不支援此音訊的取樣格式，請改用 16 位元 WAV。")
            }
            stride = channels * width
        }
    }

    private fun pcm(format: MediaFormat) = Pcm(
        format.getInteger(MediaFormat.KEY_SAMPLE_RATE),
        format.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
        if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) format.getInteger(MediaFormat.KEY_PCM_ENCODING)
        else AudioFormat.ENCODING_PCM_16BIT
    )

    private fun readRaw(extractor: MediaExtractor, format: MediaFormat, sink: MonoSink) {
        val spec = pcm(format)
        val capacity = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceIn(65536, 2 * 1024 * 1024)
        } else 256 * 1024
        val buf = ByteBuffer.allocateDirect(capacity)
        while (true) {
            buf.clear()
            val n = extractor.readSampleData(buf, 0)
            if (n < 0) break
            buf.position(0)
            buf.limit(n)
            sink.accept(buf, spec)
            if (!extractor.advance()) break
        }
    }

    private fun readCompressed(extractor: MediaExtractor, input: MediaFormat, mime: String, sink: MonoSink) {
        val codec = MediaCodec.createDecoderByType(mime)
        try {
            codec.configure(input, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var spec: Pcm? = null
            var sentEnd = false
            var progress = System.nanoTime()
            while (true) {
                if (!sentEnd) {
                    val index = codec.dequeueInputBuffer(2000L)
                    if (index >= 0) {
                        val data = codec.getInputBuffer(index) ?: fail()
                        data.clear()
                        val n = extractor.readSampleData(data, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sentEnd = true
                        } else {
                            val flags = extractor.sampleFlags
                            if (flags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED != 0) fail("無法匯入受保護的音訊。")
                            // MediaExtractor 的旗標值不同於 MediaCodec，不能直接複製。
                            val part = if (flags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME != 0)
                                MediaCodec.BUFFER_FLAG_PARTIAL_FRAME else 0
                            codec.queueInputBuffer(index, 0, n, extractor.sampleTime, part)
                            extractor.advance()
                        }
                        progress = System.nanoTime()
                    }
                }
                val index = codec.dequeueOutputBuffer(info, if (sentEnd) 10000L else 2000L)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    spec = pcm(codec.outputFormat)
                    progress = System.nanoTime()
                } else if (index >= 0) {
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val buf = codec.getOutputBuffer(index) ?: fail()
                            buf.clear()
                            buf.limit(info.offset + info.size)
                            buf.position(info.offset)
                            val current = spec ?: pcm(codec.getOutputFormat(index)).also { spec = it }
                            sink.accept(buf, current)
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false)
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    progress = System.nanoTime()
                }
                if (System.nanoTime() - progress > 10_000_000_000L) fail("音檔解碼逾時，請改用其他音檔。")
            }
        } finally {
            codec.release()
        }
    }

    /** null 表示不是標準 PCM WAV，交由系統解析其他容器或壓縮格式。 */
    private fun readWave(source: InputStream): FloatArray? {
        val stream = DataInputStream(source.buffered())
        val header = ByteArray(12)
        stream.readFully(header)
        if (String(header, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(header, 8, 4, Charsets.US_ASCII) != "WAVE") return null
        var spec: Pcm? = null
        val chunk = ByteArray(8)
        val fields = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN)
        while (true) {
            stream.readFully(chunk)
            val size = fields.getInt(4).toLong() and 0xffffffffL
            var consumed = 0L
            when (String(chunk, 0, 4, Charsets.US_ASCII)) {
                "fmt " -> {
                    if (size < 16) fail()
                    val fmt = ByteArray(min(size, 40L).toInt())
                    stream.readFully(fmt)
                    consumed = fmt.size.toLong()
                    val data = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                    val tag = data.getShort(0).toInt() and 0xffff
                    val actual = if (tag == 0xfffe) {
                        if (size < 40) fail()
                        data.getInt(24)
                    } else tag
                    val bits = data.getShort(14).toInt()
                    val encoding = when {
                        actual == 1 && bits == 8 -> AudioFormat.ENCODING_PCM_8BIT
                        actual == 1 && bits == 16 -> AudioFormat.ENCODING_PCM_16BIT
                        actual == 1 && bits == 24 -> AudioFormat.ENCODING_PCM_24BIT_PACKED
                        actual == 1 && bits == 32 -> AudioFormat.ENCODING_PCM_32BIT
                        actual == 3 && bits == 32 -> AudioFormat.ENCODING_PCM_FLOAT
                        actual == 3 && bits == 64 -> PCM_DOUBLE
                        else -> return null
                    }
                    spec = Pcm(data.getInt(4), data.getShort(2).toInt(), encoding)
                    if (data.getShort(12).toInt() != spec.stride) return null
                }
                "data" -> {
                    val layout = spec ?: return null
                    if (size > 60L * layout.rate * layout.stride) fail(TOO_LONG)
                    if (size % layout.stride != 0L) fail()
                    val sink = MonoSink()
                    val block = ByteArray(65536 / layout.stride * layout.stride)
                    val buf = ByteBuffer.wrap(block)
                    while (consumed < size) {
                        val n = min(size - consumed, block.size.toLong()).toInt()
                        stream.readFully(block, 0, n)
                        buf.clear()
                        buf.limit(n)
                        sink.accept(buf, layout)
                        consumed += n
                    }
                    return sink.finish()
                }
            }
            // RIFF 每塊對齊偶數位址，例如包含奇數長度的 LIST、JUNK 標記。
            var remaining = size - consumed + (size and 1L)
            while (remaining > 0) {
                val skipped = stream.skip(remaining)
                if (skipped == 0L) {
                    if (stream.read() < 0) fail()
                    remaining--
                } else remaining -= skipped
            }
        }
    }

    /** 保留跨區塊的上一幀和有理數相位，避免每塊獨立換算造成時間累積誤差。 */
    private class MonoSink {
        private var samples = FloatArray(RATE)
        private var size = 0
        private var rate = 0
        private var last = 0f
        private var phase = 0L
        private var frames = 0L
        private var base = 0

        private fun append(value: Float) {
            if (size >= LIMIT) fail(TOO_LONG)
            if (size == samples.size) samples = samples.copyOf(min(LIMIT, size * 2))
            samples[size++] = value.coerceIn(-1f, 1f)
        }

        private fun closeSegment() {
            while (phase < frames * RATE) {
                append(last)
                phase += rate
            }
        }

        fun accept(buf: ByteBuffer, spec: Pcm) {
            if (buf.remaining() % spec.stride != 0) fail()
            if (rate != spec.rate) {
                closeSegment()
                rate = spec.rate
                phase = 0L
                frames = 0L
                base = size
            }
            val count = buf.remaining() / spec.stride
            if ((frames + count) * RATE > (LIMIT - base).toLong() * rate) fail(TOO_LONG)
            buf.order(ByteOrder.LITTLE_ENDIAN)
            repeat(count) {
                var sum = 0.0
                repeat(spec.channels) {
                    val value = when (spec.encoding) {
                        AudioFormat.ENCODING_PCM_8BIT -> ((buf.get().toInt() and 255) - 128) / 128.0
                        AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                            val lo = buf.short.toInt() and 65535
                            (lo or (buf.get().toInt() shl 16)) / 8388608.0
                        }
                        AudioFormat.ENCODING_PCM_32BIT -> buf.int / 2147483648.0
                        AudioFormat.ENCODING_PCM_FLOAT -> buf.float.toDouble()
                        PCM_DOUBLE -> buf.double
                        else -> buf.short / 32768.0
                    }
                    if (value.isFinite()) sum += value.coerceIn(-1.0, 1.0)
                }
                val current = (sum / spec.channels).toFloat()
                val now = frames * RATE
                while (phase <= now) {
                    val blend = (now - phase).toFloat() / RATE
                    append(current + (last - current) * blend)
                    phase += rate
                }
                last = current
                frames++
            }
        }

        fun finish(): FloatArray {
            closeSegment()
            if (size == 0) fail(EMPTY)
            return if (size == samples.size) samples else samples.copyOf(size)
        }
    }
}
