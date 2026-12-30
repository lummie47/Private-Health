package local.health.watch

import android.content.SharedPreferences

/** Only the home reminder can be dismissed. Keep the historical flag for diagnostics.
 * The UI and passive callbacks share one process. A click belongs to the generation
 * the user saw, even when another error arrives while the first is still unread. */
internal object GapNotice {
    const val READ = "gapRead"
    private var generation = Any()

    @Synchronized fun record(edit: SharedPreferences.Editor, durable: Boolean = false): Boolean {
        generation = Any()
        edit.putBoolean("gap",true).remove(READ)
        if (durable) return edit.commit()
        edit.apply()
        return true
    }

    fun history(prefs: SharedPreferences) = try { prefs.getBoolean("gap",false) }
        catch (_: ClassCastException) { true }

    @Synchronized fun pending(prefs: SharedPreferences): Any? {
        val read = try { prefs.getBoolean(READ,false) } catch (_: ClassCastException) { false }
        return generation.takeIf { history(prefs) && !read }
    }

    @Synchronized fun dismiss(prefs: SharedPreferences, shown: Any): Boolean {
        if (pending(prefs) !== shown) return false
        prefs.edit().putBoolean(READ,true).apply()
        return true
    }
}
