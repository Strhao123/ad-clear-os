package com.adskip.guard.core

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * 无障碍节点识别层：
 *  - 在指定包名的所有应用窗口里遍历节点树
 *  - 对“可能是跳过/关闭广告控件”的节点打分，取分数最高且达到阈值的节点
 *  - 提供节点树抓取，便于为新 App 补充适配规则
 *
 * 性能要点：遍历改为迭代 BFS + 找到强候选（分数 ≥ EARLY_STOP_SCORE）立刻停止。
 * AccessibilityNodeInfo.getChild() 每次都是一次跨进程调用，目标 App 冷启动主线程繁忙时
 * 单次可能阻塞几十到几百毫秒；遍历整棵 200+ 节点的树可能卡住 1~3 秒。
 * 而跳过按钮通常在树的上层/前部，早停能把扫描耗时降一个数量级。
 */
object AdDetector {

    /** 命中阈值：低于该分数一律不点，宁可不跳过也不误点 */
    const val SCORE_THRESHOLD = 5

    /** 达到该分数即可认定找到可用跳过控件，停止继续遍历（如 “跳过”+右上+可点击/短文本） */
    private const val EARLY_STOP_SCORE = 8

    data class Hit(
        val text: String,
        val score: Int,
        /** 跳过控件自身的屏幕坐标区域；手势兜底点击取它的中心 */
        val bounds: Rect,
        /** 可直接 ACTION_CLICK 的目标；为 null 时改用手势点击跳过控件中心 */
        val clickableNode: AccessibilityNodeInfo?,
        /** 是否带明确的“跳过”词（用于点击后复验是不是点掉了真正的跳过按钮） */
        val hasSkipWord: Boolean = false,
        /** 是否是“纯倒计时”样式的跳过按钮（右上/右下角，无“跳过”字样；如 B 站部分开屏广告） */
        val countdownButton: Boolean = false,
        /** 纯倒计时按钮当前显示的秒数（仅 countdownButton=true 时有意义，未解析出为 -1） */
        val countdownValue: Int = -1
    )

    /** 明确的“跳过”词根 */
    private val SKIP_WORDS = listOf("跳过", "跳過", "skip", "关闭广告", "關閉廣告", "关闭开屏", "跳过开屏")

    /** 只有在页面出现广告标识、且位于右上角边角或本身可点击时才当作关闭按钮的短文本（去掉易误伤的单字母 x） */
    private val CLOSE_TEXTS = listOf("关闭", "關閉", "×", "✕", "✖", "close")

    /**
     * 明确的广告标识词。已剔除“推广”“开屏”这类正常页面常见词（“推广”链接、“开屏”设置项），
     * 否则任何带 × / 关闭 按钮的普通弹窗都会因 marker=true 被误点。
     */
    private val AD_MARKER_WORDS = listOf("广告", "廣告", "赞助", "贊助", "广告推广", "廣告推廣", "开屏广告", "sponsored", "advertisement")

    /** 纯倒计时：5 / 5s / 5秒 / 跳过5s / 跳过 5 / 5s 跳过 */
    private val COUNTDOWN = Regex("^\\s*(?:跳过|跳過|skip)?\\s*\\d{1,2}\\s*(?:s|S|秒)?\\s*(?:跳过|跳過|skip)?\\s*$")

    /** 从倒计时文本里取秒数：跳过 12 → 12，5s → 5 */
    private val COUNTDOWN_NUMBER = Regex("\\d{1,2}")

    /**
     * 纯数字倒计时（不带“跳过”字样）允许的最大秒数。
     * 开屏广告倒计时不会超过 30 秒；更大的数字（价格 35、68、评分 49 等）直接排除，
     * 避免把内容页角落里的普通数字当倒计时按钮（闲鱼搜索页点“35”、美团点“68”、建行点“49”）。
     */
    private const val MAX_BARE_COUNTDOWN_VALUE = 30

    /**
     * 跳过按钮的 resource-id 特征：部分开屏广告（如百度网盘使用的广告 SDK）把“跳过”做成图标/自绘控件，
     * 节点没有可读文字，但 id 仍可暴露（无障碍配置已开启 flagReportViewIds）。
     * 仅在"可点击 + 位于右上角（或有广告标识的右下角）"时才认可，避免误点媒体播放器的上一首/下一首等控件。
     */
    private val SKIP_ID_HINTS = listOf(
        "splash_skip", "splashskip", "skip_btn", "skipbtn", "skip_button",
        "skip_view", "skip_layout", "skip_text", "skip_container", "skipbutton",
        "skip_ad", "skipad", "ad_skip"
    )

