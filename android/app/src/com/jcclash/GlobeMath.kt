package com.jcclash

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 3D 地球选节点（v2.3.4 追加⑬）——数据层。
 *
 * ⚠️ 效果图门控：用户让先看效果图。视觉实现（地球 View、
 * 拖动旋转、点节点切换）等效果图通过再动手；这里只做数据层：
 * 节点按国家码取经纬度 → 3D 球面坐标 → 正交投影到 2D，
 * 保证效果图一通过就能直接接上去画。
 *
 * 性能注意：默认轻量、可关；V20 老机器上别卡——投影是纯数学，
 * 没有 GL、没有贴图，画一帧只是几十个点的三角函数；开关在
 * prefs（globe_enabled，默认关），关了不算、不画。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class GlobeMath private constructor() {

    /** 球面上一个节点：3D 坐标 + 投影后的 2D 坐标 + 在不在正面。 */
    class Projected(
        /** 3D 坐标（球心为原点，半径为 1）。 */
        @JvmField val x: Double,
        @JvmField val y: Double,
        @JvmField val z: Double,
        /** 投影后的 2D 坐标（-1–1）。 */
        @JvmField val px: Double,
        @JvmField val py: Double,
        /** z > 0：在地球正面，看得见；反之在背面。 */
        @JvmField val front: Boolean
    )

    companion object {
        /** prefs 开关：3D 地球默认关（轻量优先）。 */
        const val PREF_ENABLED = "globe_enabled"

        /** 常见国家/地区的经纬度（纬度, 经度）。 */
        private val LAT_LON = mapOf(
            "US" to Pair(39.0, -98.0),
            "JP" to Pair(36.0, 138.0),
            "SG" to Pair(1.35, 103.8),
            "HK" to Pair(22.3, 114.2),
            "TW" to Pair(23.7, 121.0),
            "GB" to Pair(54.0, -2.0),
            "DE" to Pair(51.0, 10.0),
            "FR" to Pair(46.0, 2.0),
            "KR" to Pair(36.5, 128.0),
            "CA" to Pair(56.0, -106.0),
            "AU" to Pair(-25.0, 133.0),
            "NL" to Pair(52.0, 5.0),
            "RU" to Pair(60.0, 90.0),
            "IN" to Pair(21.0, 78.0),
            "BR" to Pair(-10.0, -52.0),
            "CN" to Pair(35.0, 105.0),
            "MY" to Pair(4.0, 102.0),
            "TH" to Pair(15.0, 101.0),
            "VN" to Pair(14.0, 108.0),
            "TR" to Pair(39.0, 35.0)
        )

        /** 国家码 → 经纬度，没有的返回 null（画的时候跳过）。 */
        @JvmStatic
        fun latLonFor(countryCode: String?): Pair<Double, Double>? {
            if (countryCode.isNullOrBlank()) return null
            return LAT_LON[countryCode.uppercase()]
        }

        /**
         * 经纬度 → 单位球面 3D 坐标：
         * x = cosφ·sinλ，y = sinφ，z = cosφ·cosλ
         * （φ 纬度、λ 经度，角度转弧度）。
         */
        @JvmStatic
        fun toXyz(latDeg: Double, lonDeg: Double): Triple<Double, Double, Double> {
            val lat = latDeg * PI / 180.0
            val lon = lonDeg * PI / 180.0
            val x = cos(lat) * sin(lon)
            val y = sin(lat)
            val z = cos(lat) * cos(lon)
            return Triple(x, y, z)
        }

        /** 绕 Y 轴旋转（拖动地球左右转），角度制。 */
        @JvmStatic
        fun rotateY(x: Double, y: Double, z: Double, deg: Double): Triple<Double, Double, Double> {
            val r = deg * PI / 180.0
            val c = cos(r)
            val s = sin(r)
            return Triple(x * c + z * s, y, -x * s + z * c)
        }

        /**
         * 正交投影：3D 点 → 2D（只取 x、y；z 决定正反面）。
         * rotYDeg 是当前旋转角（拖动时变）。
         */
        @JvmStatic
        fun project(latDeg: Double, lonDeg: Double, rotYDeg: Double): Projected {
            val (x, y, z) = toXyz(latDeg, lonDeg)
            val (rx, ry, rz) = rotateY(x, y, z, rotYDeg)
            return Projected(rx, ry, rz, rx, ry, rz > 0)
        }

        /** 两点在球面上的距离（0–2，越大越远；画连线/排序用）。 */
        @JvmStatic
        fun chordDistance(
            a: Triple<Double, Double, Double>,
            b: Triple<Double, Double, Double>
        ): Double {
            val dx = a.first - b.first
            val dy = a.second - b.second
            val dz = a.third - b.third
            return sqrt(dx * dx + dy * dy + dz * dz)
        }
    }
}
