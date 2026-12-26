package com.jcclash

import android.content.SharedPreferences
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URL

/**
 * 多订阅管理：多条订阅并存、切换、聚合去重。
 *
 * 存法：每条订阅一份 sub_<i>.yaml，sub.yaml 永远是当前订阅的副本
 * （老代码与自动更新服务不用改，继续读 sub.yaml 与 prefs 的 sub_url）。
 * prefs 记：sub_count、sub_<i>_name、sub_<i>_url、sub_current、
 * sub_aggregate（聚合开关）。
 * 聚合：打开时节点列表拼所有订阅的节点，按名字去重（先出现的保留，
 * 去掉的数量由 SubMerge 报告）。
 *
 * 依赖 Android API（SharedPreferences），纯合并逻辑在 SubMerge 里单测。
 * 由 SubStore.java 迁移而来：类名、包名、公开接口不变。
 * Sub 的字段加了 @JvmField：Java 调用方直接读 sub.name / sub.url。
 */
class SubStore private constructor() {

    /** 一条订阅。 */
    class Sub(
        @JvmField val name: String,
        @JvmField val url: String
    )

    companion object {
        /** 老版本只有一条订阅（sub_url + sub.yaml）时，迁移成第 0 条。 */
        @JvmStatic
        fun ensureMigrated(prefs: SharedPreferences, filesDir: File) {
            if (prefs.contains("sub_count")) return
            val url = prefs.getString("sub_url", "")
            if (url.isNullOrEmpty()) {
                prefs.edit().putInt("sub_count", 0).putInt("sub_current", -1).apply()
                return
            }
            val name = nameForUrl(url, 1)
            val e = prefs.edit()
            e.putInt("sub_count", 1)
            e.putInt("sub_current", 0)
            e.putString("sub_0_name", name)
            e.putString("sub_0_url", url)
            e.apply()
            val cur = File(filesDir, "sub.yaml")
            if (cur.exists()) {
                copyFile(cur, File(filesDir, "sub_0.yaml"))
            }
        }

        /** 当前订阅列表。 */
        @JvmStatic
        fun list(prefs: SharedPreferences): List<Sub> {
            val out = ArrayList<Sub>()
            val count = prefs.getInt("sub_count", 0)
            for (i in 0 until count) {
                val name = prefs.getString("sub_" + i + "_name", "订阅 " + (i + 1)) ?: "订阅 " + (i + 1)
                val url = prefs.getString("sub_" + i + "_url", "") ?: ""
                out.add(Sub(name, url))
            }
            return out
        }

        @JvmStatic
        fun currentIndex(prefs: SharedPreferences): Int {
            return prefs.getInt("sub_current", -1)
        }

        @JvmStatic
        fun isAggregate(prefs: SharedPreferences): Boolean {
            return prefs.getBoolean("sub_aggregate", false)
        }

        @JvmStatic
        fun setAggregate(prefs: SharedPreferences, aggregate: Boolean) {
            prefs.edit().putBoolean("sub_aggregate", aggregate).apply()
        }

        /** 新增一条订阅（不自动切换），返回新下标。 */
        @JvmStatic
        fun add(
            prefs: SharedPreferences, filesDir: File,
            name: String?, url: String?, yaml: String
        ): Int {
            val count = prefs.getInt("sub_count", 0)
            var n = name
            if (n.isNullOrEmpty()) n = nameForUrl(url, count + 1)
            writeFile(File(filesDir, "sub_$count.yaml"), yaml)
            val e = prefs.edit()
            e.putString("sub_" + count + "_name", n)
            e.putString("sub_" + count + "_url", url)
            e.putInt("sub_count", count + 1)
            e.apply()
            return count
        }

        /** 删除一条订阅；删的是当前订阅时自动切到第 0 条（没有就清空）。 */
        @JvmStatic
        fun remove(prefs: SharedPreferences, filesDir: File, index: Int) {
            val count = prefs.getInt("sub_count", 0)
            if (index < 0 || index >= count) return
            val cur = prefs.getInt("sub_current", -1)
            for (i in index + 1 until count) {
                val n = prefs.getString("sub_" + i + "_name", "") ?: ""
                val u = prefs.getString("sub_" + i + "_url", "") ?: ""
                val info = prefs.getString("sub_" + i + "_userinfo", null)
                val e2 = prefs.edit()
                    .putString("sub_" + (i - 1) + "_name", n)
                    .putString("sub_" + (i - 1) + "_url", u)
                if (info == null) e2.remove("sub_" + (i - 1) + "_userinfo")
                else e2.putString("sub_" + (i - 1) + "_userinfo", info)
                e2.apply()
                copyFile(
                    File(filesDir, "sub_$i.yaml"),
                    File(filesDir, "sub_" + (i - 1) + ".yaml")
                )
            }
            File(filesDir, "sub_" + (count - 1) + ".yaml").delete()
            val e = prefs.edit()
            e.remove("sub_" + (count - 1) + "_name")
            e.remove("sub_" + (count - 1) + "_url")
            e.remove("sub_" + (count - 1) + "_userinfo")
            e.putInt("sub_count", count - 1)
            if (cur == index) {
                e.putInt("sub_current", if (count - 1 > 0) 0 else -1)
            } else if (cur > index) {
                e.putInt("sub_current", cur - 1)
            }
            e.apply()
            // 同步当前订阅副本
            val now = prefs.getInt("sub_current", -1)
            if (now >= 0) {
                setCurrent(prefs, filesDir, now)
            } else {
                File(filesDir, "sub.yaml").delete()
                prefs.edit().putString("sub_url", "").apply()
            }
        }

        /** 切换当前订阅：把 sub_<i>.yaml 拷成 sub.yaml，sub_url 跟着换。 */
        @JvmStatic
        fun setCurrent(prefs: SharedPreferences, filesDir: File, index: Int) {
            val count = prefs.getInt("sub_count", 0)
            if (index < 0 || index >= count) return
            val src = File(filesDir, "sub_$index.yaml")
            if (src.exists()) {
                copyFile(src, File(filesDir, "sub.yaml"))
            }
            prefs.edit()
                .putInt("sub_current", index)
                .putString("sub_url", prefs.getString("sub_" + index + "_url", "") ?: "")
                .apply()
        }

        /** 保存当前订阅的新内容（主界面导入 / 自动更新后调用）。 */
        @JvmStatic
        fun saveCurrentYaml(prefs: SharedPreferences, filesDir: File, yaml: String) {
            writeFile(File(filesDir, "sub.yaml"), yaml)
            val cur = prefs.getInt("sub_current", -1)
            if (cur >= 0) {
                writeFile(File(filesDir, "sub_$cur.yaml"), yaml)
            }
        }

        /** 保存第 index 条订阅的新内容（下拉菜单里单独更新某条时用）。 */
        @JvmStatic
        fun saveAt(
            prefs: SharedPreferences, filesDir: File, index: Int, yaml: String
        ) {
            writeFile(File(filesDir, "sub_$index.yaml"), yaml)
            if (prefs.getInt("sub_current", -1) == index) {
                writeFile(File(filesDir, "sub.yaml"), yaml)
            }
        }

        /** 记下第 index 条订阅的 subscription-userinfo 头（下载时服务器给的）。 */
        @JvmStatic
        fun setUserinfo(prefs: SharedPreferences, index: Int, header: String?) {
            if (header.isNullOrEmpty()) {
                prefs.edit().remove("sub_" + index + "_userinfo").apply()
            } else {
                prefs.edit().putString("sub_" + index + "_userinfo", header).apply()
            }
        }

        /** 取第 index 条订阅记下的 subscription-userinfo 头（没有返回 null）。 */
        @JvmStatic
        fun userinfo(prefs: SharedPreferences, index: Int): String? {
            return prefs.getString("sub_" + index + "_userinfo", null)
        }

        /** 第 index 条订阅的节点数（读它自己的文件，文件坏了按 0 算）。 */
        @JvmStatic
        fun countProxies(filesDir: File, index: Int): Int {
            return parseFile(File(filesDir, "sub_$index.yaml")).size
        }

        /** 第 index 条订阅的节点列表（读它自己的文件；扫码节点合并时用）。 */
        @JvmStatic
        fun proxiesAt(filesDir: File, index: Int): List<Map<String, Any?>> {
            return parseFile(File(filesDir, "sub_$index.yaml"))
        }

        /** 第 index 条订阅文件的最后修改时间（上次更新时间，没有文件返回 0）。 */
        @JvmStatic
        fun lastModified(filesDir: File, index: Int): Long {
            val f = File(filesDir, "sub_$index.yaml")
            return if (f.exists()) f.lastModified() else 0L
        }

        /** 当前订阅改了地址时同步更新（主界面导入时调用）。 */
        @JvmStatic
        fun setCurrentUrl(prefs: SharedPreferences, url: String?) {
            val cur = prefs.getInt("sub_current", -1)
            val e = prefs.edit().putString("sub_url", url)
            if (cur >= 0) e.putString("sub_" + cur + "_url", url)
            e.apply()
        }

        /** 读当前要显示的节点：聚合开时拼所有订阅去重，否则只读当前订阅。 */
        @JvmStatic
        fun loadProxies(prefs: SharedPreferences, filesDir: File): List<Map<String, Any?>> {
            val all = ArrayList<List<Map<String, Any?>>>()
            if (isAggregate(prefs)) {
                val count = prefs.getInt("sub_count", 0)
                for (i in 0 until count) {
                    all.add(parseFile(File(filesDir, "sub_$i.yaml")))
                }
                val m = SubMerge.merge(all)
                return m.proxies
            }
            all.add(parseFile(File(filesDir, "sub.yaml")))
            return all[0]
        }

        /** 聚合时去掉的重名节点数（只在聚合开时有意义）。 */
        @JvmStatic
        fun aggregateDupCount(prefs: SharedPreferences, filesDir: File): Int {
            if (!isAggregate(prefs)) return 0
            val all = ArrayList<List<Map<String, Any?>>>()
            val count = prefs.getInt("sub_count", 0)
            for (i in 0 until count) {
                all.add(parseFile(File(filesDir, "sub_$i.yaml")))
            }
            return SubMerge.merge(all).dupCount
        }

        /** 从订阅地址推一个默认名：取域名（去 www.），取不到叫“订阅 N”。 */
        @JvmStatic
        fun nameForUrl(url: String?, n: Int): String {
            if (url != null) {
                try {
                    var host = URL(url).host
                    if (!host.isNullOrEmpty()) {
                        if (host.startsWith("www.")) host = host.substring(4)
                        return host
                    }
                } catch (ignored: Exception) {
                }
            }
            return "订阅 $n"
        }

        private fun parseFile(f: File): List<Map<String, Any?>> {
            try {
                if (!f.exists()) return ArrayList()
                FileInputStream(f).use { fis ->
                    val buf = ByteArray(f.length().toInt())
                    var read = 0
                    while (read < buf.size) {
                        val n = fis.read(buf, read, buf.size - read)
                        if (n < 0) break
                        read += n
                    }
                    return SubParser.parseProxies(String(buf, 0, read, Charsets.UTF_8))
                }
            } catch (e: Exception) {
                return ArrayList()
            }
        }

        private fun writeFile(f: File, content: String) {
            try {
                FileOutputStream(f).use { fos ->
                    fos.write(content.toByteArray(Charsets.UTF_8))
                }
            } catch (ignored: Exception) {
            }
        }

        private fun copyFile(src: File, dst: File) {
            try {
                FileInputStream(src).use { input ->
                    FileOutputStream(dst).use { out ->
                        val buf = ByteArray(8192)
                        var n: Int
                        while (input.read(buf).also { n = it } != -1) out.write(buf, 0, n)
                    }
                }
            } catch (ignored: Exception) {
            }
        }
    }
}