    /** 媒体控制类 id 一律排除 */
    private val SKIP_ID_EXCLUDES = listOf("next", "prev", "forward", "back", "previous")

    private const val MAX_NODES = 1500
    private const val MAX_DEPTH = 32

    private data class Item(
        val node: AccessibilityNodeInfo,
        val clickableAncestor: AccessibilityNodeInfo?,
        val depth: Int,
        /** 祖先节点是否为可编辑输入控件（EditText 等）：输入框内/内的文字绝不作为候选 */
        val inEditable: Boolean = false
    )

    private class Eval(val score: Int, val detail: String, val hit: Hit?)

    private fun nodeText(node: AccessibilityNodeInfo): String {
        val t = node.text?.toString()?.trim().orEmpty()
        val d = node.contentDescription?.toString()?.trim().orEmpty()
        return when {
            t.isEmpty() -> d
            d.isEmpty() -> t
            else -> "$t $d"
        }.trim()
    }

    private fun isAdMarker(text: String): Boolean {
        val t = text.trim().lowercase()
        if (t.isEmpty()) return false
        if (t == "ad" || t == "ads" || t == "广告" || t == "廣告") return true
        // 广告标识只认短标签：长句里恰好含“广告”二字（如“小程序跳过广告设置”）不能当广告标识，
        // 否则整页的「关闭 / × / 纯倒计时」弱候选都会被它带偏
        return AD_MARKER_WORDS.any { w ->
            if (w.all { it.code < 128 }) {
                t.length <= 24 && containsAsciiWord(t, w)
            } else {
                t.length <= 6 && t.contains(w)
            }
        }
    }

    /** 去掉空白后比较；标点/符号统一当作分隔符 */
    private val WHITESPACE = Regex("\\s+")
    private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")
    private val COUNTDOWN_TOKEN = Regex("^(?:\\d{1,2}(?:\\.\\d)?)(?:s|秒)?$")
    private val AD_LABEL_TOKENS = setOf("广告", "廣告", "此广告", "本广告", "该广告", "ad", "ads")

    /**
     * “跳过”按钮标签校验：只接受“纯跳过标签”，不接受长句里带“跳过”二字。
     * 例：跳过 / 跳过5 / 跳过5秒 / 5秒跳过 / 5s 跳过 / 跳过广告 / 跳过开屏广告 / Skip / Skip Ad → true
     *     小程序跳过广告设置 / 搜索, 小程序跳过广告设置 / 已跳过本章 → false
     * 长句误判曾导致小红书搜索页的搜索词被当成跳过按钮反复乱点。
     */
    private fun isSkipLabel(text: String, skipWords: List<String>): Boolean {
        val compact = text.trim().lowercase().replace(WHITESPACE, "")
        if (compact.isEmpty() || compact.length > 14) return false
        for (w in skipWords) {
            val kw = w.trim().lowercase().replace(WHITESPACE, "")
            if (kw.isEmpty()) continue
            var from = 0
            while (true) {
                val idx = compact.indexOf(kw, from)
                if (idx < 0) break
                val before = compact.substring(0, idx)
                val after = compact.substring(idx + kw.length)
                if (isLabelFiller(before) && isLabelFiller(after)) return true
                from = idx + 1
            }
        }
        return false
    }

    /** 跳过词前后允许出现的填充：倒计时、广告类词（可粘连），如「5」「5秒」「广告」「广告5」「5秒广告」 */
    private fun isLabelFiller(part: String): Boolean {
        if (part.isEmpty()) return true
        for (tok in part.split(NON_WORD)) {
            if (tok.isEmpty()) continue
            if (COUNTDOWN_TOKEN.matches(tok) || AD_LABEL_TOKENS.contains(tok)) continue
            var ok = false
            for (ad in AD_LABEL_TOKENS) {
                if (tok.startsWith(ad) && COUNTDOWN_TOKEN.matches(tok.substring(ad.length))) {
                    ok = true
                    break
                }
                if (tok.endsWith(ad) && COUNTDOWN_TOKEN.matches(tok.substring(0, tok.length - ad.length))) {
                    ok = true
                    break
                }
            }
            if (!ok) return false
        }
        return true
    }

