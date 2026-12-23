package com.kmp.filetransfer.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.Modifier

/** Android：非 edge-to-edge + adjustResize 由系统收缩窗口，此处保持原样（no-op） */
actual fun Modifier.platformImePadding(scaffoldPadding: PaddingValues): Modifier = this
