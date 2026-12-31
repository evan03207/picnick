package com.picnick.app.ui

import com.picnick.app.data.media.SimilarScanProgress
import com.picnick.app.data.media.SimilarScanResult

/** 相似照片頁的狀態。 */
internal typealias SimilarScanUiState = PhotoScanUiState<SimilarScanProgress, SimilarScanResult>

internal typealias SimilarScanController = PhotoScanController<SimilarScanProgress, SimilarScanResult>