    /** 跳过标签判定：节点文字与描述分别校验，避免“文字是跳过、描述另有说明”时被合并串连误伤 */
    private fun nodeSkipLabel(node: AccessibilityNodeInfo, combined: String, skipWords: List<String>): Boolean {
        val raw = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        return isSkipLabel(raw, skipWords) || isSkipLabel(desc, skipWords) || isSkipLabel(combined, skipWords)
    }

    private fun nodeCountdown(node: AccessibilityNodeInfo, combined: String): Boolean {
        if (COUNTDOWN.matches(combined)) return true
        val raw = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        return COUNTDOWN.matches(raw) || COUNTDOWN.matches(desc)
    }

    private fun countdownValue(text: String): Int {
        val m = COUNTDOWN_NUMBER.find(text) ?: return -1
        return m.value.toIntOrNull() ?: -1
    }

    private fun nodeAdMarker(node: AccessibilityNodeInfo, combined: String): Boolean {
        val raw = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        return isAdMarker(combined) || isAdMarker(raw) || isAdMarker(desc)
    }

    private fun containsAsciiWord(lower: String, word: String): Boolean {
        var from = 0
        while (true) {
            val idx = lower.indexOf(word, from)
            if (idx < 0) return false
            val beforeOk = idx == 0 || !lower[idx - 1].isLetterOrDigit()
            val end = idx + word.length
            val afterOk = end >= lower.length || !lower[end].isLetterOrDigit()
            if (beforeOk && afterOk) return true
            from = idx + 1
        }
    }

    private fun nodeViewId(node: AccessibilityNodeInfo): String? =
        try {
            node.viewIdResourceName
        } catch (_: Exception) {
            null
        }

    /**
     * 是否是输入控件或其后代：EditText / 自动补全框 / 任意 isEditable 节点。
     * 用户输入的文字（如搜索框里输入“跳过”）会原样变成无障碍节点的 text，
     * 绝不能把输入框里的内容当成“跳过”按钮点击。
     */
    private fun isEditableNode(node: AccessibilityNodeInfo): Boolean {
        return try {
            if (node.isEditable) return true
            val cn = node.className?.toString()?.lowercase().orEmpty()
            cn.contains("edittext") || cn.contains("autocompletetextview")
        } catch (_: Exception) {
            false
        }
    }

    /** id 是否像“跳过”按钮（只取斜杠后的短名，排除上一首/下一首等媒体控制 id） */
    private fun isSkipId(rawId: String?): Boolean {
        if (rawId.isNullOrEmpty()) return false
        val id = rawId.substringAfterLast('/').lowercase()
        if (id.isEmpty()) return false
        if (SKIP_ID_EXCLUDES.any { id.contains(it) }) return false
        return SKIP_ID_HINTS.any { id.contains(it) }
    }

    /**
     * 节点回收：API 33 起 recycle() 已是空操作；29~32 上不回收会累积节点池/finalizer 压力。
     * [keep] 是需要留给调用方点击的目标节点（Hit.clickableNode），绝不能回收。
     */
    @Suppress("DEPRECATION")
    private fun recycleNodes(nodes: List<AccessibilityNodeInfo>, keep: AccessibilityNodeInfo?) {
        if (Build.VERSION.SDK_INT >= 33) return
        for (n in nodes) {
            if (n === keep) continue
            try {
                n.recycle()
            } catch (_: Throwable) {
            }
        }
    }

    data class ScanResult(val hit: Hit?, val note: String, val debug: String = "")

    fun findSkipTarget(service: AccessibilityService, ownerPkg: String): Hit? =
        scan(service, ownerPkg).hit

