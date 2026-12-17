package android.content
open class Context(val cacheDir: java.io.File) { val filesDir: java.io.File get() = cacheDir }
