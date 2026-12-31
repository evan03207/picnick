package com.picnick.app.ui

import com.picnick.app.data.geo.OldPhotosState
import com.picnick.app.data.geo.PhotoIdentity
import com.picnick.app.data.geo.PlaceResolutionRecords

/** 使用者看到並據以同意的那批照片；之後新增的照片不會進入這個集合。 */
data class PlaceResolveBatch(
    val photos: Set<PhotoIdentity>,
    /** 這批是升級詢問中的舊照片，同意後即視為已回答。 */
    val answersOldPhotosQuestion: Boolean = false
) {
    val size: Int get() = photos.size
}

sealed interface PlaceHintState {
    data object Hidden : PlaceHintState

    sealed interface Visible : PlaceHintState {
        val batch: PlaceResolveBatch
    }

    /** 從未解析過：介紹精準解析。 */
    data class Intro(override val batch: PlaceResolveBatch) : Visible

    /** 有解析歷史：仍有照片未成功。 */
    data class Pending(override val batch: PlaceResolveBatch) : Visible

    /** 從沒有逐張紀錄的舊版升級：詢問舊照片是否已處理。 */
    data class OldPhotosQuestion(override val batch: PlaceResolveBatch) : Visible
}

/** 依目前可見的有效 GPS 照片與本機紀錄決定提示內容；以照片身分比對，不比張數。 */
internal fun decidePlaceHint(
    visible: Set<PhotoIdentity>,
    records: PlaceResolutionRecords
): PlaceHintState {
    val unresolved = visible - records.succeeded
    if (records.oldPhotosState == OldPhotosState.UNANSWERED) {
        val old = unresolved intersect records.oldPhotos
        if (old.isNotEmpty()) {
            return PlaceHintState.OldPhotosQuestion(PlaceResolveBatch(old, answersOldPhotosQuestion = true))
        }
    }
    val pending = if (records.oldPhotosState == OldPhotosState.DECLARED_HANDLED) {
        unresolved - records.oldPhotos
    } else {
        unresolved
    }
    if (pending.isEmpty() || records.snoozed.containsAll(pending)) return PlaceHintState.Hidden
    val batch = PlaceResolveBatch(pending)
    return if (records.hasHistory) PlaceHintState.Pending(batch) else PlaceHintState.Intro(batch)
}
