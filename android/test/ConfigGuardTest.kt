package com.jcclash

import java.io.File

/**
 * JVM 单测：配置守卫（ConfigGuard）——备份/恢复/校验/回滚。
 * 不依赖 Android API。
 */
object ConfigGuardTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    private fun tmpDir(): File {
        val d = File.createTempFile("guard", "")
        d.delete()
        d.mkdirs()
        return d
    }

    private fun writeConfig(dir: File, content: String) {
        File(dir, ConfigGuard.CONFIG_NAME).writeText(content, Charsets.UTF_8)
    }

    private fun readConfig(dir: File): String {
        return File(dir, ConfigGuard.CONFIG_NAME).readText(Charsets.UTF_8)
    }

    private val goodYaml = "mixed-port: 7890\nmode: rule\nproxies: []\n"
    private val badYaml = "mixed-port: [\n"

    @JvmStatic
    fun main(args: Array<String>) {
        // 备份/恢复往返
        run {
            val dir = tmpDir()
            writeConfig(dir, "old: 1\n")
            check(ConfigGuard.backupConfig(dir), "backup ok")
            writeConfig(dir, "new: 1\n")
            check(ConfigGuard.restoreBackup(dir), "restore ok")
            check(readConfig(dir) == "old: 1\n", "restore content is old")
            check(!File(dir, ConfigGuard.BACKUP_NAME).exists(), "restore deletes backup")
        }
        // 没有配置文件时备份/恢复都不算错
        run {
            val dir = tmpDir()
            check(ConfigGuard.backupConfig(dir), "backup without config ok")
            check(!ConfigGuard.restoreBackup(dir), "restore without backup false")
        }
        // 校验：好配置过，坏配置拦
        check(ConfigGuard.validateYaml(goodYaml) == null, "good yaml validates")
        check(ConfigGuard.validateYaml(badYaml) != null, "bad yaml rejected")
        check(ConfigGuard.validateYaml("") != null, "empty yaml rejected")
        // 未运行时：校验 + 写，不重启
        run {
            val dir = tmpDir()
            writeConfig(dir, "old: 1\n")
            var wrote = ""
            var restarts = 0
            val r = ConfigGuard.applyGuarded(dir, goodYaml, false,
                write = { wrote = it },
                restart = { restarts++ },
                healthy = { true })
            check(r.ok && !r.rolledBack, "not-running apply ok")
            check(wrote == goodYaml, "not-running wrote candidate")
            check(restarts == 0, "not-running no restart")
        }
        // 未运行时校验失败：不写、不回滚（旧配置还在）
        run {
            val dir = tmpDir()
            writeConfig(dir, "old: 1\n")
            var wrote = false
            val r = ConfigGuard.applyGuarded(dir, badYaml, false,
                write = { wrote = true },
                restart = {},
                healthy = { true })
            check(!r.ok && !r.rolledBack, "not-running validate fail")
            check(!wrote, "validate fail does not write")
            check(readConfig(dir) == "old: 1\n", "validate fail keeps old config")
        }
        // 在跑、写失败：恢复旧配置
        run {
            val dir = tmpDir()
            writeConfig(dir, "old: 1\n")
            val r = ConfigGuard.applyGuarded(dir, goodYaml, true,
                write = { throw RuntimeException("写盘失败") },
                restart = {},
                healthy = { true })
            check(!r.ok && r.rolledBack, "write fail rolls back")
            check(readConfig(dir) == "old: 1\n", "write fail restores old config")
        }
        // 在跑、重启失败：恢复旧配置 + 再重启一次
        run {
            val dir = tmpDir()
            writeConfig(dir, "old: 1\n")
            var restarts = 0
            val r = ConfigGuard.applyGuarded(dir, goodYaml, true,
                write = { writeConfig(dir, it) },
                restart = { restarts++; throw RuntimeException("核心起不来") },
                healthy = { true })
            check(!r.ok && r.rolledBack, "restart fail rolls back")
            check(readConfig(dir) == "old: 1\n", "restart fail restores old config")
            check(restarts == 2, "restart fail retries once (2 total)")
        }
        // 在跑、健康检查失败：恢复旧配置 + 再重启一次
        run {
            val dir = tmpDir()
            writeConfig(dir, "old: 1\n")
            var restarts = 0
            val r = ConfigGuard.applyGuarded(dir, goodYaml, true,
                write = { writeConfig(dir, it) },
                restart = { restarts++ },
                healthy = { false })
            check(!r.ok && r.rolledBack, "unhealthy rolls back")
            check(readConfig(dir) == "old: 1\n", "unhealthy restores old config")
            check(restarts == 2, "unhealthy retries restart once (2 total)")
        }
        // 在跑、全成功：新配置在位，备份删掉，只重启一次
        run {
            val dir = tmpDir()
            writeConfig(dir, "old: 1\n")
            var restarts = 0
            val r = ConfigGuard.applyGuarded(dir, goodYaml, true,
                write = { writeConfig(dir, it) },
                restart = { restarts++ },
                healthy = { true })
            check(r.ok && !r.rolledBack, "running apply ok")
            check(readConfig(dir) == goodYaml, "running apply writes new config")
            check(restarts == 1, "running apply restarts once")
            check(!File(dir, ConfigGuard.BACKUP_NAME).exists(), "success discards backup")
        }
        println("ConfigGuardTest: $passed passed")
    }
}
