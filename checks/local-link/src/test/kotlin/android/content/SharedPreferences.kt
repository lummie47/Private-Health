package android.content

/** In-memory editor limited to the controls used by PassiveBoot and GapNotice.
 * The JVM test source set is never packaged in an Android application. */
class SharedPreferences {
    private val values=mutableMapOf<String,Any>()
    var refuseNext=false
    fun getBoolean(key:String, fallback:Boolean)=(values[key] ?: fallback) as Boolean
    fun getString(key:String, fallback:String?)=(values[key] ?: fallback) as String?
    fun getInt(key:String, fallback:Int)=(values[key] ?: fallback) as Int
    fun edit()=Editor()
    inner class Editor {
        private val staged=mutableMapOf<String,Any?>()
        fun putBoolean(key:String,value:Boolean)=apply { staged[key]=value }
        fun putString(key:String,value:String)=apply { staged[key]=value }
        fun putInt(key:String,value:Int)=apply { staged[key]=value }
        fun remove(key:String)=apply { staged[key]=null }
        fun apply() {
            for ((k,v) in staged) if (v==null) values.remove(k) else values[k]=v
        }
        fun commit():Boolean {
            apply()
            return (!refuseNext).also { refuseNext=false }
        }
    }
}
