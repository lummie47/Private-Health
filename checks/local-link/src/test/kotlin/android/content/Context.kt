package android.content

// JVM fixture only. Each test owns its settings, grants and synthetic storage.
open class Context {
    companion object { const val MODE_PRIVATE=0 }
    val prefs=SharedPreferences()
    val permissions=mutableSetOf<String>()
    val contentResolver=this
    val vault=local.health.storage.Vault()
    val monitor=androidx.health.services.client.Monitor()
    var boot=1
    fun checkSelfPermission(name:String)=if (name in permissions) 0 else -1
    fun getSharedPreferences(name:String, mode:Int): SharedPreferences {
        require(name=="control" && mode==MODE_PRIVATE)
        return prefs
    }
    fun getString(id:Int,vararg args:Any)="synthetic"
}