    /**
     * 扫描并返回命中结果；[ScanResult.note] 记录得分最高的几个候选及各项加分 / 排除原因，
     * 即使没有命中也能看出“差在哪一项”，用于适配新 App。
     */
    fun scan(service: AccessibilityService, ownerPkg: String): ScanResult {
        val metrics = service.resources.displayMetrics
        val sw = metrics.widthPixels.toLong()
        val sh = metrics.heightPixels.toLong()
        if (sw <= 0 || sh <= 0) return ScanResult(null, "")
        val screenArea = sw * sh

        val extra = try {
            RuleStore.get(service).current.extraKeywords.map { it.lowercase() }.filter { it.isNotBlank() }
        } catch (e: Exception) {
            emptyList()
        }
        val skipWords = SKIP_WORDS + extra

        var best: Hit? = null
        val notes = ArrayList<Triple<Int, String, String>>()
        var markerAny = false
        /** 广告标识是否出现在屏幕顶部区域（用于右下角纯倒计时弱候选的额外证据） */
        var markerTop = false
        var rootCount = 0
        var nodeCount = 0
        var visibleCount = 0
        // 纯倒计时 / 纯关闭文本：遇到时若还没看到“广告”标识，先暂存；遍历中之后看到标识再回头评估
        val deferred = ArrayList<Item>()

        val queue = ArrayDeque<Item>()
        // 记录本棵树里取到的所有节点，结束后（API<33）统一回收；Hit.clickableNode 除外
        val allNodes = ArrayList<AccessibilityNodeInfo>()
        for (root in collectRoots(service, ownerPkg)) {
            rootCount++
            allNodes.add(root)
            queue.addLast(Item(root, null, 0))
        }

        loop@ while (queue.isNotEmpty() && nodeCount < MAX_NODES) {
            val item = queue.removeFirst()
            if (item.depth > MAX_DEPTH) continue
            nodeCount++
            val node = item.node
            val visible = try {
                node.isVisibleToUser
            } catch (_: Exception) {
                false
            }
            if (visible) visibleCount++
            val text = nodeText(node)
            // 输入控件内的文字是用户输入内容（比如搜索词“跳过”），既不参与广告标识判定，也不参与跳过候选判定
            val nodeEditable = item.inEditable || isEditableNode(node)
            if (!nodeEditable && nodeAdMarker(node, text)) {
                markerAny = true
                if (!markerTop) {
                    val mb = Rect()
                    val mbOk = try {
                        node.getBoundsInScreen(mb)
                        !mb.isEmpty
                    } catch (_: Exception) {
                        false
                    }
                    if (mbOk && mb.top < sh * 0.35) markerTop = true
                }
            }

            if (visible && !nodeEditable) {
                val shortText = text.length <= 16
                val lower = text.lowercase()
                val labelSkip = shortText && text.isNotEmpty() && nodeSkipLabel(node, text, skipWords)
                // 文字读不到但 resource-id 像跳过按钮（自绘/图标型跳过）也算跳过类候选；
                // evaluate 中还有“可点击 + 边角位置”的额外门槛，防止普通控件带 skip 字样被误点
                val idSkip = shortText && !labelSkip && isSkipId(nodeViewId(node))
                val hasSkipWord = labelSkip || idSkip
                val isCountdown = shortText && text.isNotEmpty() && nodeCountdown(node, text)
                val isCloseText = shortText && text.isNotEmpty() && CLOSE_TEXTS.any { lower == it }
                val isCloseOnly = markerAny && isCloseText

                if (!markerAny && !hasSkipWord && (isCountdown || isCloseText)) {
                    deferred.add(item)
                } else if (hasSkipWord || isCountdown || isCloseOnly) {
                    val ev = evaluate(
                        node, item.clickableAncestor, text, hasSkipWord, isCountdown,
                        markerAny, markerTop, sw, sh, screenArea, idSkipOnly = idSkip
                    )
                    if (ev.detail.isNotEmpty()) notes.add(Triple(ev.score, text, ev.detail))
                    if (ev.hit != null && (best == null || ev.score > best.score)) {
                        best = ev.hit
                        if (ev.score >= EARLY_STOP_SCORE) break@loop
                    }
                }
            }

            val nextClickable = if (node.isClickable) node else item.clickableAncestor
            val childCount = try {
                node.childCount
            } catch (_: Exception) {
                0
            }
            if (item.depth + 1 <= MAX_DEPTH) {
                for (i in 0 until childCount) {
                    if (nodeCount + queue.size >= MAX_NODES) break
                    val child = try {
                        node.getChild(i)
                    } catch (_: Exception) {
                        null
                    } ?: continue
                    allNodes.add(child)
                    queue.addLast(Item(child, nextClickable, item.depth + 1, nodeEditable))
                }
            }
        }

        // 兜底重评：页面上确实出现了“广告”标识时，把之前暂存的倒计时/关闭文本重新打分
        if (markerAny && deferred.isNotEmpty()) {
            for (item in deferred) {
                val text = nodeText(item.node)
                if (text.isEmpty() || text.length > 16) continue
                val lower = text.lowercase()
                val hasSkipWord = nodeSkipLabel(item.node, text, skipWords)
                val isCountdown = nodeCountdown(item.node, text)
                val isCloseOnly = CLOSE_TEXTS.any { lower == it }
                if (!hasSkipWord && !isCountdown && !isCloseOnly) continue
                val ev = evaluate(
                    item.node, item.clickableAncestor, text, hasSkipWord, isCountdown,
                    true, markerTop, sw, sh, screenArea, idSkipOnly = false
                )
                if (ev.detail.isNotEmpty()) notes.add(Triple(ev.score, text, ev.detail))
                if (ev.hit != null && (best == null || ev.score > best.score)) best = ev.hit
            }
        }

        val note = if (notes.isEmpty() && !markerAny) "" else {
            val sb = StringBuilder()
            if (markerAny) sb.append("有广告标识; ")
            notes.sortedByDescending { it.first }.take(3).forEach {
                sb.append("候选'${it.second}'[${it.third}] ")
            }
            sb.toString().trim()
        }
        val debug = "win=$rootCount nodes=$nodeCount visible=$visibleCount"
        val result = ScanResult(best, note, debug)
        recycleNodes(allNodes, best?.clickableNode)
        return result
    }

