package dev.spektracam

import org.junit.Assert.*
import org.junit.Test

/** 1.5.153: a sampler left on unit 0 beside the camera's makes GL refuse the draw: a black viewfinder. */
class Samplers15153Test {
    @Test fun everySamplerOfTheFilmShaderHasItsOwnUnit() {
        val inShader = Regex("""uniform\s+(?:highp\s+)?sampler\w+\s+(\w+);""").findAll(FilmRenderer.FS).map { it.groupValues[1] }.toSet()
        assertTrue("uCam" in inShader)
        assertEquals(inShader, FilmRenderer.SAMPLER_UNITS.keys)
        assertEquals(inShader.size, FilmRenderer.SAMPLER_UNITS.values.toSet().size)
    }
}
