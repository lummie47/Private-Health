package local.health.model

/** Never pool measurements from different acquisition methods. */
enum class Series(val total: Metric?=null) {
    PULSE, SPOT, STEPS(Metric.STEPS_DAILY), SLEEP, ALL,
    DISTANCE(Metric.DISTANCE_DAILY), ELEVATION(Metric.ELEVATION_GAIN_DAILY),
    FLOORS(Metric.FLOORS_DAILY), CALORIES(Metric.CALORIES_DAILY)
}
