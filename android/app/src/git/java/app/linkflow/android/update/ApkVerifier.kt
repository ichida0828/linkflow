package app.linkflow.android.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import java.security.MessageDigest

/** ダウンロードした APK が、今のアプリと同じ人が作った新しい版かを確かめる */
object ApkVerifier {

    data class Identity(val packageName: String, val versionCode: Long, val signers: Set<String>)

    /** 同じアプリ・同じ署名で、今より新しい版だけを通す */
    fun isTrustedUpdate(installed: Identity?, candidate: Identity?): Boolean =
        installed != null && candidate != null &&
            installed.signers.isNotEmpty() &&
            candidate.packageName == installed.packageName &&
            candidate.signers == installed.signers &&
            candidate.versionCode > installed.versionCode

    @Suppress("DEPRECATION")
    fun isTrustedUpdate(context: Context, apk: File): Boolean {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val installed = runCatching { pm.getPackageInfo(context.packageName, flags) }.getOrNull()
        val candidate = runCatching { pm.getPackageArchiveInfo(apk.absolutePath, flags) }.getOrNull()
        return isTrustedUpdate(installed?.toIdentity(), candidate?.toIdentity())
    }

    @Suppress("DEPRECATION")
    private fun PackageInfo.toIdentity(): Identity {
        val certificates = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            signingInfo?.apkContentsSigners
        } else {
            signatures
        }
        val signers = certificates.orEmpty().map { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()
        return Identity(packageName, PackageInfoCompat.getLongVersionCode(this), signers)
    }
}
