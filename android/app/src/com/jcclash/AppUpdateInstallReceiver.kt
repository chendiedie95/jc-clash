package com.jcclash

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.widget.Toast
import java.io.File

/**
 * 应用内自动更新的安装结果接收器（系统安装器回调用）。
 * 成功就删掉缓存里的 APK；失败弹一句话提示。
 */
class AppUpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val status = intent?.getIntExtra(PackageInstaller.EXTRA_STATUS, -1) ?: -1
        val msg = intent?.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        when (status) {
            PackageInstaller.STATUS_SUCCESS -> {
                File(context.cacheDir, AppUpdate.APK_FILE).delete()
                Toast.makeText(context, "新版已安装完成", Toast.LENGTH_SHORT).show()
            }
            PackageInstaller.STATUS_FAILURE,
            PackageInstaller.STATUS_FAILURE_ABORTED,
            PackageInstaller.STATUS_FAILURE_BLOCKED,
            PackageInstaller.STATUS_FAILURE_CONFLICT,
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE,
            PackageInstaller.STATUS_FAILURE_INVALID,
            PackageInstaller.STATUS_FAILURE_STORAGE -> {
                Toast.makeText(
                    context,
                    "安装失败" + if (msg.isNullOrEmpty()) "" else "：" + msg,
                    Toast.LENGTH_LONG
                ).show()
            }
            else -> {
                // 用户点了取消等，不打扰
            }
        }
    }
}
