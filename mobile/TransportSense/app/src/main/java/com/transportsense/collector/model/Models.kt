package com.transportsense.collector.model

/** Body position of a phone. The HAND phone is always the coordinator. */
enum class Position(val displayName: String, val code: String) {
    HAND("Hand", "HAND"),
    CHEST("Chest", "CHEST"),
    BACKPACK("Backpack", "BACKPACK"),
    BACK_POCKET("Back Pocket", "BACKPOCKET");

    companion object {
        /** Positions that are expected to be connected to the hand phone. */
        val REMOTE = listOf(CHEST, BACKPACK, BACK_POCKET)
        fun fromName(name: String?): Position? = entries.firstOrNull { it.name == name }
    }
}

/** The 11 transport-mode labels. */
enum class TransportMode(val displayName: String) {
    STILL("Still"),
    WALKING("Walking"),
    RUNNING("Running"),
    BICYCLE("Bicycle"),
    CAR("Car"),
    BUS("Bus"),
    TRAIN("Train"),
    METRO("Metro"),
    MINIBUS("Minibus"),
    FERRY("Ferry"),
    SCOOTER("Scooter");

    companion object {
        fun fromName(name: String?): TransportMode? = entries.firstOrNull { it.name == name }
    }
}

object SamplingRates {
    val ALL = listOf(10, 20, 50, 100)
    const val DEFAULT = 50
}
