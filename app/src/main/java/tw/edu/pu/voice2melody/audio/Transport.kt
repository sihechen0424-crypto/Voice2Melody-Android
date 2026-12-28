package tw.edu.pu.voice2melody.audio

import android.annotation.SuppressLint
import android.media.*
import android.os.Process
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import kotlin.math.*

/** 以實際 AudioTrack 播放頭計算畫面進度，使用獨立執行緒連續串流。 */
class Transport(private val ended:(String?)->Unit) {
    @Volatile var levels=Levels()
    @Volatile var loop=false
    @Volatile var playing=false
        private set
    @Volatile var position=0
        private set
    @Volatile private var epoch=0L
    private val jobs=Executors.newSingleThreadExecutor()
    @Synchronized fun pause(reset:Boolean=false) {
        epoch++
        playing=false
        if(reset)position=0
    }
    @Synchronized fun seek(song:Song,frame:Int) {
        val resume=playing
        pause()
        position=frame.coerceIn(0,song.frames)
        if(resume)start(song)
    }
    @Synchronized fun start(song:Song) {
        val id=++epoch
        if(position>=song.frames-1)position=0
        val begin=position
        playing=true
        jobs.execute {
            if(id!=epoch)return@execute
            var track:AudioTrack?=null
            var error:String?=null
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                val minBytes=AudioTrack.getMinBufferSize(RATE,AudioFormat.CHANNEL_OUT_STEREO,AudioFormat.ENCODING_PCM_16BIT)
                check(minBytes>0)
                val player=AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                    .setBufferSizeInBytes(max(minBytes,8192)).setTransferMode(AudioTrack.MODE_STREAM).build()
                track=player
                check(player.state==AudioTrack.STATE_INITIALIZED)
                val buf=ShortArray(1024)
                val mixer=Mixer(song)
                // 短尾段可能小於串流啟播門檻。僅在啟播時補靜音，不計入歌曲時間。
                val primeFrames=player.bufferSizeInFrames
                var padding=0
                var written=0
                var at=begin
                var lastHead=0
                var lastMove=SystemClock.elapsedRealtime()
                player.play()
                while(epoch==id) {
                    val head=player.playbackHeadPosition
                    if(head!=lastHead){lastHead=head;lastMove=SystemClock.elapsedRealtime()}
                    if(SystemClock.elapsedRealtime()-lastMove>3000)throw IOException()
                    synchronized(this){ if(id==epoch)position=(begin+head.coerceAtLeast(0))%song.frames }
                    if(at>=song.frames) {
                        if(loop)at=0
                        else if(head>=written)break
                        else {
                            val needed=(primeFrames-written)*2-padding
                            if(head==0 && needed>0){
                                buf.fill(0)
                                val sent=player.write(buf,0,min(buf.size,needed),AudioTrack.WRITE_NON_BLOCKING)
                                if(sent<0)throw IOException()
                                padding+=sent
                                if(sent>0)continue
                            }
                            Thread.sleep(8)
                            continue
                        }
                    }
                    val n=min(512,song.frames-at)
                    mixer.read(at,n,buf,levels)
                    var offset=0
                    while(offset<n*2&&id==epoch){
                        val sent=player.write(buf,offset,n*2-offset,AudioTrack.WRITE_NON_BLOCKING)
                        if(sent<0)throw IOException()
                        if(sent==0){
                            if(SystemClock.elapsedRealtime()-lastMove>3000)throw IOException()
                            Thread.sleep(4)
                        }else offset+=sent
                    }
                    at+=n;written+=n
                }
            } catch(_:Exception){error="無法播放音訊，請檢查輸出裝置後重試。"}
            finally{
                runCatching { track?.pause();track?.flush() }
                track?.release()
                synchronized(this) {
                    if(epoch==id){playing=false;position=0;ended(error)}
                }
            }
        }
    }
    fun close(){pause(true);jobs.shutdownNow()}
}

/** 只擷取使用者明確開始的錄音，不監聽、不輸出麥克風訊號。 */
class Capture(private val dest:File,private val onLevel:(Float,Double)->Unit,
              private val finished:(File?,Throwable?)->Unit) {
    @Volatile private var stop=false
    @Volatile private var cancelled=false
    fun finish(discard:Boolean=false){cancelled=cancelled||discard;stop=true}
    @SuppressLint("MissingPermission")
    fun run(){
        var recorder:AudioRecord?=null
        var failure:Throwable?=null
        try{
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val mono=AudioFormat.CHANNEL_IN_MONO
            val pcm=AudioFormat.ENCODING_PCM_16BIT
            for(rate in intArrayOf(44100,48000,RATE)){
                val min=AudioRecord.getMinBufferSize(rate,mono,pcm)
                if(min<=0)continue
                val r=runCatching{AudioRecord(MediaRecorder.AudioSource.MIC,rate,mono,pcm,max(min*2,8192))}.getOrNull()?:continue
                if(r.state==AudioRecord.STATE_INITIALIZED){recorder=r;break}
                r.release()
            }
            val r=recorder?:error("麥克風暫時無法使用。請關閉其他錄音程式，或改用匯入錄音。")
            val rate=r.sampleRate
            val data=ShortArray(rate*60)
            val block=ShortArray(rate/25)
            var length=0
            if(!stop){
                r.startRecording()
                check(r.recordingState==AudioRecord.RECORDSTATE_RECORDING){"沒有取得麥克風訊號。"}
                var lastRead=SystemClock.elapsedRealtime()
                while(!stop&&length<data.size){
                    val n=r.read(block,0,min(block.size,data.size-length),AudioRecord.READ_NON_BLOCKING)
                    if(n<0||SystemClock.elapsedRealtime()-lastRead>4000)error("麥克風連線中斷，請重新錄音。")
                    if(n==0){Thread.sleep(9);continue}
                    lastRead=SystemClock.elapsedRealtime()
                    block.copyInto(data,length,0,n)
                    var energy=0.0
                    for(i in length until length+n){val v=data[i]/32768.0;energy+=v*v}
                    length+=n
                    onLevel(sqrt(sqrt(energy/n)*3.5).coerceIn(.015,1.0).toFloat(),length.toDouble()/rate)
                }
                runCatching {r.stop()}
            }
            if(!cancelled){
                require(length>0){"錄音太短，請再唱久一點。"}
                dest.outputStream().buffered().use{Wav.mono(it,data,length,rate)}
            }
        }catch(e:Exception){failure=e}
        finally{
            recorder?.release()
            if(cancelled||failure!=null)dest.delete()
            finished(if(cancelled||failure!=null)null else dest, if(cancelled)null else failure)
        }
    }
}
