package local.health.phone

import android.content.Context
import local.health.direct.PhoneRestore

internal fun Context.withRestoreAccess(operation: () -> Int): Int =
    PhoneRestore.beforePairing(this) { operation() } ?: throw PairedRestore()
