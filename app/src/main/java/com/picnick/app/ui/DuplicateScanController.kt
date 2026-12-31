package com.picnick.app.ui

import com.picnick.app.data.media.DuplicateScanProgress
import com.picnick.app.data.media.DuplicateScanResult

/** 重複照片頁的狀態。 */
internal typealias DuplicateScanUiState = PhotoScanUiState<DuplicateScanProgress, DuplicateScanResult>

internal typealias DuplicateScanController = PhotoScanController<DuplicateScanProgress, DuplicateScanResult>
