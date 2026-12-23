package com.kmp.filetransfer.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.Modifier

/** Desktop：无软键盘，此处保持原样（no-op） */
actual fun Modifier.platformImePadding(scaffoldPadding: PaddingValues): Modifier = this
