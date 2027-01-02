package dev.spektracam

/**
 * The shared folder on the NAS between the phone and the computers (Tom, 2 Jan 2027). A folder per photo, named after its
 * file stamp, moves through it; every step is one rename, so nobody ever sees half a photo:
 *
 * - `inbox/<stamp>.tmp`: the phone is still copying; renamed to `inbox/<stamp>` when complete
 * - `work/<computer>/<stamp>`: taken by that computer. Only one rename of a folder can succeed, so two computers never
 *   develop the same photo. `work/<computer>/alive` changes while its app runs; when it stops changing, the others put
 *   its photos back into the inbox
 * - `done/<stamp>`: [RESULT] and the finished [PHOTO], for the phone, which deletes the folder once it has the photo
 * - `photos/`: finished photos and their DNGs, if the phone asked to keep them ([ComputerJob.keep])
 */
object WorkFolder {
    const val INBOX = "inbox"; const val WORK = "work"; const val DONE = "done"; const val PHOTOS = "photos"
    const val TMP = ".tmp"; const val ALIVE = "alive"
    const val PHOTO = "photo.jpg"; const val RESULT = "result.txt"
    /** In a photo's folder: the phone's JPEG (brightness and EXIF), and a quick picture of the look for the computer's list, if there is one. */
    const val JPEG = "phone.jpg"; const val QUICK = "quick.jpg"

    /** `result.txt`: "ok" or "failed: why", and the computer that did it. A failed photo is developed on the phone. */
    fun result(error: String?, computer: String) = (if (error == null) "ok" else "failed: " + error.replace('\n', ' ')) + "\n" + computer + "\n"
    fun errorIn(result: String): String? = result.lineSequence().first().let { if (it == "ok") null else it.removePrefix("failed: ") }

    /** The finished photo's name, as the phone's own. */
    fun photoName(stamp: String, base: String) = "SPK_${stamp}_$base.jpg"
}