    /** 给单个候选节点打分；命中且达阈值时产出 [Hit] */
    private fun evaluate(
        node: AccessibilityNodeInfo,
        clickableAncestor: AccessibilityNodeInfo?,
        text: String,
        hasSkipWord: Boolean,
        isCountdown: Boolean,
        adMarker: Boolean,
        markerTop: Boolean,
        sw: Long,
        sh: Long,
        screenArea: Long,
        idSkipOnly: Boolean = false
    ): Eval {
        val bounds = Rect()
        try {
            node.getBoundsInScreen(bounds)
        } catch (_: Exception) {
            return Eval(0, "", null)
        }
        if (bounds.isEmpty) return Eval(0, "", null)

        // 整屏区域（广告容器 / 全屏可点击跳转区）绝不点击
        val nodeArea = bounds.width().toLong() * bounds.height()
        if (nodeArea >= screenArea * 0.8) return Eval(0, "节点面积≥屏幕80%，疑似全屏跳转区，被排除", null)

        val topRight = bounds.right >= (sw * 0.55).toInt() && bounds.top <= (sh * 0.30).toInt()
        // 更严格的右上“边角”区域：用于不带“跳过”词、证据较弱的候选（纯倒计时数字、关闭按钮）
        val topRightCorner = bounds.left >= (sw * 0.70).toInt() && bounds.top <= (sh * 0.22).toInt()
        // 右下角：B 站等开屏广告把跳过/倒计时按钮放在右下角（实测 [788,2160][1032,2282]，约占 0.73W~0.96W、0.92H~0.97H）
        val bottomRightCorner = bounds.left >= (sw * 0.62).toInt() && bounds.top >= (sh * 0.72).toInt()

        // 先算可点击目标（门槛判断要用）：优先自身，其次最近的可点击祖先；祖先若覆盖整屏则放弃（防全屏点击跳转）
        var clickTarget: AccessibilityNodeInfo? = null
        if (node.isClickable) {
            clickTarget = node
        } else if (clickableAncestor != null) {
            val ab = Rect()
            try {
                clickableAncestor.getBoundsInScreen(ab)
            } catch (_: Exception) {
                ab.setEmpty()
            }
            val aArea = ab.width().toLong() * ab.height()
            if (!ab.isEmpty && aArea < screenArea * 0.8) clickTarget = clickableAncestor
        }

        // 仅靠 resource-id 识别的跳过控件（文字为空/不可读）：证据最弱，必须“自身/祖先可点击 +
        // 位于右上角，或页面有广告标识且位于右下角”，与“纯倒计时”同等严格，避免误点普通带 skip 的控件
        if (idSkipOnly) {
            if (clickTarget == null) return Eval(0, "id含跳过但不可点击，忽略", null)
            if (!(topRightCorner || (adMarker && bottomRightCorner))) {
                return Eval(0, "id含跳过但不在右上角（或缺乏广告证据），忽略", null)
            }
        }

        // 带“跳过”字样的候选必须是“像跳过按钮的控件”：
        //  - 普通文本（正文、聊天消息、商品标题、搜索历史词）不可点击或不在跳过区域 → 不认；
        //  - 输入框/搜索栏/列表行/通栏按钮：可点击目标过宽或过高 → 不认（例如闲鱼搜索栏里显示搜索词“跳过”）；
        //  - 必须在跳过按钮常见位置：右上区域，或屏幕底部区域（B 站等把跳过放在右下/底部）。
        //  - 例外：不可点击的纯文本只有在右上边角（topRightCorner）才勉强认可，兼容个别自绘广告的 TextView 跳过。
        if (hasSkipWord && !idSkipOnly) {
            if (clickTarget == null) {
                if (!topRightCorner) {
                    return Eval(0, "跳过词不可点击且不在右上边角（疑似正文/输入内容），忽略", null)
                }
            } else {
                val tb = Rect()
                val tbOk = try {
                    clickTarget.getBoundsInScreen(tb)
                    !tb.isEmpty
                } catch (_: Exception) {
                    false
                }
                if (!tbOk) return Eval(0, "跳过词点击区域无效，忽略", null)
                if (tb.width() > sw * 0.60 || tb.height() > sh * 0.20) {
                    return Eval(0, "跳过词位于过宽/过高容器（疑似输入框、搜索栏、列表行或通栏），忽略", null)
                }
                val inSkipZone = topRight || bounds.top >= sh * 0.68 || tb.top >= sh * 0.68
                if (!inSkipZone) {
                    return Eval(0, "跳过词不在右上/底部跳过区域（疑似页面内容或输入内容），忽略", null)
                }
            }
        }

        // 纯倒计时（没有“跳过”字样）的放行条件：
        //  - 数值必须是 1~30 秒，超出范围的（价格、积分、评分、未读数等普通数字）一律不当倒计时；
        //  - 右上角 / 右下角，且屏幕顶部区域出现广告标识（居中的信息流也有“广告”标注，不能只看页面任意位置）；
        //  - 右下角还必须自身/祖先可点击；
        //  - 其它位置（页面中间/中上部等）的数字一律忽略。
        //  另外服务层还会要求“连续两次扫描数值确实在递减”才点击（静态数字不可能通过）。
        if (isCountdown && !hasSkipWord) {
            val value = countdownValue(text)
            if (value !in 1..MAX_BARE_COUNTDOWN_VALUE) {
                return Eval(0, "纯数字${if (value > MAX_BARE_COUNTDOWN_VALUE) ">$MAX_BARE_COUNTDOWN_VALUE" else "无效"}，不作为倒计时，忽略", null)
            }
            val topOk = topRightCorner && markerTop
            val bottomOk = bottomRightCorner && markerTop && clickTarget != null
            if (!topOk && !bottomOk) {
                return Eval(0, "纯倒计时不在右上/右下角或缺少顶部广告标识，忽略", null)
            }
        }

        // 不带“跳过”词的弱候选（页面上的“关闭/×”/纯倒计时数字）：普通页面里很常见，必须多重证据才认可
        if (!hasSkipWord) {
            if (!adMarker) return Eval(0, "非跳过词且无广告标识，忽略", null)
            if (!isCountdown) {
                // “关闭 / ×”类：必须在右上区域（广告弹窗/开屏的关闭位），内容页中间/底部的“关闭”不点
                if (!topRight) return Eval(0, "关闭类按钮不在右上区域，忽略", null)
            }
            if (clickTarget == null && !topRightCorner) {
                return Eval(0, "非跳过词、不在右上边角且不可点击，忽略", null)
            }
        }

        var score = 0
        val parts = ArrayList<String>()
        when {
            hasSkipWord -> {
                score += 5
                parts.add(if (idSkipOnly) "id跳过+5" else "跳过词+5")
            }
            isCountdown -> {
                score += 3
                parts.add("倒计时+3")
            }
            else -> {
                score += 2
                parts.add("关闭文本+2")
            }
        }
        if (topRight) {
            score += 3
            parts.add("右上+3")
        }
        if (node.isClickable || clickableAncestor != null) {
            score += 1
            parts.add("可点击+1")
        }
        if (text.length <= 6) {
            score += 1
            parts.add("短文本+1")
        }
        if (adMarker) {
            score += 2
            parts.add("广告标识+2")
        }
        if (bottomRightCorner && isCountdown && !hasSkipWord) {
            score += 1
            parts.add("右下倒计时+1")
        }
        val tail = if (score < SCORE_THRESHOLD) "(低于阈值$SCORE_THRESHOLD)" else ""
        val detail = parts.joinToString(",") + "=>$score$tail"
        if (score < SCORE_THRESHOLD) return Eval(score, detail, null)

        val countdownButton = isCountdown && !hasSkipWord
        val cdValue = if (countdownButton) countdownValue(text) else -1
        return Eval(score, detail, Hit(text, score, bounds, clickTarget, hasSkipWord, countdownButton, cdValue))
    }

