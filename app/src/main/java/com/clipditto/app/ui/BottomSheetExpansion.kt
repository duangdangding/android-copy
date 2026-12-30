package com.clipditto.app.ui

import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog

/** 操作菜单弹出后直接完整展开，避免横屏下先停在收起状态。 */
fun BottomSheetDialog.showExpanded() {
    show()
    behavior.state = BottomSheetBehavior.STATE_EXPANDED
}
