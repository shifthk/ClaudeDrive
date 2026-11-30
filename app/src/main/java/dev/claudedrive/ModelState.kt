package dev.claudedrive

/** Where an offline speech model's one-time download stands. */
sealed class ModelState {
    object NotDownloaded : ModelState()
    data class Downloading(val percent: Int) : ModelState()
    object Unpacking : ModelState()
    object Ready : ModelState()
    data class Failed(val message: String) : ModelState()

    val isBusy get() = this is Downloading || this == Unpacking
}