    private fun collectRoots(service: AccessibilityService, pkg: String): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>()
        try {
            val wins = service.windows
            if (wins != null) {
                for (w in wins) {
                    if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                    val r = w.root ?: continue
                    if (r.packageName?.toString() == pkg) roots.add(r)
                }
            }
        } catch (_: Exception) {
        }
        if (roots.isEmpty()) {
            try {
                val r = service.rootInActiveWindow
                if (r != null && r.packageName?.toString() == pkg) roots.add(r)
            } catch (_: Exception) {
            }
        }
        return roots
    }

    // ---------------------------------------------------------------------
    // 调试：抓取当前所有窗口的节点树
    // ---------------------------------------------------------------------

    fun dumpActiveWindow(service: AccessibilityService): String {
        val sb = StringBuilder()
        val entries = ArrayList<Pair<String, AccessibilityNodeInfo>>()
        try {
            val wins = service.windows
            if (wins != null) {
                for (w in wins) {
                    val r = w.root ?: continue
                    val pkg = r.packageName?.toString() ?: "?"
                    entries.add("$pkg / ${windowTypeName(w.type)}" to r)
                }
            }
        } catch (_: Exception) {
        }
        if (entries.isEmpty()) {
            try {
                val r = service.rootInActiveWindow
                if (r != null) entries.add("${r.packageName ?: "?"} / ACTIVE" to r)
            } catch (_: Exception) {
            }
        }
        if (entries.isEmpty()) return "（没有可读取的窗口节点，请确认目标页面已在前台）"
        val allNodes = ArrayList<AccessibilityNodeInfo>()
        for ((label, root) in entries) {
            sb.append("=== window: ").append(label).append(" ===\n")
            val counter = intArrayOf(0)
            dumpNode(root, 0, sb, counter, allNodes)
        }
        recycleNodes(allNodes, null)
        return sb.toString()
    }

    private fun dumpNode(
        node: AccessibilityNodeInfo,
        depth: Int,
        sb: StringBuilder,
        counter: IntArray,
        allNodes: MutableList<AccessibilityNodeInfo>
    ) {
        if (counter[0] >= 400 || depth > 20) return
        counter[0]++
        allNodes.add(node)
        val indent = "  ".repeat(depth)
        val b = Rect()
        node.getBoundsInScreen(b)
        val cls = node.className?.toString()?.substringAfterLast('.') ?: "?"
        val text = node.text?.toString()?.replace("\n", "\\n") ?: ""
        val desc = node.contentDescription?.toString()?.replace("\n", "\\n") ?: ""
        val id = nodeViewId(node).orEmpty()
        sb.append(indent).append(cls)
        if (id.isNotEmpty()) sb.append(" id=").append(id)
        if (text.isNotEmpty()) sb.append(" text=\"").append(text).append("\"")
        if (desc.isNotEmpty()) sb.append(" desc=\"").append(desc).append("\"")
        if (node.isClickable) sb.append(" clickable")
        if (node.isVisibleToUser) sb.append(" visible")
        sb.append(" [").append(b.left).append(",").append(b.top).append("-")
            .append(b.right).append(",").append(b.bottom).append("]\n")
        val count = try {
            node.childCount
        } catch (_: Exception) {
            0
        }
        for (i in 0 until count) {
            val child = try {
                node.getChild(i)
            } catch (_: Exception) {
                null
            } ?: continue
            dumpNode(child, depth + 1, sb, counter, allNodes)
        }
    }

    private fun windowTypeName(type: Int): String = when (type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> "APP"
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "IME"
        AccessibilityWindowInfo.TYPE_SYSTEM -> "SYSTEM"
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "OVERLAY"
        else -> "OTHER($type)"
    }
}
