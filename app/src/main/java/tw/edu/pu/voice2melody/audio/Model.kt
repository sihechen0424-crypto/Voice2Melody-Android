package tw.edu.pu.voice2melody.audio

val pitchNames = listOf("C","C#","D","Eb","E","F","F#","G","Ab","A","Bb","B")
val styleLabels = linkedMapOf("piano" to "溫暖鋼琴", "guitar" to "木吉他", "band" to "流行樂團")
data class Note(val midi:Int, val start:Double, val end:Double, val dur:Double, val level:Double)
data class Key(val tonic:Int, val mode:String) {
    val name get() = pitchNames[tonic]+if (mode=="major") " 大調" else " 小調"
}
data class Analysis(val notes:List<Note>, val key:Key, val bpm:Int, val confidence:Double, val first:Double, val last:Double)
data class Settings(val bpm:Int, val tonic:Int, val mode:String, val meter:Int=4, val pickup:Double=0.0,
                    val offset:Double=0.0, val overrides:Map<Int,Int> = emptyMap()) {
    val key get()=Key(tonic,mode)
    companion object {fun from(a:Analysis)=Settings(a.bpm,a.key.tonic,a.key.mode)}
}
data class Chord(val root:Int, val quality:String) {
    val tones:List<Int> = listOf(root, (root+if(quality=="maj") 4 else 3)%12, (root+7)%12)
    val name = pitchNames[root]+if(quality=="maj") "" else "m"
    val id get()=root+if(quality=="maj") 0 else 12
    companion object {fun from(id:Int)=Chord(id%12,if(id<12)"maj" else "min")}
}
data class Bar(val start:Double, val dur:Double, val chord:Chord)
data class Plan(val bars:List<Bar>, val beat:Double, val start:Double)
