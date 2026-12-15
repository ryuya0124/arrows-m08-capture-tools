package net.ryuya_dev.arrowscapture.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * モジュール APK の上書き更新完了（`MY_PACKAGE_REPLACED`）を受け取り、 Vector の `autoHotReload=true` でまだ更新反映されていない STALE
 * ターゲットがあれば バックグラウンドで自動ホットリロードを補完実行するレシーバー。
 */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        VectorServiceHolder.initialize()
        VectorServiceHolder.triggerAutoHotReloadIfStale()
    }
}
