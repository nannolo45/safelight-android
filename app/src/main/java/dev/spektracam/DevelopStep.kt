package dev.spektracam

/** 1.5.186: the steps of developing a photo, and where each sits on the bar (share of the whole, without and with crystal grain). */
enum class DevelopStep(val label: String, val from: Float, val to: Float, val crystalFrom: Float = from, val crystalTo: Float = to) {
    READ("Reading the RAW", 0f, 0.08f, 0f, 0.05f),
    LIGHT("Measuring the light", 0.08f, 0.16f, 0.05f, 0.10f),
    NOISE("Cleaning the noise", 0.16f, 0.52f, 0.10f, 0.28f),
    FILM("Developing the film", 0.52f, 0.90f),
    CRYSTALS("Developing the crystals", 0.28f, 0.94f),
    SAVE("Saving the photo", 0.90f, 1f, 0.94f, 1f),
}
