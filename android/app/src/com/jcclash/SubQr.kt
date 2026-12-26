package com.jcclash

/**
 * 订阅分享成二维码（v2.3.4 追加⑤）：整个订阅生成二维码。
 *
 * 与“扫码分享单个节点”（第 11 项，单节点 URI 二维码）区分开：
 * 这里分享的是整条订阅链接——对方扫码后直接拿到订阅地址，
 * 导进客户端就能用全部节点。
 *
 * 安全注意：订阅链接里可能带 token（完整订阅链接本身就是凭证），
 * 只在用户主动点“分享”时生成，当面扫码，不上传、不存盘；
 * 链接太长、二维码放不下时明确报错，不截断生成残码。
 *
 * 纯 Kotlin（二维码矩阵在 QrScan.encode 里），可在 JVM 上单测。
 */
class SubQr private constructor() {
    companion object {
        /** 二维码内容上限（保守值；QR 40-L 约 2953 字节，留余量）。 */
        const val MAX_CONTENT_BYTES = 1500

        /** 校验订阅链接：返回中文错误，null 表示可用。 */
        @JvmStatic
        fun validateSubUrl(url: String?): String? {
            if (url.isNullOrBlank()) return "没有订阅链接"
            val u = url.trim()
            if (!u.startsWith("http://") && !u.startsWith("https://")) {
                return "订阅链接必须是 http(s) 开头"
            }
            val bytes = u.toByteArray(Charsets.UTF_8).size
            if (bytes > MAX_CONTENT_BYTES) {
                return "订阅链接太长（$bytes 字节），二维码放不下，换短链接再分享"
            }
            return null
        }

        /** 生成二维码的内容（就是订阅链接本身，不加包装）。 */
        @JvmStatic
        fun payloadFor(url: String?): String? {
            if (validateSubUrl(url) != null) return null
            return url!!.trim()
        }

        /** 二维码矩阵转行主序布尔数组（供界面画 Bitmap；true = 黑块）。 */
        @JvmStatic
        fun matrixToRows(matrix: BooleanArray, size: Int): BooleanArray {
            return matrix
        }
    }
}
