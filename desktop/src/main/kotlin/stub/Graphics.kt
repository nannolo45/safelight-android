package android.graphics

/** Only so that the phone's Developer.develop(Bitmap) compiles; the computer develops from the RAW and never calls it. */
class Bitmap private constructor(val width: Int, val height: Int) { fun getPixels(px: IntArray, offset: Int, stride: Int, x: Int, y: Int, w: Int, h: Int): Unit = error("not on a computer") }
