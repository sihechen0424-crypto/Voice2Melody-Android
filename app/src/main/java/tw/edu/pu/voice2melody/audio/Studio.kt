package tw.edu.pu.voice2melody.audio

import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import kotlin.math.*

/** 原音在進入 Studio 前已獨立保存。所有聲部使用同一個原音時間軸。 */
const val RATE = 32000
enum class Part { VOCAL, MIX, BACKING }
data class Levels(val style:String="piano", val voice:Int=100, val band:Int=82, val part:Part=Part.MIX)
data class Take(val samples:FloatArray, val original:File, val mime:String, val extension:String,
                val analysis:Analysis, val title:String) {
    val gain=Render.vocalGain(samples,RATE)
    val soft=(Render.energy(samples,RATE)*gain/.138).coerceIn(.14,1.0)
    val duration get()=samples.size.toDouble()/RATE
}
class Song(val take:Take,val settings:Settings,val plan:Plan,val tracks:Map<String,ShortArray>){
    val frames=tracks.values.first().size/2
    val seconds=frames.toDouble()/RATE
    val peaks=FloatArray(720).also { points ->
        val input=take.samples
        var top=0.00001f
        for(i in input.indices) {
            val k=(i.toLong()*points.size/frames).toInt().coerceAtMost(points.lastIndex)
            val x=abs(input[i])
            if(x>points[k])points[k]=x
            if(x>top)top=x
        }
        for(i in points.indices)points[i]=sqrt(points[i]/top)
    }
    companion object {
        fun arrange(t:Take, o:Settings, progress:(String)->Unit={}):Song {
            require(t.analysis.notes.isNotEmpty() && t.analysis.last-t.analysis.first>.3){"沒有聽到清楚的旋律，請靠近麥克風再唱一段。"}
            val plan=Harmony.plan(t.analysis,o)
            require(plan.start<t.analysis.last-.10){"起拍位置超過演唱範圍，請縮短弱起或延遲時間。"}
            val stems=linkedMapOf<String,ShortArray>()
            try {
                for((style,name) in styleLabels){
                    if(Thread.currentThread().isInterrupted)throw InterruptedException()
                    progress(name)
                    stems[style]=Render.render(plan,t.analysis,style,o.meter,t.duration)
                }
            } finally { Tones.clear() }
            return Song(t,o,plan,stems)
        }
    }
}

/** 播放與匯出共用同一個音量限制器。切換伴奏時插值，銜接前後兩個聲部。 */
class Mixer(private val song:Song) {
    private val tracks=song.tracks.values.toTypedArray()
    private val current=DoubleArray(4)
    private val goal=DoubleArray(4)
    private var initialized=false
    fun read(start:Int,count:Int,output:ShortArray,levels:Levels) {
        goal[0]=if(levels.part==Part.BACKING)0.0 else song.take.gain*levels.voice/100
        val b=if(levels.part==Part.VOCAL)0.0 else levels.band/100.0*(if(levels.part==Part.MIX)song.take.soft else 1.0)/32767
        goal[1]=if(levels.style=="piano")b else 0.0
        goal[2]=if(levels.style=="guitar")b else 0.0
        goal[3]=if(levels.style=="band")b else 0.0
        if(!initialized) { goal.copyInto(current); initialized=true }
        val voice=song.take.samples
        var j=0
        for (p in start until start+count) {
            for(i in 0..3)current[i]+=(goal[i]-current[i])*.00136
            val v=if(p<voice.size) voice[p]*current[0] else 0.0
            for(k in p*2..p*2+1) {
                val x=v+tracks[0][k]*current[1]+tracks[1][k]*current[2]+tracks[2][k]*current[3]
                val y=if(abs(x)<.68)x else sign(x)*(.68+.295*tanh((abs(x)-.68)/.295))
                output[j++]=(32767*y).roundToInt().toShort()
            }
        }
    }
}
object Wav {
    fun decodeRaw(bytes:ByteArray):FloatArray {
        val bb=ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN).asShortBuffer()
        return FloatArray(bb.remaining()){bb.get()/32768f}
    }
    private fun header(out:OutputStream,rate:Int,channels:Int,frames:Int) {
        val bytes=frames*channels*2
        val b=ByteBuffer.allocate(44).order(LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(bytes+36).put("WAVEfmt ".toByteArray()).putInt(16)
        b.putShort(1).putShort(channels.toShort()).putInt(rate).putInt(rate*channels*2)
        b.putShort((channels*2).toShort()).putShort(16).put("data".toByteArray()).putInt(bytes)
        out.write(b.array())
    }
    fun mono(out:OutputStream,data:ShortArray,frames:Int,rate:Int) {
        header(out,rate,1,frames)
        val buf=ByteBuffer.allocate(16384).order(LITTLE_ENDIAN)
        for(i in 0 until frames step 8192){
            val n=min(8192,frames-i)
            buf.asShortBuffer().put(data,i,n)
            out.write(buf.array(),0,n*2)
        }
    }
    fun write(out:OutputStream,song:Song,levels:Levels) {
        val mixer=Mixer(song)
        header(out,RATE,2,song.frames)
        val buf=ShortArray(8192)
        val bb=ByteBuffer.allocate(16384).order(LITTLE_ENDIAN)
        for(i in 0 until song.frames step 4096){
            val n=min(4096,song.frames-i)
            mixer.read(i,n,buf,levels)
            bb.asShortBuffer().put(buf,0,n*2)
            out.write(bb.array(),0,n*4)
        }
    }
}
