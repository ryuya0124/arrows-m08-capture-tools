package net.ryuya_dev.arrowscapture.guard

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import net.ryuya_dev.arrowscapture.BuildConfig
import net.ryuya_dev.arrowscapture.Settings

/** 各ホストから自分の状態の報告だけを受け付ける。外部からの読み出しは提供しない。 */
class GuardStatusProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        if (method != REPORT || extras == null) return null
        val host = extras.getString("host") ?: return null
        val caller = Binder.getCallingUid()
        val callingPid = Binder.getCallingPid()
        val identity = Binder.clearCallingIdentity()
        try {
            val direct = host == Settings.SYSTEM && caller == Process.SYSTEM_UID
            val expected = when {
                direct -> Process.SYSTEM_UID
                host == Settings.SYSTEM || host == "systemui" -> try {
                    ctx.packageManager.getPackageUid(Settings.SYSTEM_UI, 0)
                } catch (error: PackageManager.NameNotFoundException) {
                    throw SecurityException("報告元のアプリを確認できません", error)
                }
                else -> return null
            }
            if (caller != Process.myUid() && caller != expected) throw SecurityException("報告元が異なります")
            // 中継されたシステム報告では、呼び出し元ではなく報告に含まれる PID を使用する。
            val callerPid = if (host == Settings.SYSTEM && !direct) null else callingPid
            val report = GuardReport.fromBundle(extras, callerPid) ?: return null
            store(ctx)
                .edit()
                .putInt("$host.pid", report.pid)
                .putInt("$host.version", report.version)
                .putInt("$host.strikes", report.strikes)
                .putBoolean("$host.blocked", report.blocked)
                .putString("$host.source", report.source)
                .putLong("$host.epoch", report.epoch)
                .putBoolean("$host.audioUnavailable", report.audioUnavailable)
                .apply()
            return Bundle.EMPTY
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ) = 0

    companion object {
        const val REPORT = "report_guard"

        fun uri(): Uri = Uri.parse("content://${BuildConfig.APPLICATION_ID}.guard")

        fun store(context: Context) =
            context
                .createDeviceProtectedStorageContext()
                .getSharedPreferences("guard_reports", Context.MODE_PRIVATE)
    }
}
