package local.health.phone

import android.app.DatePickerDialog
import android.app.Dialog
import android.app.TimePickerDialog
import android.content.Context
import android.view.WindowManager
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import local.health.documents.excludeFromSystemForms

/** One selection per dialog. Ignore late callbacks after cancellation or dismissal. */
private class Selection<T>(private var action: ((T)->Unit)?) {
    fun accept(value: T) {
        val deliver=action ?: return
        action=null
        deliver(value)
    }

    fun protect(dialog: Dialog) {
        val window=checkNotNull(dialog.window)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.decorView.excludeFromSystemForms()
        window.callback=DialogTouches(checkNotNull(window.callback))
        window.decorView.filterTouchesWhenObscured=true
        dialog.setOnCancelListener { action=null }
        dialog.setOnDismissListener { action=null }
    }
}

internal fun Context.dayDialog(day: LocalDate, latest: LocalDate?=null, earliest: LocalDate?=null,
                               action: (LocalDate)->Unit): DatePickerDialog {
    require(latest==null || earliest==null || earliest<=latest)
    val selection=Selection(action)
    val zone=ZoneId.systemDefault()
    return DatePickerDialog(this,{ _,y,m,d ->
        val value=LocalDate.of(y,m+1,d)
        if ((earliest==null || value>=earliest) && (latest==null || value<=latest)) selection.accept(value)
    },day.year,day.monthValue-1,day.dayOfMonth).apply {
        selection.protect(this)
        if (earliest!=null) datePicker.minDate=earliest.atStartOfDay(zone).toInstant().toEpochMilli()
        if (latest!=null) datePicker.maxDate=latest.atStartOfDay(zone).toInstant().toEpochMilli()
    }
}

internal fun Context.chooseDay(day: LocalDate, latest: LocalDate?=null, action: (LocalDate)->Unit) {
    dayDialog(day,latest,action=action).show()
}

internal fun Context.clockDialog(seed: LocalTime, action: (LocalTime)->Unit): TimePickerDialog {
    val selection=Selection(action)
    return TimePickerDialog(this,{ _,h,m -> selection.accept(LocalTime.of(h,m)) },
        seed.hour,seed.minute,true).apply { selection.protect(this) }
}
