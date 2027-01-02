package android.util

/** The phone code's log lines go nowhere on a computer. */
object Log { fun i(tag: String, msg: String) = 0; fun w(tag: String, msg: String) = 0; fun w(tag: String, msg: String, e: Throwable) = 0 }
