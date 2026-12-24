package com.adskip.guard.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.Switch
import android.widget.TextView
import com.adskip.guard.R
import com.adskip.guard.core.InstalledApp

/**
 * 应用列表适配器：普通模式显示定制开关，批量模式显示勾选框。
 * 每行带一个首字色块（按包名稳定取色），替代缺失的应用图标；
 * 行点击统一由 ListView 处理，行内 Switch / CheckBox 设为不可点击，避免抢焦点导致点不动。
 */
class AppListAdapter(
    private val context: Context,
    private val excluded: Set<String>,
    private val isEnabled: (String) -> Boolean,
    private val batchMode: () -> Boolean,
    private val isSelected: (String) -> Boolean
) : BaseAdapter() {

    private var items: List<InstalledApp> = emptyList()

    fun submit(list: List<InstalledApp>) {
        items = list
        notifyDataSetChanged()
    }

    override fun getCount(): Int = items.size

    override fun getItem(position: Int): InstalledApp = items[position]

    override fun getItemId(position: Int): Long = items[position].packageName.hashCode().toLong()

    private class Holder(
        val row: View,
        val divider: View,
        val cb: CheckBox,
        val badge: TextView,
        val name: TextView,
        val pkg: TextView,
        val sw: Switch
    )

    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
        val view = convertView ?: LayoutInflater.from(context).inflate(R.layout.item_app, parent, false)
        val h = (view.tag as? Holder) ?: Holder(
            row = view,
            divider = view.findViewById(R.id.vDivider),
            cb = view.findViewById(R.id.cbPick),
            badge = view.findViewById(R.id.tvBadge),
            name = view.findViewById(R.id.tvName),
            pkg = view.findViewById(R.id.tvPkg),
            sw = view.findViewById(R.id.swOn)
        ).also { view.tag = it }

        val app = items[position]
        val isExcluded = excluded.contains(app.packageName)
        val batch = batchMode()

        // 首行不画顶部发丝线
        h.divider.visibility = if (position == 0) View.GONE else View.VISIBLE

        h.cb.visibility = if (batch) View.VISIBLE else View.GONE
        h.sw.visibility = if (batch) View.GONE else View.VISIBLE
        h.cb.isEnabled = !isExcluded
        h.cb.isChecked = !isExcluded && isSelected(app.packageName)
        h.sw.isChecked = !isExcluded && isEnabled(app.packageName)

        h.name.text = if (isExcluded) "${app.label}（系统排除）" else app.label
        h.pkg.text = app.packageName
        bindBadge(h.badge, app.label, app.packageName)
        h.row.alpha = if (isExcluded) 0.45f else 1f
        return view
    }

    /** 首字色块：同一包名在七种纸调里稳定取色 */
    private fun bindBadge(badge: TextView, label: String, pkg: String) {
        val idx = (pkg.hashCode() and 0x7fffffff) % BADGE_TINTS.size
        val tint = BADGE_TINTS[idx]
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(11).toFloat()
            setColor(tint.first)
        }
        badge.background = bg
        badge.setTextColor(tint.second)
        val ch = label.trim().firstOrNull()
        badge.text = when {
            ch == null -> "?"
            ch.code < 128 -> ch.uppercaseChar().toString()
            else -> ch.toString()
        }
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    private companion object {
        /** 背景 / 文字两两成对：低饱和纸调，避免七种高饱和色打架 */
        val BADGE_TINTS = arrayOf(
            0xFFDCE8E1.toInt() to 0xFF2A6B55.toInt(),
            0xFFE4E7EE.toInt() to 0xFF3D5377.toInt(),
            0xFFF0E2D7.toInt() to 0xFF96522F.toInt(),
            0xFFEEDFE2.toInt() to 0xFF8F3F4C.toInt(),
            0xFFE7E3EF.toInt() to 0xFF5A4A85.toInt(),
            0xFFDEE6EC.toInt() to 0xFF37607A.toInt(),
            0xFFF2E3D2.toInt() to 0xFFA05A22.toInt()
        )
    }
}
