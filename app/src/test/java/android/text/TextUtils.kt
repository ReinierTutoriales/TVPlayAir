package android.text

/** The android.jar of the JVM tests has no code, and Media3 calls this. */
object TextUtils {
    @JvmStatic
    fun isEmpty(text: CharSequence?): Boolean = text.isNullOrEmpty()
}
