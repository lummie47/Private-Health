package local.health.model

/** Applies only to new sensor callbacks from this watch. Explicit imports keep their own origin. */
class MeasurementCutoff(val boot:Int, val elapsed:Long) {
    init { require(boot>=0 && elapsed>=0) }
    fun accepts(sample:Sample) =
        sample.boot>boot || (sample.boot==boot && sample.elapsedEnd>elapsed)
}
