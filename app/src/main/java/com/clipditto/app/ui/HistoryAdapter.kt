package com.clipditto.app.ui

import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.clipditto.app.R
import com.clipditto.app.data.ClipItem
import com.clipditto.app.data.ClipType
import com.clipditto.app.util.AppSettings
import com.clipditto.app.util.FuzzySearch
import com.clipditto.app.util.Haptics
import com.clipditto.app.util.MediaFiles
import com.google.android.material.card.MaterialCardView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HistoryAdapter(
    private val onClick: (ClipItem) -> Unit,
    private val onLongClick: (ClipItem) -> Unit,
    /** 选中数量变化时刷新多选操作栏 */
    private val onSelectionChanged: (Int) -> Unit = {},
    /** 点击「打开」按钮打开网址后的回调（悬浮面板用于收起列表） */
    private val onOpenUrl: (() -> Unit)? = null
) : ListAdapter<ClipItem, HistoryAdapter.VH>(DIFF) {

    private val timeFormat = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())

    /** 当前搜索词：非空时列表内容里命中的字符加粗标色 */
    var highlightQuery: String = ""

    companion object {
        /** 记录 id 定位条目，数据类 equals 判断内容变化（收藏/时间戳等） */
        private val DIFF = object : DiffUtil.ItemCallback<ClipItem>() {
            override fun areItemsTheSame(oldItem: ClipItem, newItem: ClipItem) =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: ClipItem, newItem: ClipItem) =
                oldItem == newItem
        }
    }

    /**
     * 搜索命中高亮：与 FuzzySearch 规则一致——
     * 包含匹配标出所有出现片段；纯字母查询再按拼音（首拼/全拼）命中标出对应汉字；
     * 最后按子序列贪心命中逐字标出。
     */
    private fun highlightMatches(text: String, view: View): CharSequence {
        val q = highlightQuery.trim().lowercase()
        if (q.isEmpty()) return text
        val lower = text.lowercase()
        val hit = BooleanArray(text.length)
        var any = false
        var from = lower.indexOf(q)
        if (from >= 0) {
            // 包含匹配：标出所有出现位置
            while (from >= 0) {
                for (k in from until from + q.length) hit[k] = true
                any = true
                from = lower.indexOf(q, from + q.length)
            }
        } else if (FuzzySearch.isLetterQuery(q) && FuzzySearch.hasHan(lower)) {
            // 拼音匹配：先首拼（命中首字母串的区间即字符区间），再全拼（字母区间映射回字符区间）
            val form = FuzzySearch.pinyinFormOf(text)
            var s = form.initials.indexOf(q)
            if (s >= 0) {
                while (s >= 0 && s < text.length) {
                    for (k in s until minOf(s + q.length, text.length)) hit[k] = true
                    any = true
                    s = form.initials.indexOf(q, s + q.length)
                }
            } else {
                var f = form.full.indexOf(q)
                while (f >= 0) {
                    form.charSpan(f, f + q.length)?.let { span ->
                        for (k in span) hit[k] = true
                        any = true
                    }
                    f = form.full.indexOf(q, f + q.length)
                }
            }
        }
        if (!any) {
            // 子序列匹配：贪心顺序标出命中字符
            var qi = 0
            for (i in lower.indices) {
                if (qi < q.length && lower[i] == q[qi]) {
                    hit[i] = true
                    qi++
                    any = true
                }
            }
        }
        if (!any) return text
        val spannable = SpannableString(text)
        // 高亮颜色可在设置页自定义（默认主题链接色）
        val color = AppSettings.resolveHighlightColor(view.context)
        var i = 0
        while (i < hit.size) {
            if (!hit[i]) { i++; continue }
            var j = i
            while (j < hit.size && hit[j]) j++
            spannable.setSpan(ForegroundColorSpan(color), i, j, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            spannable.setSpan(StyleSpan(Typeface.BOLD), i, j, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            i = j
        }
        return spannable
    }

    /** 上一次提交时的高亮词（DiffUtil 只比较条目内容，高亮词变化本身不会触发重绑） */
    private var appliedHighlight: String = ""

    /**
     * 差异刷新入口（内部走 DiffUtil，增删/变更有动画，不再全表闪动）。
     * 高亮词变化时，内容相同的条目 DiffUtil 不会重绑、高亮画不上去，
     * 此时在 diff 应用完成后整表重刷一次，让新搜索词的高亮立即生效。
     */
    fun submit(list: List<ClipItem>) {
        val h = highlightQuery.trim()
        val highlightChanged = h != appliedHighlight
        appliedHighlight = h
        if (highlightChanged) {
            submitList(list) { notifyDataSetChanged() }
        } else {
            submitList(list)
        }
    }

    /** 供滑动操作按位置取条目 */
    fun itemAt(position: Int): ClipItem = getItem(position)

    /** LinkedHashSet 保留用户勾选顺序，合并文字也按此顺序排列。 */
    private val selectedIds = LinkedHashSet<Long>()

    val hasSelection: Boolean
        get() = selectedIds.isNotEmpty()

    /** 从完整记录中取出已选项；搜索隐藏的记录仍保持选中。 */
    fun selectedItems(allItems: List<ClipItem>): List<ClipItem> {
        val byId = allItems.associateBy { it.id }
        return selectedIds.mapNotNull { byId[it] }
    }

    /** 清除已被删除的 id，避免操作栏计数包含不存在的记录。 */
    fun pruneSelection(allItems: List<ClipItem>) {
        val validIds = allItems.asSequence().map { it.id }.toSet()
        if (selectedIds.retainAll(validIds)) {
            notifyDataSetChanged()
            onSelectionChanged(selectedIds.size)
        }
    }

    fun clearSelection() {
        if (selectedIds.isEmpty()) return
        selectedIds.clear()
        notifyDataSetChanged()
        onSelectionChanged(0)
    }

    /** 全选当前筛选结果，不影响此前在其他搜索条件下勾选的记录。 */
    fun selectAllVisible() {
        val oldSize = selectedIds.size
        selectedIds.addAll(currentList.map { it.id })
        if (selectedIds.size != oldSize) {
            notifyDataSetChanged()
            onSelectionChanged(selectedIds.size)
        }
    }

    private fun toggleSelection(item: ClipItem, position: Int) {
        if (!selectedIds.add(item.id)) selectedIds.remove(item.id)
        if (position != RecyclerView.NO_POSITION) notifyItemChanged(position)
        onSelectionChanged(selectedIds.size)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_clip, parent, false)
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        // 收藏的记录：类型徽章变琥珀色带 ★，整条卡片浅金底色；
        // 普通记录：徽章按类型着色（文字紫/图片绿/文件蓝/视频橙/音频青）
        holder.type.text =
            if (item.favorite) "★${ClipType.label(item.type)}" else ClipType.label(item.type)
        if (item.favorite) {
            holder.type.setBackgroundResource(R.drawable.bg_badge_fav)
            holder.type.backgroundTintList = null
        } else {
            holder.type.setBackgroundResource(R.drawable.bg_badge)
            val badgeColor = when (item.type) {
                ClipType.IMAGE -> R.color.badge_image
                ClipType.FILE -> R.color.badge_file
                ClipType.VIDEO -> R.color.badge_video
                ClipType.AUDIO -> R.color.badge_audio
                else -> R.color.badge_text
            }
            holder.type.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(holder.itemView.context, badgeColor)
            )
        }
        // 选中态优先于收藏底色，并加主色描边，让批量操作对象一目了然。
        val selected = item.id in selectedIds
        val card = holder.itemView as MaterialCardView
        card.setCardBackgroundColor(
            ContextCompat.getColor(
                holder.itemView.context,
                when {
                    selected -> R.color.item_bg_selected
                    item.favorite -> R.color.item_bg_fav
                    else -> R.color.card_surface
                }
            )
        )
        card.strokeColor = ContextCompat.getColor(holder.itemView.context, R.color.md_primary)
        card.strokeWidth = if (selected) {
            (2 * holder.itemView.resources.displayMetrics.density).toInt()
        } else 0
        holder.select.setOnClickListener(null)
        holder.select.isChecked = selected
        holder.select.contentDescription = if (selected) "取消选择这条记录" else "选择这条记录"
        holder.select.setOnClickListener {
            toggleSelection(item, holder.bindingAdapterPosition)
        }
        holder.content.text = highlightMatches(item.text ?: "(无预览)", holder.itemView)
        holder.time.text = timeFormat.format(Date(item.timestamp))

        when (item.type) {
            ClipType.IMAGE -> {
                val bmp = item.filePath?.let { path ->
                    MediaFiles.openInput(holder.itemView.context, path)
                        ?.use { BitmapFactory.decodeStream(it) }
                }
                if (bmp != null) {
                    holder.thumb.setImageBitmap(bmp)
                    holder.thumb.visibility = View.VISIBLE
                } else holder.thumb.visibility = View.GONE
            }
            ClipType.VIDEO -> {
                val bmp = item.filePath?.let { path ->
                    runCatching {
                        val r = MediaMetadataRetriever()
                        // filePath 可能是本地路径或 content:// 文档 URI（同步下载的）
                        if (MediaFiles.isContentUri(path)) {
                            r.setDataSource(holder.itemView.context, android.net.Uri.parse(path))
                        } else {
                            r.setDataSource(path)
                        }
                        val frame = r.frameAtTime
                        r.release()
                        frame
                    }.getOrNull()
                }
                if (bmp != null) {
                    holder.thumb.setImageBitmap(bmp)
                    holder.thumb.visibility = View.VISIBLE
                } else holder.thumb.visibility = View.GONE
            }
            else -> holder.thumb.visibility = View.GONE
        }

        // 识别顺序：文字口令特征 > 来源包名反推 > 网址（逻辑与详情弹窗共用）
        ItemActionButtons.bind(holder.openUrl, holder.openAlt, holder.openBrowser, item, onOpenUrl)

        holder.itemView.setOnClickListener {
            if (hasSelection) toggleSelection(item, holder.bindingAdapterPosition)
            else onClick(item)
        }
        holder.itemView.setOnLongClickListener {
            // 长按触感反馈（设置里可关），主界面与悬浮面板共用
            Haptics.longPress(holder.itemView.context, holder.itemView)
            onLongClick(item)
            true
        }
    }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val type: TextView = view.findViewById(R.id.tvType)
        val content: TextView = view.findViewById(R.id.tvContent)
        val time: TextView = view.findViewById(R.id.tvTime)
        val thumb: ImageView = view.findViewById(R.id.ivThumb)
        val select: CheckBox = view.findViewById(R.id.cbSelect)
        val openUrl: Button = view.findViewById(R.id.btnOpenUrl)
        val openAlt: Button = view.findViewById(R.id.btnOpenAlt)
        val openBrowser: Button = view.findViewById(R.id.btnOpenBrowser)
    }
}
