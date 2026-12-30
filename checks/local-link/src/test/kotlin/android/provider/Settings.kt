package android.provider

object Settings {
    object Global {
        const val BOOT_COUNT="boot_count"
        fun getInt(context:android.content.Context,key:String):Int {
            require(key==BOOT_COUNT)
            return context.boot
        }
    }
}
