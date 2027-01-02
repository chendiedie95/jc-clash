package com.jcclash

import java.io.File

/**
 * v2.7.5 切换前校验 + 失败回滚（安卓，对标 Verge 的
 * “切换配置前先校验候选配置，生效后检查核心健康，失败自动恢复旧配置”）。
 *
 * 流程（applyGuarded）：
 *  1. 备份当前生效的 config.yaml（→ config.prev.yaml）；
 *  2. 校验候选配置（ConfigCompat.check，YAML 解析失败就停）；
 *  3. 写候选配置；
 *  4. 重启核心生效（调用方传入的 restart）；
 *  5. 健康检查（调用方传入的 healthy：控制器可达即健康）；
 *  6. 任一步失败 → 把备份写回去、再重启一次（在跑的话），返回结果。
 *
 * 成功后备份文件即删掉（只留一份最近的旧配置，不攒 .bak）。
 * 没在跑时只做 1–3 步（没有可检查的控制器，写坏了下次启动也会校验）。
 *
 * 纯 Kotlin，只碰文件与注入的函数，不依赖 Android API，可在 JVM 上单测。
 */
object ConfigGuard {

    const val CONFIG_NAME = "config.yaml"
    const val BACKUP_NAME = "config.prev.yaml"

    /** 守卫结果。rolledBack=true 表示已恢复旧配置。 */
    class GuardResult(
        @JvmField val ok: Boolean,
        @JvmField val rolledBack: Boolean,
        @JvmField val message: String
    )

    /** 备份当前 config.yaml；文件不存在（全新安装）时不算错。 */
    @JvmStatic
    fun backupConfig(dir: File): Boolean {
        return try {
            val src = File(dir, CONFIG_NAME)
            if (!src.exists()) return true
            src.copyTo(File(dir, BACKUP_NAME), overwrite = true)
            true
        } catch (e: Exception) {
            false
        }
    }

    /** 把备份写回 config.yaml；成功后删掉备份。没有备份返回 false。 */
    @JvmStatic
    fun restoreBackup(dir: File): Boolean {
        return try {
            val bak = File(dir, BACKUP_NAME)
            if (!bak.exists()) return false
            bak.copyTo(File(dir, CONFIG_NAME), overwrite = true)
            bak.delete()
            true
        } catch (e: Exception) {
            false
        }
    }

    /** 应用成功后清掉备份。 */
    @JvmStatic
    fun discardBackup(dir: File) {
        try {
            File(dir, BACKUP_NAME).delete()
        } catch (ignored: Exception) {
        }
    }

    /** 校验候选配置：返回 null 表示通过，否则是中文错误说明。 */
    @JvmStatic
    fun validateYaml(yaml: String): String? {
        return try {
            ConfigCompat.check(yaml).parseError
        } catch (e: Exception) {
            e.message ?: "配置校验失败"
        }
    }

    /**
     * 带校验与回滚地应用一份新配置。
     *
     * @param dir 配置所在目录（filesDir）
     * @param candidate 候选配置全文
     * @param running 核心当前是否在跑（false 时只校验 + 写，不重启、不查健康）
     * @param write 写候选配置（通常是 saveFile("config.yaml", candidate)）
     * @param restart 停启核心（通常是 restartProxy）
     * @param healthy 健康检查（控制器可达即 true）
     */
    @JvmStatic
    fun applyGuarded(
        dir: File,
        candidate: String,
        running: Boolean,
        write: (String) -> Unit,
        restart: () -> Unit,
        healthy: () -> Boolean
    ): GuardResult {
        if (!backupConfig(dir)) {
            return GuardResult(false, false, "备份当前配置失败")
        }
        val validateErr = validateYaml(candidate)
        if (validateErr != null) {
            return GuardResult(false, false, "新配置校验失败，未应用：$validateErr")
        }
        try {
            write(candidate)
        } catch (e: Exception) {
            restoreBackup(dir)
            return GuardResult(false, true, "写新配置失败，已恢复旧配置：${e.message}")
        }
        if (!running) {
            discardBackup(dir)
            return GuardResult(true, false, "配置已保存，下次开启代理时生效")
        }
        try {
            restart()
        } catch (e: Exception) {
            restoreBackup(dir)
            try {
                restart()
            } catch (ignored: Exception) {
            }
            return GuardResult(false, true, "新配置启动失败，已恢复旧配置：${e.message}")
        }
        if (!healthy()) {
            restoreBackup(dir)
            try {
                restart()
            } catch (ignored: Exception) {
            }
            return GuardResult(false, true, "新配置应用后核心无响应，已恢复旧配置")
        }
        discardBackup(dir)
        return GuardResult(true, false, "配置已应用")
    }
}
