package android.content.pm

/** Verification-only stub. */
open class PackageManager {
    fun getPackageInfo(packageName: String?, flags: Int): Any? = null
    fun hasSystemFeature(featureName: String?): Boolean = false
    fun getLaunchIntentForPackage(packageName: String): android.content.Intent? = null
    fun getPackageVersion(packageName: String?): String? = null
}
