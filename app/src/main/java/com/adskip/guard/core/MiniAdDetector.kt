package com.adskip.guard.core

import android.graphics.Bitmap

/**
 * 微信小程序「封面广告」识别（基于无障碍截图，纯内存像素分析，不保存、不上传）。
 *
 * 背景：微信 8.0.8x 起主界面 / 小程序页面不再向无障碍服务暴露控件节点（节点树只剩一个空壳根节点），
 * 传统的“遍历节点文字 → 点跳过”路径在微信里完全拿不到东西。但小程序启动时的封面广告
 * 顶部固定有一条胶囊样式的操作条：「广告 ⌄ | 跳过 | N秒」（白色文字、深色半透明底），
 * 位置和排版都是固定的 dp 尺寸。因此这里对无障碍截图顶部区域做像素分析：
 *   1. 按 dp 裁出顶部条所在区域（与屏幕密度无关）；
 *   2. 提取“白字”像素（高亮度、低饱和）；
 *   3. 按列投影聚成文字簇，合并同一词内的小间隙；
 *   4. 校验「广告」「跳过」「倒计时」三段文字簇同时存在且位置符合固定版式；
 *   5. 返回「跳过」两字的中心坐标，交给无障碍手势点击。
 *
 * 只有同时满足“位置 + 三段文字”才会命中，普通小程序页面（标题、图片上的白字等）不会误判。
 */
object MiniAdDetector {

    /** 命中结果：点击坐标（截图像素坐标） */
    data class Hit(val x: Int, val y: Int)

    // 以下均为 dp，基准：1080P / density=3.0 下实测：
    //   胶囊约 x 13~127dp、y 47~80dp；文字 y 约 53~72dp；
    //   「广告」中心≈38dp、「跳过」中心≈99dp、「N秒」中心≈148dp
    private const val ROI_X0_DP = 8f
    private const val ROI_X1_DP = 184f
    private const val ROI_Y0_DP = 40f
    private const val ROI_Y1_DP = 86f

    private const val LABEL_CX_MIN = 26f
    private const val LABEL_CX_MAX = 50f
    private const val LABEL_W_MIN = 12f
    private const val LABEL_W_MAX = 44f

    private const val SKIP_CX_MIN = 86f
    private const val SKIP_CX_MAX = 114f
    private const val SKIP_W_MIN = 14f
    private const val SKIP_W_MAX = 44f

    private const val COUNT_CX_MIN = 126f
    private const val COUNT_CX_MAX = 180f

    private const val TEXT_CY_MIN = 50f
    private const val TEXT_CY_MAX = 78f

    /** 以 3x 密度为基准的白字像素数范围（按密度平方缩放） */
    private const val BRIGHT_MIN_BASE = 700f
    private const val BRIGHT_MAX_BASE = 6500f

    /** 逐列统计时，一列至少有这么多白字像素才算“有笔画” */
    private const val MIN_COL_PIXELS = 2

    private class Cluster(
        val a: Int,          // ROI 内起始列（含）
        val b: Int,          // ROI 内结束列（含）
        val cxDp: Float,
        val cyDp: Float,
        val wDp: Float
    )

    fun detect(bitmap: Bitmap, density: Float): Hit? {
        if (density <= 0f || bitmap.width <= 0 || bitmap.height <= 0) return null
        val w = bitmap.width
        val h = bitmap.height
        val x0 = (ROI_X0_DP * density).toInt().coerceIn(0, w - 1)
        val x1 = (ROI_X1_DP * density).toInt().coerceIn(x0 + 1, w)
        val y0 = (ROI_Y0_DP * density).toInt().coerceIn(0, h - 1)
        val y1 = (ROI_Y1_DP * density).toInt().coerceIn(y0 + 1, h)
        val rw = x1 - x0
        val rh = y1 - y0
        if (rw < 8 || rh < 8) return null

        val pixels = IntArray(rw * rh)
        try {
            bitmap.getPixels(pixels, 0, rw, x0, y0, rw, rh)
        } catch (_: Throwable) {
            return null
        }

        val bright = BooleanArray(rw * rh)
        var total = 0
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val mx = maxOf(r, g, b)
            val mn = minOf(r, g, b)
            if (mx - mn > 60) continue
            val lum = 0.299f * r + 0.587f * g + 0.114f * b
            if (lum >= 195f) {
                bright[i] = true
                total++
            }
        }
        val k = (density / 3f) * (density / 3f)
        if (total < BRIGHT_MIN_BASE * k || total > BRIGHT_MAX_BASE * k) return null

        // 列投影
        val colCnt = IntArray(rw)
        for (y in 0 until rh) {
            val base = y * rw
            for (x in 0 until rw) {
                if (bright[base + x]) colCnt[x]++
            }
        }
        val gap = (2f * density).toInt().coerceAtLeast(1)
        val clusters = ArrayList<Cluster>(8)
        var start = -1
        var prev = -1
        var x = 0
        while (x < rw) {
            if (colCnt[x] >= MIN_COL_PIXELS) {
                if (start < 0) {
                    start = x
                    prev = x
                } else if (x - prev - 1 <= gap) {
                    prev = x
                } else {
                    addCluster(clusters, bright, rw, rh, start, prev, x0, y0, density)
                    start = x
                    prev = x
                }
            }
            x++
        }
        if (start >= 0) addCluster(clusters, bright, rw, rh, start, prev, x0, y0, density)

        var labelOk = false
        var countOk = false
        var skip: Cluster? = null
        for (c in clusters) {
            if (c.cyDp < TEXT_CY_MIN || c.cyDp > TEXT_CY_MAX) continue
            if (c.cxDp in LABEL_CX_MIN..LABEL_CX_MAX && c.wDp in LABEL_W_MIN..LABEL_W_MAX) labelOk = true
            if (c.cxDp in SKIP_CX_MIN..SKIP_CX_MAX && c.wDp in SKIP_W_MIN..SKIP_W_MAX) {
                if (skip == null || c.wDp > skip.wDp) skip = c
            }
            if (c.cxDp in COUNT_CX_MIN..COUNT_CX_MAX && c.wDp <= 60f) countOk = true
        }
        if (!labelOk || !countOk || skip == null) return null

        val hitX = x0 + (skip.a + skip.b) / 2
        // cyDp 已经是从整张截图顶部算起的 dp 坐标（addCluster 里加过 y0）
        val hitY = (skip.cyDp * density).toInt()
        return Hit(hitX, hitY)
    }

    private fun addCluster(
        out: MutableList<Cluster>,
        bright: BooleanArray,
        rw: Int,
        rh: Int,
        a: Int,
        b: Int,
        x0: Int,
        y0: Int,
        density: Float
    ) {
        var top = -1
        var bottom = -1
        for (y in 0 until rh) {
            val base = y * rw
            var cnt = 0
            for (xx in a..b) {
                if (bright[base + xx]) {
                    cnt++
                    if (cnt >= MIN_COL_PIXELS) break
                }
            }
            if (cnt >= MIN_COL_PIXELS) {
                if (top < 0) top = y
                bottom = y
            }
        }
        if (top < 0) return
        val cxDp = (x0 + (a + b) / 2f) / density
        val cyDp = (y0 + (top + bottom) / 2f) / density
        val wDp = (b - a + 1) / density
        out.add(Cluster(a, b, cxDp, cyDp, wDp))
    }
}
