package dev.spektracam

import java.io.InputStream

/** Where the film stocks' tables are, and reading them without Android: the computer app uses the phone's files ([Luts] keeps them in memory on the phone). */
object LutFiles {
    fun film(id: String, p3: Boolean, finish: String) = "film/$finish/${if (p3) "p3" else "srgb"}/$id.lut"
    fun paper(id: String, paper: String, p3: Boolean, finish: String) = "film/$finish/${if (p3) "p3" else "srgb"}/paper/$paper/$id.lut"

    /** The table of a recipe's base and paper, as [Luts.get]; [open] opens one of the paths above. */
    fun load(baseId: String, p3: Boolean, paper: Int, finish: String, open: (String) -> InputStream): Lut {
        val base = baseById(baseId)
        if (!base.film) return BaseLuts.generate(base.id, p3)
        val own = open(film(base.id, p3, finish)).use { Lut.parseBin(it) }
        val alt = paperFor(base.id, paper) ?: return own
        val pr = open(paper(base.id, alt, p3, finish)).use { Lut.parsePaper(it) }
        return Lut(own.size, own.data, film = true, print = pr, dMin = own.dMin, dMax = own.dMax)
    }
}
